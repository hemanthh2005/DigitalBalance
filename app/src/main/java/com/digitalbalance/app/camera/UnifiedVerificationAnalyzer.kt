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
import kotlin.math.abs

data class VerificationProgress(
    val accessState: AccessControlState,
    val title: String,
    val statusMessage: String,
    val challengeInstruction: String = "",
    val progressFraction: Float = 0f,
    val allowFallback: Boolean = false,
    val verificationResult: VerificationResult? = null
)

interface UnifiedVerificationListener {
    fun onVerificationProgress(progress: VerificationProgress)
}

/**
 * Headless 3-stage verification analyzer separating:
 * A. Face detection & framing/pose quality gate (ML Kit Face Detection)
 * B. Multi-scale neural Presentation Attack Detection (MiniFASNet 2.7x + 4.0x via [TflitePadDetector])
 * C. Conservative FP32 age-band estimation (`model_age_nonq.tflite` via [TfliteAgeEstimator])
 *
 * PAD and age-band collection execute concurrently on each quality single-face frame, and all
 * outputs are arbitrated exclusively by [VerificationDecisionEngine].
 */
class UnifiedVerificationAnalyzer(
    context: Context,
    private val listener: UnifiedVerificationListener
) : ImageAnalysis.Analyzer {

    companion object {
        private const val TAG = "VERIFICATION_PERF"
        private const val FRAME_INTERVAL_MS = 100L
        private const val SESSION_TIMEOUT_MS = 5_000L
        private const val MIN_FACE_WIDTH_RATIO = 0.20f
        private const val MAX_HEAD_YAW_DEG = 24f
        private const val MAX_HEAD_ROLL_DEG = 20f
        private const val MIN_EYE_OPEN_PROB = 0.25f
    }

    private val detectorOptions = FaceDetectorOptions.Builder()
        .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
        .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
        .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
        .setMinFaceSize(0.20f)
        .enableTracking()
        .build()

    private val faceDetector: FaceDetector = FaceDetection.getClient(detectorOptions)
    private val padDetector = TflitePadDetector(context)
    private val padAggregator = PadAggregator()
    private val ageEstimator = TfliteAgeEstimator(context)
    private val ageClassifier = AgeBandClassifier()

    @Volatile
    private var isTerminalState = false

    private var lastProcessedMs = 0L
    private var verificationStartedElapsedMs = 0L
    private var firstFaceDetectedElapsedMs = 0L
    private var totalFaceDetectMs = 0L
    private var faceDetectCount = 0
    private var totalPadInferMs = 0L
    private var padInferCount = 0
    private var totalAgeInferMs = 0L
    private var ageInferCount = 0

    private var lastPadEval: PadEvaluation? = null
    private var lastAgeAssessment: AgeBandAssessment? = null
    private var lastKnownFacePresent: Boolean = false

    fun reset() {
        isTerminalState = false
        lastProcessedMs = 0L
        verificationStartedElapsedMs = SystemClock.elapsedRealtime()
        firstFaceDetectedElapsedMs = 0L
        totalFaceDetectMs = 0L
        faceDetectCount = 0
        totalPadInferMs = 0L
        padInferCount = 0
        totalAgeInferMs = 0L
        ageInferCount = 0
        lastPadEval = null
        lastAgeAssessment = null
        lastKnownFacePresent = false
        padAggregator.reset()
        ageClassifier.reset()
        listener.onVerificationProgress(
            VerificationProgress(
                accessState = AccessControlState.LIVE_PERSON_CHECK,
                title = "Application Access Restricted",
                statusMessage = "Checking authorized adult presence...",
                challengeInstruction = "Hold device steady in front of face.",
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

        if (!ageEstimator.isReady || !padDetector.isReady) {
            emitTerminalDecision(
                VerificationDecisionInput(
                    facePresent = false,
                    livenessResult = PadLivenessResult.ERROR,
                    verificationDurationMs = elapsedDuration(now),
                    cameraOrModelError = "On-device verification models unavailable. Use Guardian PIN fallback."
                )
            )
            imageProxy.close()
            return
        }

        if (verificationStartedElapsedMs > 0L && (now - verificationStartedElapsedMs) >= SESSION_TIMEOUT_MS) {
            val ageBand = lastAgeAssessment?.ageBand ?: AgeBandCategory.UNCERTAIN
            val ageConf = lastAgeAssessment?.confidence ?: 0f
            val liveRes = lastPadEval?.status ?: PadLivenessResult.UNCERTAIN
            val liveConf = lastPadEval?.confidence ?: 0f
            emitTerminalDecision(
                VerificationDecisionInput(
                    facePresent = lastKnownFacePresent,
                    faceQualitySuitable = lastKnownFacePresent,
                    ageBand = ageBand,
                    ageConfidence = ageConf,
                    predictedMedianAgeYears = lastAgeAssessment?.medianEstimatedAge,
                    livenessResult = liveRes,
                    livenessConfidence = liveConf,
                    verificationDurationMs = elapsedDuration(now)
                )
            )
            imageProxy.close()
            return
        }

        val mediaImage: Image? = imageProxy.image
        if (mediaImage == null) {
            imageProxy.close()
            return
        }

        val rotation = imageProxy.imageInfo.rotationDegrees
        val rotatedWidth = if (rotation == 90 || rotation == 270) imageProxy.height else imageProxy.width

        // Convert YUV -> upright RGB Bitmap strictly in volatile RAM for single-frame PAD + Age inference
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
                    processDetectedFaces(faces, rotatedWidth, now, uprightBitmap)
                }
            }
            .addOnFailureListener {
                if (!isTerminalState) {
                    emitTerminalDecision(
                        VerificationDecisionInput(
                            facePresent = false,
                            livenessResult = PadLivenessResult.ERROR,
                            verificationDurationMs = elapsedDuration(now),
                            cameraOrModelError = "Face detection error. Please retry or use Guardian PIN fallback."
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
        nowMs: Long,
        uprightBitmap: Bitmap?
    ) {
        if (faces.isEmpty()) {
            lastKnownFacePresent = false
            padAggregator.reset()
            ageClassifier.reset()
            lastPadEval = null
            lastAgeAssessment = null
            listener.onVerificationProgress(
                VerificationProgress(
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = "Position your face cleanly in front of the camera...",
                    progressFraction = 0.10f
                )
            )
            return
        }

        if (faces.size > 1) {
            lastKnownFacePresent = false
            padAggregator.reset()
            ageClassifier.reset()
            lastPadEval = null
            lastAgeAssessment = null
            listener.onVerificationProgress(
                VerificationProgress(
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = "Multiple faces detected. Ensure only one person is present.",
                    progressFraction = 0.10f
                )
            )
            return
        }

        val face = faces.first()
        lastKnownFacePresent = true
        if (firstFaceDetectedElapsedMs == 0L) {
            firstFaceDetectedElapsedMs = SystemClock.elapsedRealtime()
        }

        val safeW = imageWidth.coerceAtLeast(1).toFloat()
        val widthRatio = face.boundingBox.width() / safeW
        if (widthRatio < MIN_FACE_WIDTH_RATIO) {
            listener.onVerificationProgress(
                VerificationProgress(
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = "Move slightly closer so your face fills the frame.",
                    progressFraction = 0.18f
                )
            )
            return
        }

        val leftEye = face.leftEyeOpenProbability ?: -1f
        val rightEye = face.rightEyeOpenProbability ?: -1f
        if (abs(face.headEulerAngleY) > MAX_HEAD_YAW_DEG ||
            abs(face.headEulerAngleZ) > MAX_HEAD_ROLL_DEG ||
            leftEye < MIN_EYE_OPEN_PROB ||
            rightEye < MIN_EYE_OPEN_PROB
        ) {
            listener.onVerificationProgress(
                VerificationProgress(
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = "Look straight ahead with eyes clearly visible.",
                    progressFraction = 0.22f
                )
            )
            return
        }

        if (uprightBitmap == null) return

        // 1. Run dual-scale MiniFASNet Presentation Attack Detection
        val padInference = padDetector.detectSpoof(uprightBitmap, face.boundingBox)
        if (padInference != null) {
            totalPadInferMs += padInference.inferenceMs
            padInferCount++
        }
        val padEval = padAggregator.addSampleAndEvaluate(padInference?.liveScore, nowMs)
        lastPadEval = padEval

        // Immediate spoof termination regardless of apparent age
        if (padEval.isTerminal && padEval.status == PadLivenessResult.SPOOF_PRINT_OR_REPLAY) {
            emitTerminalDecision(
                VerificationDecisionInput(
                    facePresent = true,
                    faceQualitySuitable = true,
                    ageBand = lastAgeAssessment?.ageBand ?: AgeBandCategory.UNCERTAIN,
                    ageConfidence = lastAgeAssessment?.confidence ?: 0f,
                    predictedMedianAgeYears = lastAgeAssessment?.medianEstimatedAge,
                    livenessResult = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                    livenessConfidence = padEval.confidence,
                    verificationDurationMs = elapsedDuration(nowMs)
                )
            )
            return
        }

        // 2. Run FP32 UTKFace tight-crop Age-Band estimation concurrently
        val predictedAge = ageEstimator.estimateAge(uprightBitmap, face.boundingBox)?.also {
            totalAgeInferMs += ageEstimator.lastInferenceMs
            ageInferCount++
        }
        val ageAssessment = ageClassifier.addSampleAndEvaluate(predictedAge)
        lastAgeAssessment = ageAssessment

        // Terminal decision when PAD is resolved AND AgeBandClassifier has a non-collecting verdict
        if (padEval.isTerminal && ageAssessment.outcome != AgeBandOutcome.COLLECTING) {
            emitTerminalDecision(
                VerificationDecisionInput(
                    facePresent = true,
                    faceQualitySuitable = true,
                    ageBand = ageAssessment.ageBand,
                    ageConfidence = ageAssessment.confidence,
                    predictedMedianAgeYears = ageAssessment.medianEstimatedAge,
                    livenessResult = padEval.status,
                    livenessConfidence = padEval.confidence,
                    verificationDurationMs = elapsedDuration(nowMs)
                )
            )
            return
        }

        val combinedFraction = (
            padEval.progressFraction * 0.45f +
                (ageAssessment.sampleCount / AgeBandClassifier.DEFAULT_REQUIRED_SAMPLES.toFloat()) * 0.45f +
                0.08f
            ).coerceIn(0.12f, 0.96f)

        listener.onVerificationProgress(
            VerificationProgress(
                accessState = if (padEval.isTerminal) AccessControlState.AGE_BAND_ASSESSMENT else AccessControlState.LIVE_PERSON_CHECK,
                title = "Application Access Restricted",
                statusMessage = "Checking authorized adult presence...",
                challengeInstruction = "Verifying live presence & age band...",
                progressFraction = combinedFraction
            )
        )
    }

    private fun emitTerminalDecision(input: VerificationDecisionInput) {
        val decisionStartMs = SystemClock.elapsedRealtime()
        val result = VerificationDecisionEngine.evaluate(input)
        val decisionMs = (SystemClock.elapsedRealtime() - decisionStartMs).coerceAtLeast(0L)
        isTerminalState = true
        logPerfSummary(result, decisionMs)

        val progress = when (result.finalDecision) {
            FinalAccessDecision.ALLOW -> VerificationProgress(
                accessState = AccessControlState.ADULT_VERIFIED,
                title = "Verification Successful",
                statusMessage = "Access granted.",
                progressFraction = 1f,
                allowFallback = false,
                verificationResult = result
            )
            FinalAccessDecision.DENY_CHILD -> VerificationProgress(
                accessState = AccessControlState.CHILD_DETECTED,
                title = "Access Restricted",
                statusMessage = "A child cannot access this protected application.",
                progressFraction = 0f,
                allowFallback = false,
                verificationResult = result
            )
            FinalAccessDecision.DENY_SPOOF -> VerificationProgress(
                accessState = AccessControlState.VERIFICATION_FAILED,
                title = "Access Denied",
                statusMessage = "A live person was not detected (photo or screen replay suspected).",
                progressFraction = 0f,
                allowFallback = false,
                verificationResult = result
            )
            FinalAccessDecision.DENY_NO_FACE -> VerificationProgress(
                accessState = AccessControlState.VERIFICATION_FAILED,
                title = "Unable to verify adult access",
                statusMessage = "No single clear face detected. Position face clearly or use Guardian PIN fallback.",
                progressFraction = 0f,
                allowFallback = true,
                verificationResult = result
            )
            FinalAccessDecision.REQUIRE_FALLBACK_PIN,
            FinalAccessDecision.FAIL_SAFE_DENY -> VerificationProgress(
                accessState = AccessControlState.VERIFICATION_FAILED,
                title = "Unable to verify adult access",
                statusMessage = "Unable to confirm authorized 15+ presence. Retry or use Guardian PIN fallback.",
                progressFraction = 0f,
                allowFallback = true,
                verificationResult = result
            )
        }
        listener.onVerificationProgress(progress)
    }

    private fun elapsedDuration(nowMs: Long): Long {
        return if (verificationStartedElapsedMs > 0L) (nowMs - verificationStartedElapsedMs).coerceAtLeast(0L) else 0L
    }

    private fun logPerfSummary(result: VerificationResult, decisionMs: Long) {
        val firstFaceMs = if (firstFaceDetectedElapsedMs > 0L && verificationStartedElapsedMs > 0L) {
            (firstFaceDetectedElapsedMs - verificationStartedElapsedMs).coerceAtLeast(0L)
        } else {
            -1L
        }
        val avgFaceMs = if (faceDetectCount > 0) totalFaceDetectMs / faceDetectCount else 0L
        val avgPadMs = if (padInferCount > 0) totalPadInferMs / padInferCount else 0L
        val avgAgeMs = if (ageInferCount > 0) totalAgeInferMs / ageInferCount else 0L
        Log.d(
            TAG,
            "decision=${result.finalDecision} ageBand=${result.ageBand} liveness=${result.livenessResult} " +
                "durationMs=${result.verificationDurationMs} firstFaceMs=$firstFaceMs " +
                "avgFaceMs=$avgFaceMs avgPadMs=$avgPadMs avgAgeMs=$avgAgeMs decisionMs=$decisionMs " +
                "ageInitMs=${TfliteAgeEstimator.lastModelInitMs} padInitMs=${TflitePadDetector.lastPadInitMs}"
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
