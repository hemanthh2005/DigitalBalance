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
import java.util.Locale
import kotlin.math.abs

data class VerificationProgress(
    val sessionToken: Long = 0L,
    val targetPackage: String = "",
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
 * Headless 3-stage verification analyzer:
 * A. ML Kit Face Detection & pose/size/lighting quality gate
 * B. Multi-scale neural Presentation Attack Detection ([TflitePadDetector] + [PadAggregator])
 * C. Conservative UTKFace-square-aligned age-band estimation ([TfliteAgeEstimator] + [AgeBandClassifier])
 *
 * Session-safe & Retry-safe:
 * - [startNewSession] binds a fresh `(sessionToken, targetPackage)` and clears all prior frame,
 *   PAD, face, timeout, and error states.
 * - Every async ML Kit callback verifies `callbackToken == activeSessionToken` and
 *   `callbackPackage == activeTargetPackage` before updating buffers or emitting results.
 * - All [VerificationProgress] emissions carry `(sessionToken, targetPackage)` so the listener
 *   never relies on stale captured constructor closures.
 */
class UnifiedVerificationAnalyzer(
    context: Context,
    private val listener: UnifiedVerificationListener
) : ImageAnalysis.Analyzer {

    companion object {
        private const val TAG = "VERIFICATION_PERF"
        private const val TAG_AGE_DIAG = "AGE_MODEL_DIAGNOSTICS"
        private const val TAG_ACCESS_DIAG = "ACCESS_CONTROL_DIAG"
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

    @Volatile
    private var activeSessionToken: Long = 0L

    @Volatile
    private var activeTargetPackage: String = ""

    private var lastProcessedMs = 0L
    private var verificationStartedElapsedMs = 0L
    private var firstFaceDetectedElapsedMs = 0L
    private var totalFaceDetectMs = 0L
    private var faceDetectCount = 0
    private var totalPadInferMs = 0L
    private var padInferCount = 0
    private var totalAgeInferMs = 0L
    private var ageInferCount = 0
    private var diagnosticFrameIndex = 0
    private var lastQualityRejectLogMs = 0L

    private var lastPadEval: PadEvaluation? = null
    private var lastAgeAssessment: AgeBandAssessment? = null
    private var lastKnownFacePresent: Boolean = false
    private var lastFaceQualitySuitable: Boolean = false
    private var lastFaceDetectionResult: String = "NO_FACE"
    private var lastMultipleFaces: Boolean = false

    fun startNewSession(sessionToken: Long, targetPackage: String) {
        activeSessionToken = sessionToken
        activeTargetPackage = targetPackage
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
        diagnosticFrameIndex = 0
        lastQualityRejectLogMs = 0L
        lastPadEval = null
        lastAgeAssessment = null
        lastKnownFacePresent = false
        lastFaceQualitySuitable = false
        lastFaceDetectionResult = "NO_FACE"
        lastMultipleFaces = false
        padAggregator.reset()
        ageClassifier.reset()

        val activeSpec = AgeModelRegistry.activeSpec()
        Log.i(
            TAG_AGE_DIAG,
            "SessionReset: token=$sessionToken pkg=$targetPackage model=${activeSpec.assetFileName} " +
                "mode=${activeSpec.mode} tensor=[1,${activeSpec.inputSize},${activeSpec.inputSize},3] " +
                "requiredSamples=${AgeBandClassifier.DEFAULT_REQUIRED_SAMPLES}"
        )
        listener.onVerificationProgress(
            VerificationProgress(
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                accessState = AccessControlState.LIVE_PERSON_CHECK,
                title = "Application Access Restricted",
                statusMessage = "Checking authorized adult presence...",
                challengeInstruction = "Look straight ahead in front of camera.",
                progressFraction = 0.08f,
                allowFallback = false
            )
        )
    }

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        val callbackToken = activeSessionToken
        val callbackPackage = activeTargetPackage

        if (isTerminalState || callbackToken <= 0L) {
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
                sessionToken = callbackToken,
                targetPackage = callbackPackage,
                input = FaceVerificationDecisionInput(
                    facePresent = false,
                    livenessResult = PadLivenessResult.ERROR,
                    sessionIsCurrent = (callbackToken == activeSessionToken),
                    packageMatches = (callbackPackage == activeTargetPackage),
                    verificationDurationMs = elapsedDuration(now),
                    cameraOrModelError = "Verification model unavailable. Retry or use Guardian PIN fallback."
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
                sessionToken = callbackToken,
                targetPackage = callbackPackage,
                input = FaceVerificationDecisionInput(
                    facePresent = lastKnownFacePresent,
                    multipleFaces = lastMultipleFaces,
                    faceQualitySuitable = lastKnownFacePresent && lastFaceQualitySuitable,
                    faceDetectionResult = lastFaceDetectionResult,
                    ageBand = ageBand,
                    ageConfidence = ageConf,
                    predictedMedianAgeYears = lastAgeAssessment?.medianEstimatedAge,
                    livenessResult = liveRes,
                    livenessConfidence = liveConf,
                    sessionIsCurrent = (callbackToken == activeSessionToken),
                    packageMatches = (callbackPackage == activeTargetPackage),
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
                // Drop stale callbacks originating from before a Retry or target-package switch
                if (!isTerminalState &&
                    callbackToken == activeSessionToken &&
                    callbackPackage == activeTargetPackage
                ) {
                    processDetectedFaces(faces, rotatedWidth, now, uprightBitmap, callbackToken, callbackPackage)
                }
            }
            .addOnFailureListener {
                if (!isTerminalState &&
                    callbackToken == activeSessionToken &&
                    callbackPackage == activeTargetPackage
                ) {
                    emitTerminalDecision(
                        sessionToken = callbackToken,
                        targetPackage = callbackPackage,
                        input = FaceVerificationDecisionInput(
                            facePresent = false,
                            livenessResult = PadLivenessResult.ERROR,
                            sessionIsCurrent = (callbackToken == activeSessionToken),
                            packageMatches = (callbackPackage == activeTargetPackage),
                            verificationDurationMs = elapsedDuration(now),
                            cameraOrModelError = "Face detection error. Retry or use Guardian PIN fallback."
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
        uprightBitmap: Bitmap?,
        sessionToken: Long,
        targetPackage: String
    ) {
        if (faces.isEmpty()) {
            lastKnownFacePresent = false
            lastMultipleFaces = false
            lastFaceQualitySuitable = false
            lastFaceDetectionResult = "NO_FACE"
            padAggregator.reset()
            ageClassifier.reset()
            lastPadEval = null
            lastAgeAssessment = null
            listener.onVerificationProgress(
                VerificationProgress(
                    sessionToken = sessionToken,
                    targetPackage = targetPackage,
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = "Position your face clearly in front of the camera...",
                    progressFraction = 0.10f,
                    allowFallback = false
                )
            )
            return
        }

        if (faces.size > 1) {
            lastKnownFacePresent = false
            lastMultipleFaces = true
            lastFaceQualitySuitable = false
            lastFaceDetectionResult = "MULTIPLE_FACES"
            padAggregator.reset()
            ageClassifier.reset()
            lastPadEval = null
            lastAgeAssessment = null
            listener.onVerificationProgress(
                VerificationProgress(
                    sessionToken = sessionToken,
                    targetPackage = targetPackage,
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = "Multiple faces detected. Ensure only one person is present.",
                    progressFraction = 0.10f,
                    allowFallback = false
                )
            )
            return
        }

        val face = faces.first()
        lastKnownFacePresent = true
        lastMultipleFaces = false
        if (firstFaceDetectedElapsedMs == 0L) {
            firstFaceDetectedElapsedMs = SystemClock.elapsedRealtime()
        }

        val safeW = imageWidth.coerceAtLeast(1).toFloat()
        val widthRatio = face.boundingBox.width() / safeW
        val yaw = face.headEulerAngleY
        val roll = face.headEulerAngleZ
        val leftEye = face.leftEyeOpenProbability ?: -1f
        val rightEye = face.rightEyeOpenProbability ?: -1f

        if (widthRatio < MIN_FACE_WIDTH_RATIO) {
            lastFaceQualitySuitable = false
            lastFaceDetectionResult = "FACE_TOO_SMALL"
            logRejectedFrame("FACE_TOO_SMALL", widthRatio, yaw, roll, leftEye, rightEye, null, nowMs)
            listener.onVerificationProgress(
                VerificationProgress(
                    sessionToken = sessionToken,
                    targetPackage = targetPackage,
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = "Move slightly closer so your face fills the frame.",
                    progressFraction = 0.18f,
                    allowFallback = false
                )
            )
            return
        }

        if (abs(yaw) > MAX_HEAD_YAW_DEG ||
            abs(roll) > MAX_HEAD_ROLL_DEG ||
            leftEye < MIN_EYE_OPEN_PROB ||
            rightEye < MIN_EYE_OPEN_PROB
        ) {
            lastFaceQualitySuitable = false
            lastFaceDetectionResult = "POSE_OR_EYES_UNSUITABLE"
            logRejectedFrame("POSE_OR_EYES_UNSUITABLE", widthRatio, yaw, roll, leftEye, rightEye, null, nowMs)
            listener.onVerificationProgress(
                VerificationProgress(
                    sessionToken = sessionToken,
                    targetPackage = targetPackage,
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = "Look straight ahead with eyes clearly visible.",
                    progressFraction = 0.22f,
                    allowFallback = false
                )
            )
            return
        }

        if (uprightBitmap == null) return

        // 1. Run dual-scale MiniFASNet Presentation Attack Detection (preserved unmodified)
        val padInference = try {
            padDetector.detectSpoof(uprightBitmap, face.boundingBox)
        } catch (_: Exception) {
            emitTerminalDecision(
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                input = FaceVerificationDecisionInput(
                    facePresent = true,
                    faceQualitySuitable = false,
                    faceDetectionResult = "PAD_EXCEPTION",
                    livenessResult = PadLivenessResult.ERROR,
                    sessionIsCurrent = (sessionToken == activeSessionToken),
                    packageMatches = (targetPackage == activeTargetPackage),
                    verificationDurationMs = elapsedDuration(nowMs),
                    cameraOrModelError = "PAD inference error. Retry or use Guardian PIN fallback."
                )
            )
            return
        }
        if (padInference != null) {
            totalPadInferMs += padInference.inferenceMs
            padInferCount++
        }
        val padEval = padAggregator.addSampleAndEvaluate(padInference?.liveScore, nowMs)
        lastPadEval = padEval

        // Immediate spoof termination regardless of apparent age
        if (padEval.isTerminal && padEval.status == PadLivenessResult.SPOOF_PRINT_OR_REPLAY) {
            lastFaceQualitySuitable = true
            lastFaceDetectionResult = "SINGLE_QUALITY_FACE"
            emitTerminalDecision(
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                input = FaceVerificationDecisionInput(
                    facePresent = true,
                    faceQualitySuitable = true,
                    faceDetectionResult = "SINGLE_QUALITY_FACE",
                    ageBand = lastAgeAssessment?.ageBand ?: AgeBandCategory.UNCERTAIN,
                    ageConfidence = lastAgeAssessment?.confidence ?: 0f,
                    predictedMedianAgeYears = lastAgeAssessment?.medianEstimatedAge,
                    livenessResult = PadLivenessResult.SPOOF_PRINT_OR_REPLAY,
                    livenessConfidence = padEval.confidence,
                    sessionIsCurrent = (sessionToken == activeSessionToken),
                    packageMatches = (targetPackage == activeTargetPackage),
                    verificationDurationMs = elapsedDuration(nowMs)
                )
            )
            return
        }

        // 2. Run on-device Age-Band estimation with scalar diagnostics (zero bitmap retention)
        val activeSpec = AgeModelRegistry.activeSpec()
        val ageDiag = ageEstimator.estimateAgeWithDiagnostics(uprightBitmap, face.boundingBox)
        if (ageDiag.isModelError) {
            emitTerminalDecision(
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                input = FaceVerificationDecisionInput(
                    facePresent = true,
                    faceQualitySuitable = false,
                    faceDetectionResult = ageDiag.qualityRejectionReason ?: "AGE_MODEL_ERROR",
                    livenessResult = PadLivenessResult.ERROR,
                    sessionIsCurrent = (sessionToken == activeSessionToken),
                    packageMatches = (targetPackage == activeTargetPackage),
                    verificationDurationMs = elapsedDuration(nowMs),
                    cameraOrModelError = "Age classification model unavailable. Retry or use Guardian PIN fallback."
                )
            )
            return
        }

        val activeScalar: Float? = when (activeSpec.outputKind) {
            AgeModelOutputKind.CALIBRATED_PERMITTED_LOGIT -> ageDiag.calibratedPermittedProb
            AgeModelOutputKind.LEGACY_SCALED_YEARS -> ageDiag.predictedAgeYears
        }
        if (ageDiag.qualityRejectionReason != null || activeScalar == null) {
            lastFaceQualitySuitable = false
            lastFaceDetectionResult = ageDiag.qualityRejectionReason ?: "POOR_QUALITY"
            logRejectedFrame(
                reason = lastFaceDetectionResult,
                widthRatio = widthRatio,
                yaw = yaw,
                roll = roll,
                leftEye = leftEye,
                rightEye = rightEye,
                luma = ageDiag.meanLuma,
                nowMs = nowMs
            )
            listener.onVerificationProgress(
                VerificationProgress(
                    sessionToken = sessionToken,
                    targetPackage = targetPackage,
                    accessState = AccessControlState.LIVE_PERSON_CHECK,
                    title = "Application Access Restricted",
                    statusMessage = "Adjust lighting and look directly toward the screen.",
                    progressFraction = (padEval.progressFraction * 0.45f + 0.12f).coerceIn(0.12f, 0.60f),
                    allowFallback = false
                )
            )
            return
        }

        lastFaceQualitySuitable = true
        lastFaceDetectionResult = "SINGLE_QUALITY_FACE"
        totalAgeInferMs += ageDiag.inferenceMs
        ageInferCount++
        diagnosticFrameIndex++

        Log.i(
            TAG_AGE_DIAG,
            String.format(
                Locale.US,
                "Frame %d: model=%s pPermitted=%.4f predictedAge=%.2f rawOut=%.5f temp=%.3f " +
                    "widthRatio=%.3f yaw=%.1f roll=%.1f eyes=(%.2f,%.2f) crop=%dx%d(aspect=%.2f) " +
                    "tensor=[1,%d,%d,3] inMin=%.3f inMax=%.3f meanRGB=(%.3f,%.3f,%.3f) luma=%.3f " +
                    "padLive=%.3f inferMs=%d",
                diagnosticFrameIndex,
                ageDiag.modelAssetName,
                ageDiag.calibratedPermittedProb ?: -1f,
                ageDiag.predictedAgeYears ?: -1f,
                ageDiag.rawOutput ?: -1f,
                activeSpec.temperature,
                widthRatio,
                yaw,
                roll,
                leftEye,
                rightEye,
                ageDiag.cropWidth,
                ageDiag.cropHeight,
                ageDiag.cropAspectRatio,
                ageDiag.inputSize,
                ageDiag.inputSize,
                ageDiag.inputMin,
                ageDiag.inputMax,
                ageDiag.meanR,
                ageDiag.meanG,
                ageDiag.meanB,
                ageDiag.meanLuma,
                padInference?.liveScore ?: -1f,
                ageDiag.inferenceMs
            )
        )

        val ageAssessment = when (activeSpec.outputKind) {
            AgeModelOutputKind.CALIBRATED_PERMITTED_LOGIT ->
                ageClassifier.addProbabilitySampleAndEvaluate(ageDiag.calibratedPermittedProb, activeSpec)
            AgeModelOutputKind.LEGACY_SCALED_YEARS ->
                ageClassifier.addSampleAndEvaluate(ageDiag.predictedAgeYears)
        }
        lastAgeAssessment = ageAssessment

        if (padEval.isTerminal && ageAssessment.outcome != AgeBandOutcome.COLLECTING) {
            emitTerminalDecision(
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                input = FaceVerificationDecisionInput(
                    facePresent = true,
                    faceQualitySuitable = true,
                    faceDetectionResult = "SINGLE_QUALITY_FACE",
                    ageBand = ageAssessment.ageBand,
                    ageConfidence = ageAssessment.confidence,
                    predictedMedianAgeYears = ageAssessment.medianEstimatedAge,
                    livenessResult = padEval.status,
                    livenessConfidence = padEval.confidence,
                    sessionIsCurrent = (sessionToken == activeSessionToken),
                    packageMatches = (targetPackage == activeTargetPackage),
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
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                accessState = if (padEval.isTerminal) AccessControlState.AGE_BAND_ASSESSMENT else AccessControlState.LIVE_PERSON_CHECK,
                title = "Application Access Restricted",
                statusMessage = "Checking authorized adult presence...",
                challengeInstruction = "Verifying live presence & age band...",
                progressFraction = combinedFraction,
                allowFallback = false
            )
        )
    }

    private fun logRejectedFrame(
        reason: String,
        widthRatio: Float,
        yaw: Float,
        roll: Float,
        leftEye: Float,
        rightEye: Float,
        luma: Float?,
        nowMs: Long
    ) {
        if (nowMs - lastQualityRejectLogMs < 400L) return
        lastQualityRejectLogMs = nowMs
        Log.i(
            TAG_AGE_DIAG,
            String.format(
                Locale.US,
                "FrameRejected: reason=%s widthRatio=%.3f yaw=%.1f roll=%.1f eyes=(%.2f,%.2f) luma=%.3f",
                reason,
                widthRatio,
                yaw,
                roll,
                leftEye,
                rightEye,
                luma ?: -1f
            )
        )
    }

    private fun emitTerminalDecision(
        sessionToken: Long,
        targetPackage: String,
        input: FaceVerificationDecisionInput
    ) {
        val decisionStartMs = SystemClock.elapsedRealtime()
        val result = VerificationDecisionEngine.evaluateFaceVerification(input)
        val decisionMs = (SystemClock.elapsedRealtime() - decisionStartMs).coerceAtLeast(0L)
        isTerminalState = true

        logAgeSessionSummary(result)
        logPerfSummary(result, decisionMs)

        val progress = when (result.finalDecision) {
            FinalAccessDecision.ALLOW_PERMITTED_FACE -> VerificationProgress(
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                accessState = AccessControlState.ADULT_VERIFIED,
                title = "Verification Successful",
                statusMessage = "Access granted.",
                progressFraction = 1f,
                allowFallback = false,
                verificationResult = result
            )
            FinalAccessDecision.CHILD_DENIED -> VerificationProgress(
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                accessState = AccessControlState.CHILD_DETECTED,
                title = "Access Restricted — Child Safety Mode",
                statusMessage = "A child cannot access this protected application.",
                progressFraction = 0f,
                allowFallback = false,
                verificationResult = result
            )
            FinalAccessDecision.SPOOF_DENIED -> VerificationProgress(
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                accessState = AccessControlState.VERIFICATION_FAILED,
                title = "Access Denied",
                statusMessage = "A live person was not detected (photo or screen replay suspected).",
                progressFraction = 0f,
                allowFallback = false,
                verificationResult = result
            )
            FinalAccessDecision.UNCERTAIN_REQUIRE_PIN,
            FinalAccessDecision.SESSION_INVALID_DENY,
            FinalAccessDecision.ALLOW_GUARDIAN_PIN -> VerificationProgress(
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                accessState = AccessControlState.VERIFICATION_FAILED,
                title = "Unable to Verify Presence",
                statusMessage = result.reason,
                progressFraction = 0f,
                allowFallback = result.allowPinFallback,
                verificationResult = result
            )
        }
        listener.onVerificationProgress(progress)
    }

    private fun logAgeSessionSummary(result: VerificationResult) {
        val frames = ageClassifier.snapshotSamples()
        val framesText = frames.joinToString(",") { String.format(Locale.US, "%.4f", it) }
        val assessment = lastAgeAssessment
        val activeSpec = AgeModelRegistry.activeSpec()
        Log.i(
            TAG_AGE_DIAG,
            String.format(
                Locale.US,
                "SUMMARY model=%s frames=[%s] medianProb=%.4f minProb=%.4f maxProb=%.4f " +
                    "medianAge=%.2f stdDev=%.4f childFrameRatio=%.2f ageConfidence=%.2f " +
                    "finalAgeBand=%s liveness=%s livenessConf=%.2f authMethod=%s " +
                    "finalDecision=%s reason=\"%s\" durationMs=%d",
                activeSpec.assetFileName,
                framesText,
                assessment?.medianPermittedProb ?: -1f,
                assessment?.minPermittedProb ?: -1f,
                assessment?.maxPermittedProb ?: -1f,
                assessment?.medianEstimatedAge ?: -1f,
                assessment?.stdDev ?: -1f,
                assessment?.childFrameRatio ?: -1f,
                result.ageConfidence,
                result.ageBand,
                result.livenessResult,
                result.livenessConfidence,
                result.authorizationMethod,
                result.finalDecision,
                result.reason,
                result.verificationDurationMs
            )
        )
        Log.i(
            TAG_ACCESS_DIAG,
            "model=${activeSpec.assetFileName} face=${result.faceDetectionResult} pad=${result.livenessResult} " +
                "ageBand=${result.ageBand} medianProb=${assessment?.medianPermittedProb ?: -1f} " +
                "ageConf=${result.ageConfidence} authMethod=${result.authorizationMethod} " +
                "authState=${result.authorizationState} decision=${result.finalDecision} " +
                "reason=${result.reason}"
        )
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
