package com.digitalbalance.app.camera

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.digitalbalance.app.services.accessibility.AccessControlState
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark

data class VerificationProgress(
    val accessState: AccessControlState,
    val title: String,
    val statusMessage: String,
    val challengeInstruction: String = "",
    val progressFraction: Float = 0f,
    val allowFallback: Boolean = false
)

interface UnifiedVerificationListener {
    fun onVerificationProgress(progress: VerificationProgress)
}

/**
 * Headless 3-stage verification pipeline:
 * 1. Fast ML Kit Face Detection (Tracking + Landmarks + Eye Classification)
 * 2. Passive + Temporal Liveness Assessment (LivenessAssessor)
 * 3. Conservative Multi-Frame Adult/Child Age-Band Estimation (TfliteAgeEstimator + AgeBandClassifier)
 *
 * Collects live age-band samples concurrently with temporal liveness frames after single-face validation
 * so genuine adults unlock quickly without multi-step blinking/head-turn prompts, while never unlocking
 * unless BOTH liveness AND conservative adult age classification pass.
 */
class UnifiedVerificationAnalyzer(
    context: Context,
    private val listener: UnifiedVerificationListener
) : ImageAnalysis.Analyzer {

    companion object {
        private const val TAG = "VERIFICATION_PERF"
        private const val FRAME_INTERVAL_MS = 110L
    }

    private val detectorOptions = FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
        .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
        .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
        .setMinFaceSize(0.22f)
        .enableTracking()
        .build()

    private val faceDetector: FaceDetector = FaceDetection.getClient(detectorOptions)
    private val livenessAssessor = LivenessAssessor()
    private val ageEstimator = TfliteAgeEstimator(context)
    private val ageClassifier = AgeBandClassifier()

    @Volatile
    private var isTerminalState = false

    @Volatile
    private var livenessPassed = false

    private var lastProcessedMs = 0L
    private var verificationStartedElapsedMs = 0L
    private var firstFaceDetectedElapsedMs = 0L
    private var livenessPassedElapsedMs = 0L
    private var totalFaceDetectMs = 0L
    private var faceDetectCount = 0
    private var totalAgeInferMs = 0L
    private var ageInferCount = 0

    fun reset() {
        isTerminalState = false
        livenessPassed = false
        lastProcessedMs = 0L
        verificationStartedElapsedMs = SystemClock.elapsedRealtime()
        firstFaceDetectedElapsedMs = 0L
        livenessPassedElapsedMs = 0L
        totalFaceDetectMs = 0L
        faceDetectCount = 0
        totalAgeInferMs = 0L
        ageInferCount = 0
        livenessAssessor.reset()
        ageClassifier.reset()
        listener.onVerificationProgress(
            VerificationProgress(
                accessState = AccessControlState.LIVE_PERSON_CHECK,
                title = "Application Access Restricted",
                statusMessage = "Checking adult presence...",
                progressFraction = 0.08f
            )
        )
    }

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        if (isTerminalState) {
            imageProxy.close()
            return
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastProcessedMs < FRAME_INTERVAL_MS) {
            imageProxy.close()
            return
        }

        if (!ageEstimator.isReady) {
            isTerminalState = true
            imageProxy.close()
            listener.onVerificationProgress(
                VerificationProgress(
                    accessState = AccessControlState.VERIFICATION_FAILED,
                    title = "Unable to verify adult access",
                    statusMessage = "On-device age classification model is unavailable. Please contact your parent or guardian.",
                    allowFallback = true
                )
            )
            return
        }

        val mediaImage: Image? = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val rotation = imageProxy.imageInfo.rotationDegrees
        val rotatedWidth = if (rotation == 90 || rotation == 270) imageProxy.height else imageProxy.width
        val rotatedHeight = if (rotation == 90 || rotation == 270) imageProxy.width else imageProxy.height

        // Convert YUV -> upright RGB Bitmap strictly in volatile RAM for concurrent age sampling
        val uprightBitmap: Bitmap? = try {
            val raw = imageProxy.toBitmap()
            val rotated = ageEstimator.rotateBitmapIfNeeded(raw, rotation)
            if (rotated !== raw) raw.recycle()
            rotated
        } catch (_: Exception) {
            null
        }

        val inputImage = InputImage.fromMediaImage(mediaImage, rotation)
        lastProcessedMs = now
        val mlStartMs = SystemClock.elapsedRealtime()

        faceDetector.process(inputImage)
            .addOnSuccessListener { faces ->
                val detectMs = (SystemClock.elapsedRealtime() - mlStartMs).coerceAtLeast(0L)
                totalFaceDetectMs += detectMs
                faceDetectCount++
                if (!isTerminalState) {
                    processDetectedFaces(faces, rotatedWidth, rotatedHeight, now, uprightBitmap)
                }
            }
            .addOnFailureListener {
                if (!isTerminalState) {
                    isTerminalState = true
                    listener.onVerificationProgress(
                        VerificationProgress(
                            accessState = AccessControlState.VERIFICATION_FAILED,
                            title = "Unable to verify adult access",
                            statusMessage = "Face detection error. Please try again or use Guardian PIN fallback.",
                            allowFallback = true
                        )
                    )
                }
            }
            .addOnCompleteListener {
                uprightBitmap?.recycle()
                imageProxy.close()
            }
    }

    private fun processDetectedFaces(
        faces: List<Face>,
        imageWidth: Int,
        imageHeight: Int,
        timestampMs: Long,
        uprightBitmap: Bitmap?
    ) {
        if (faces.size == 1 && firstFaceDetectedElapsedMs == 0L) {
            firstFaceDetectedElapsedMs = SystemClock.elapsedRealtime()
        }

        val obs = buildObservation(faces, imageWidth, imageHeight, timestampMs)

        if (!livenessPassed) {
            val livenessEval = livenessAssessor.evaluateFrame(obs)
            when (livenessEval.status) {
                LivenessStatus.PASSED -> {
                    livenessPassed = true
                    livenessPassedElapsedMs = SystemClock.elapsedRealtime()
                }
                LivenessStatus.FAILED_TIMEOUT -> {
                    isTerminalState = true
                    logPerfSummary("LIVENESS_TIMEOUT")
                    listener.onVerificationProgress(
                        VerificationProgress(
                            accessState = AccessControlState.VERIFICATION_FAILED,
                            title = "Unable to verify adult access",
                            statusMessage = livenessEval.message,
                            allowFallback = true
                        )
                    )
                    return
                }
                LivenessStatus.NO_FACE, LivenessStatus.MULTIPLE_FACES -> {
                    ageClassifier.reset()
                    listener.onVerificationProgress(
                        VerificationProgress(
                            accessState = AccessControlState.LIVE_PERSON_CHECK,
                            title = "Application Access Restricted",
                            statusMessage = livenessEval.message,
                            progressFraction = livenessEval.progressFraction * 0.65f
                        )
                    )
                    return
                }
                LivenessStatus.FACE_TOO_SMALL, LivenessStatus.EYES_UNAVAILABLE, LivenessStatus.STATIC_INPUT_SUSPECTED -> {
                    listener.onVerificationProgress(
                        VerificationProgress(
                            accessState = AccessControlState.LIVE_PERSON_CHECK,
                            title = "Application Access Restricted",
                            statusMessage = livenessEval.message,
                            progressFraction = livenessEval.progressFraction * 0.65f
                        )
                    )
                    return
                }
                LivenessStatus.IN_PROGRESS -> {
                    // Concurrent pre-collection on clear single-face live frames while passive liveness completes
                    if (uprightBitmap != null && faces.size == 1) {
                        val predicted = ageEstimator.estimateAge(uprightBitmap, faces.first().boundingBox)
                        if (predicted != null) {
                            totalAgeInferMs += ageEstimator.lastInferenceMs
                            ageInferCount++
                            ageClassifier.addSampleAndEvaluate(predicted)
                        }
                    }
                    listener.onVerificationProgress(
                        VerificationProgress(
                            accessState = AccessControlState.LIVE_PERSON_CHECK,
                            title = "Application Access Restricted",
                            statusMessage = "Checking adult presence...",
                            progressFraction = (livenessEval.progressFraction * 0.72f).coerceIn(0.15f, 0.78f)
                        )
                    )
                    return
                }
            }
        }

        // Reach here ONLY when livenessPassed == true
        if (faces.size != 1) {
            livenessPassed = false
            livenessAssessor.reset()
            ageClassifier.reset()
            listener.onVerificationProgress(
                VerificationProgress(
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = if (faces.isEmpty()) {
                        "Checking adult presence..."
                    } else {
                        "Multiple faces detected. Ensure only one person is present."
                    },
                    progressFraction = 0.1f
                )
            )
            return
        }

        val face = faces.first()
        val predictedAge = if (uprightBitmap != null) {
            ageEstimator.estimateAge(uprightBitmap, face.boundingBox)?.also {
                totalAgeInferMs += ageEstimator.lastInferenceMs
                ageInferCount++
            }
        } else {
            null
        }

        val assessment = ageClassifier.addSampleAndEvaluate(predictedAge)
        when (assessment.outcome) {
            AgeBandOutcome.COLLECTING -> {
                listener.onVerificationProgress(
                    VerificationProgress(
                        accessState = AccessControlState.AGE_BAND_ASSESSMENT,
                        title = "Application Access Restricted",
                        statusMessage = "Checking adult presence...",
                        progressFraction = 0.78f + (assessment.sampleCount / AgeBandClassifier.DEFAULT_REQUIRED_SAMPLES.toFloat()) * 0.18f
                    )
                )
            }
            AgeBandOutcome.ADULT -> {
                isTerminalState = true
                logPerfSummary("ADULT_VERIFIED")
                listener.onVerificationProgress(
                    VerificationProgress(
                        accessState = AccessControlState.ADULT_VERIFIED,
                        title = "Adult Verification Successful",
                        statusMessage = "Access granted.",
                        progressFraction = 1f
                    )
                )
            }
            AgeBandOutcome.CHILD -> {
                isTerminalState = true
                logPerfSummary("CHILD_DETECTED")
                listener.onVerificationProgress(
                    VerificationProgress(
                        accessState = AccessControlState.CHILD_DETECTED,
                        title = "Access Restricted",
                        statusMessage = "A child cannot access this protected application.",
                        progressFraction = 0f,
                        allowFallback = false
                    )
                )
            }
            AgeBandOutcome.UNCERTAIN -> {
                isTerminalState = true
                logPerfSummary("AGE_UNCERTAIN")
                listener.onVerificationProgress(
                    VerificationProgress(
                        accessState = AccessControlState.VERIFICATION_FAILED,
                        title = "Unable to verify adult access",
                        statusMessage = "Unable to verify adult access. Please try again or use Guardian PIN fallback.",
                        progressFraction = 0f,
                        allowFallback = true
                    )
                )
            }
        }
    }

    private fun logPerfSummary(outcome: String) {
        val now = SystemClock.elapsedRealtime()
        val totalMs = if (verificationStartedElapsedMs > 0L) (now - verificationStartedElapsedMs) else 0L
        val firstFaceMs = if (firstFaceDetectedElapsedMs > 0L) (firstFaceDetectedElapsedMs - verificationStartedElapsedMs) else -1L
        val livenessMs = if (livenessPassedElapsedMs > 0L) (livenessPassedElapsedMs - verificationStartedElapsedMs) else -1L
        val avgFaceMs = if (faceDetectCount > 0) totalFaceDetectMs / faceDetectCount else 0L
        val avgAgeMs = if (ageInferCount > 0) totalAgeInferMs / ageInferCount else 0L
        Log.d(
            TAG,
            "outcome=$outcome totalMs=$totalMs firstFaceMs=$firstFaceMs livenessMs=$livenessMs " +
                "avgFaceMs=$avgFaceMs avgAgeInferMs=$avgAgeMs modelInitMs=${TfliteAgeEstimator.lastModelInitMs}"
        )
    }

    private fun buildObservation(
        faces: List<Face>,
        imageWidth: Int,
        imageHeight: Int,
        timestampMs: Long
    ): LivenessFrameObservation {
        if (faces.isEmpty() || faces.size > 1) {
            return LivenessFrameObservation(
                timestampMs = timestampMs,
                faceCount = faces.size,
                faceWidthRatio = 0f,
                leftEyeOpenProb = -1f,
                rightEyeOpenProb = -1f,
                headEulerAngleY = 0f,
                headEulerAngleZ = 0f,
                noseXNormalized = 0f,
                noseYNormalized = 0f
            )
        }

        val face = faces.first()
        val safeW = imageWidth.coerceAtLeast(1).toFloat()
        val safeH = imageHeight.coerceAtLeast(1).toFloat()
        val nose = face.getLandmark(FaceLandmark.NOSE_BASE)?.position
        val noseX = (nose?.x ?: face.boundingBox.exactCenterX()) / safeW
        val noseY = (nose?.y ?: face.boundingBox.exactCenterY()) / safeH

        return LivenessFrameObservation(
            timestampMs = timestampMs,
            faceCount = 1,
            faceWidthRatio = face.boundingBox.width() / safeW,
            leftEyeOpenProb = face.leftEyeOpenProbability ?: -1f,
            rightEyeOpenProb = face.rightEyeOpenProbability ?: -1f,
            headEulerAngleY = face.headEulerAngleY,
            headEulerAngleZ = face.headEulerAngleZ,
            noseXNormalized = noseX,
            noseYNormalized = noseY
        )
    }

    fun close() {
        isTerminalState = true
        try {
            faceDetector.close()
        } catch (_: Exception) {
        }
        ageEstimator.close()
    }
}
