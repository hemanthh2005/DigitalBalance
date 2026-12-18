package com.digitalbalance.app.camera

import kotlin.math.abs
import kotlin.math.hypot

enum class LivenessChallenge(val instructionText: String) {
    PASSIVE_TEMPORAL("Checking adult presence..."),
    BLINK_TWICE("Checking adult presence..."),
    BLINK_AND_HEAD_TURN("Checking adult presence...")
}

enum class LivenessStatus {
    IN_PROGRESS,
    NO_FACE,
    MULTIPLE_FACES,
    FACE_TOO_SMALL,
    EYES_UNAVAILABLE,
    STATIC_INPUT_SUSPECTED,
    PASSED,
    FAILED_TIMEOUT
}

data class LivenessFrameObservation(
    val timestampMs: Long,
    val faceCount: Int,
    val faceWidthRatio: Float, // boundingBox.width / imageWidth
    val leftEyeOpenProb: Float, // [0..1], -1f if unavailable
    val rightEyeOpenProb: Float, // [0..1], -1f if unavailable
    val headEulerAngleY: Float, // yaw in degrees
    val headEulerAngleZ: Float, // roll in degrees
    val noseXNormalized: Float, // noseX / imageWidth
    val noseYNormalized: Float  // noseY / imageHeight
)

data class LivenessEvaluation(
    val status: LivenessStatus,
    val challenge: LivenessChallenge,
    val message: String,
    val progressFraction: Float
)

/**
 * Stage 2: Fast Passive + Temporal Liveness Verification.
 *
 * Designed to avoid sluggish blink-twice or head-turn choreography while still separating
 * live human presence from static printed/wall photographs:
 * 1. Continuous single-face frame sequence (>= 5 frames over >= 550 ms window)
 * 2. Live eye openness & physiological micro-variation check (rejects unavailable -1f or closed eyes)
 * 3. Temporal landmark/yaw micro-motion accumulation (rejects completely motionless inputs)
 * 4. Strict fail-closed timeout when liveness consistency is not met
 *
 * Residual limitation: An RGB camera alone without depth/IR hardware cannot guarantee full
 * defense against high-frame-rate video replay attacks.
 */
