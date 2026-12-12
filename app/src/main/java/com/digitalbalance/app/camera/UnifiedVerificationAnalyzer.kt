package com.digitalbalance.app.camera

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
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
 * 1. Face Detection (ML Kit Accurate + Landmarks + Eye Classification)
 * 2. Active + Temporal Liveness Assessment (LivenessAssessor)
 * 3. Conservative Multi-Frame Adult/Child Age-Band Estimation (TfliteAgeEstimator + AgeBandClassifier)
 *
 * Processes frames internally without exposing any visible camera preview.
 * Always closes every ImageProxy and immediately recycles temporary RAM Bitmaps.
 */
class UnifiedVerificationAnalyzer(
    context: Context,
    private val listener: UnifiedVerificationListener
) : ImageAnalysis.Analyzer {

    private val detectorOptions = FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_ACCURATE)
        .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
        .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
        .setMinFaceSize(0.25f)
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
    private val frameIntervalMs = 200L // ~5 FPS analysis for responsive blink capture

    fun reset() {
        isTerminalState = false
        livenessPassed = false
        lastProcessedMs = 0L
        livenessAssessor.reset()
        ageClassifier.reset()
        listener.onVerificationProgress(
            VerificationProgress(
                accessState = AccessControlState.LIVE_PERSON_CHECK,
                title = "Application Access Restricted",
                statusMessage = "Checking authorized adult presence...",
                challengeInstruction = livenessAssessor.challenge.instructionText,
                progressFraction = 0.05f
            )
        )
    }

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        if (isTerminalState) {
            imageProxy.close()
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastProcessedMs < frameIntervalMs) {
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

        // Convert YUV -> RGB Bitmap only when we might need age estimation (after liveness passes)
        val uprightBitmap: Bitmap? = if (livenessPassed) {
            try {
                val raw = imageProxy.toBitmap()
                val rotated = ageEstimator.rotateBitmapIfNeeded(raw, rotation)
                if (rotated !== raw) raw.recycle()
                rotated
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }

        val inputImage = InputImage.fromMediaImage(mediaImage, rotation)
        lastProcessedMs = now

        faceDetector.process(inputImage)
            .addOnSuccessListener { faces ->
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
                            statusMessage = "Face detection error. Please try again or contact your parent/guardian.",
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
        if (!livenessPassed) {
            val obs = buildObservation(faces, imageWidth, imageHeight, timestampMs)
            val livenessEval = livenessAssessor.evaluateFrame(obs)

            when (livenessEval.status) {
                LivenessStatus.PASSED -> {
                    livenessPassed = true
                    listener.onVerificationProgress(
                        VerificationProgress(
                            accessState = AccessControlState.AGE_BAND_ASSESSMENT,
                            title = "Application Access Restricted",
                            statusMessage = "Live person confirmed. Verifying adult age band...",
                            challengeInstruction = "Hold steady briefly...",
                            progressFraction = 0.75f
                        )
                    )
                }
                LivenessStatus.FAILED_TIMEOUT -> {
                    isTerminalState = true
                    listener.onVerificationProgress(
                        VerificationProgress(
                            accessState = AccessControlState.VERIFICATION_FAILED,
                            title = "Unable to verify adult access",
                            statusMessage = livenessEval.message,
                            allowFallback = true
                        )
                    )
                }
                else -> {
                    listener.onVerificationProgress(
                        VerificationProgress(
                            accessState = AccessControlState.LIVE_PERSON_CHECK,
                            title = "Application Access Restricted",
                            statusMessage = livenessEval.message,
                            challengeInstruction = livenessEval.challenge.instructionText,
                            progressFraction = livenessEval.progressFraction * 0.7f
                        )
                    )
                }
            }
            return
        }

        // Stage 3: Age-band classification on live verified single face
        if (faces.size != 1) {
            livenessPassed = false
            livenessAssessor.reset()
            ageClassifier.reset()
            listener.onVerificationProgress(
                VerificationProgress(
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = if (faces.isEmpty()) {
                        "Face lost during verification. Please look at the device."
                    } else {
                        "Multiple faces detected. Ensure only one person is present."
                    },
                    challengeInstruction = livenessAssessor.challenge.instructionText,
                    progressFraction = 0.1f
                )
            )
            return
        }

        val face = faces.first()
        val predictedAge = if (uprightBitmap != null) {
            ageEstimator.estimateAge(uprightBitmap, face.boundingBox)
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
                        statusMessage = assessment.reason,
                        challengeInstruction = "Hold steady...",
                        progressFraction = 0.75f + (assessment.sampleCount / AgeBandClassifier.DEFAULT_REQUIRED_SAMPLES.toFloat()) * 0.2f
                    )
                )
            }
            AgeBandOutcome.ADULT -> {
                isTerminalState = true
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
                listener.onVerificationProgress(
                    VerificationProgress(
                        accessState = AccessControlState.CHILD_DETECTED,
                        title = "Access Restricted",
                        statusMessage = "A child cannot access this protected application. Please contact your parent or guardian.",
                        progressFraction = 0f,
                        allowFallback = false
                    )
                )
            }
            AgeBandOutcome.UNCERTAIN -> {
                isTerminalState = true
                listener.onVerificationProgress(
                    VerificationProgress(
                        accessState = AccessControlState.VERIFICATION_FAILED,
                        title = "Unable to verify adult access",
                        statusMessage = "Unable to verify adult access. Please try again or contact your parent/guardian.",
                        progressFraction = 0f,
                        allowFallback = true
                    )
                )
            }
        }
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