class LivenessAssessor(
    val challenge: LivenessChallenge = LivenessChallenge.PASSIVE_TEMPORAL,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 6_500L
        const val MIN_FACE_WIDTH_RATIO = 0.16f
        const val MIN_CONSECUTIVE_FRAMES = 5
        const val MIN_ELAPSED_SPAN_MS = 550L
        const val EYE_MIN_PRESENT_PROB = 0.30f
        const val EYE_OPEN_THRESHOLD = 0.50f
        const val MIN_MOTION_ACCUMULATION = 0.008f
        const val MIN_EYE_VARIANCE_SUM = 0.025f
        const val STATIC_FRAME_LIMIT = 18
    }

    private var sessionStartMs: Long = -1L
    private var firstValidFrameMs: Long = -1L
    private var validFrameCount: Int = 0
    private var prevNoseX: Float? = null
    private var prevNoseY: Float? = null
    private var prevYaw: Float? = null
    private var prevLeftEye: Float? = null
    private var prevRightEye: Float? = null
    private var accumulatedMotion: Float = 0f
    private var accumulatedEyeVariance: Float = 0f
    private var staticStreakCount: Int = 0
    private var sawSufficientOpenEyes: Boolean = false

    fun reset() {
        sessionStartMs = -1L
        firstValidFrameMs = -1L
        validFrameCount = 0
        prevNoseX = null
        prevNoseY = null
        prevYaw = null
        prevLeftEye = null
        prevRightEye = null
        accumulatedMotion = 0f
        accumulatedEyeVariance = 0f
        staticStreakCount = 0
        sawSufficientOpenEyes = false
    }

    private fun resetTrackingStreak() {
        firstValidFrameMs = -1L
        validFrameCount = 0
        prevNoseX = null
        prevNoseY = null
        prevYaw = null
        prevLeftEye = null
        prevRightEye = null
        accumulatedMotion = 0f
        accumulatedEyeVariance = 0f
        staticStreakCount = 0
        sawSufficientOpenEyes = false
    }

    fun evaluateFrame(obs: LivenessFrameObservation): LivenessEvaluation {
        if (sessionStartMs < 0L) {
            sessionStartMs = obs.timestampMs
        }

        if (obs.timestampMs - sessionStartMs > timeoutMs) {
            return LivenessEvaluation(
                status = LivenessStatus.FAILED_TIMEOUT,
                challenge = challenge,
                message = "Unable to verify live adult presence within time limit.",
                progressFraction = 0f
            )
        }

        if (obs.faceCount == 0) {
            resetTrackingStreak()
            return LivenessEvaluation(
                status = LivenessStatus.NO_FACE,
                challenge = challenge,
                message = "Checking adult presence...",
                progressFraction = 0.08f
            )
        }

        if (obs.faceCount > 1) {
            resetTrackingStreak()
            return LivenessEvaluation(
                status = LivenessStatus.MULTIPLE_FACES,
                challenge = challenge,
                message = "Multiple faces detected. Ensure only one person is present.",
                progressFraction = 0f
            )
        }

        if (obs.faceWidthRatio < MIN_FACE_WIDTH_RATIO) {
            return LivenessEvaluation(
                status = LivenessStatus.FACE_TOO_SMALL,
                challenge = challenge,
                message = "Hold device closer for verification.",
                progressFraction = 0.15f
            )
        }

        if (obs.leftEyeOpenProb < 0f || obs.rightEyeOpenProb < 0f) {
            return LivenessEvaluation(
                status = LivenessStatus.EYES_UNAVAILABLE,
                challenge = challenge,
                message = "Face unclear. Ensure even lighting and unobstructed eyes.",
                progressFraction = 0.15f
            )
        }

        if (firstValidFrameMs < 0L) {
            firstValidFrameMs = obs.timestampMs
        }
        validFrameCount++

        if (obs.leftEyeOpenProb >= EYE_OPEN_THRESHOLD && obs.rightEyeOpenProb >= EYE_OPEN_THRESHOLD) {
            sawSufficientOpenEyes = true
        } else if (obs.leftEyeOpenProb < EYE_MIN_PRESENT_PROB && obs.rightEyeOpenProb < EYE_MIN_PRESENT_PROB && !sawSufficientOpenEyes) {
            // Do not advance if eyes remain closed across entire initial capture
            return LivenessEvaluation(
                status = LivenessStatus.EYES_UNAVAILABLE,
                challenge = challenge,
                message = "Look toward the screen to verify.",
                progressFraction = 0.2f
            )
        }

        val pNoseX = prevNoseX
        val pNoseY = prevNoseY
        val pYaw = prevYaw
        val pLeft = prevLeftEye
        val pRight = prevRightEye

        if (pNoseX != null && pNoseY != null && pYaw != null && pLeft != null && pRight != null) {
            val noseDelta = hypot((obs.noseXNormalized - pNoseX).toDouble(), (obs.noseYNormalized - pNoseY).toDouble()).toFloat()
            val yawDelta = abs(obs.headEulerAngleY - pYaw)
            val combinedDelta = noseDelta + (yawDelta / 45f)
            accumulatedMotion += combinedDelta

            val eyeDelta = abs(obs.leftEyeOpenProb - pLeft) + abs(obs.rightEyeOpenProb - pRight)
            accumulatedEyeVariance += eyeDelta

            if (combinedDelta < 0.0018f && eyeDelta < 0.004f) {
                staticStreakCount++
            } else {
                staticStreakCount = 0
            }
        }

        prevNoseX = obs.noseXNormalized
        prevNoseY = obs.noseYNormalized
        prevYaw = obs.headEulerAngleY
        prevLeftEye = obs.leftEyeOpenProb
        prevRightEye = obs.rightEyeOpenProb

        val elapsedValidMs = obs.timestampMs - firstValidFrameMs
        val framesSatisfied = validFrameCount >= MIN_CONSECUTIVE_FRAMES && elapsedValidMs >= MIN_ELAPSED_SPAN_MS
        val naturalSignalPresent = accumulatedMotion >= MIN_MOTION_ACCUMULATION || accumulatedEyeVariance >= MIN_EYE_VARIANCE_SUM

        if (staticStreakCount >= STATIC_FRAME_LIMIT && !naturalSignalPresent) {
            return LivenessEvaluation(
                status = LivenessStatus.STATIC_INPUT_SUSPECTED,
                challenge = challenge,
                message = "Static input detected. Unable to confirm live adult presence.",
                progressFraction = 0.2f
            )
        }

        if (framesSatisfied && sawSufficientOpenEyes && naturalSignalPresent) {
            return LivenessEvaluation(
                status = LivenessStatus.PASSED,
                challenge = challenge,
                message = "Checking adult presence...",
                progressFraction = 1.0f
            )
        }

        val frameRatio = (validFrameCount.toFloat() / MIN_CONSECUTIVE_FRAMES.toFloat()).coerceIn(0.2f, 0.9f)
        return LivenessEvaluation(
            status = LivenessStatus.IN_PROGRESS,
            challenge = challenge,
            message = "Checking adult presence...",
            progressFraction = frameRatio
        )
    }
}
