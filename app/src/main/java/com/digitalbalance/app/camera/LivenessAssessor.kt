package com.digitalbalance.app.camera

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

enum class LivenessChallenge(val instructionText: String) {
    BLINK_TWICE(
        "Please blink twice naturally, then look straight at the screen."
    ),
    BLINK_AND_HEAD_TURN(
        "Please blink once and turn your head slightly left or right, then look forward."
    )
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
 * Stage 2: Active + Temporal Liveness Verification.
 *
 * Separates live-person verification from single-frame face detection so static photographs
 * or printed pictures on a wall cannot pass liveness. Combines:
 * 1. Randomized active challenge (blink twice vs blink + head yaw turn)
 * 2. Eye state cycle verification (OPEN -> CLOSED -> OPEN; rejects permanently closed or -1f)
 * 3. Multi-frame temporal continuity (>= 6 frames) + non-zero 2D/3D landmark motion
 * 4. Strict fail-closed timeout (static frames fail after timeout)
 *
 * Residual limitation: An RGB camera alone without hardware depth/IR sensors cannot fully
 * prevent sophisticated high-frame-rate video replay attacks if an attacker replays a recording
 * responding to the randomized prompt.
 */
class LivenessAssessor(
    val challenge: LivenessChallenge = if (Random.nextBoolean()) {
        LivenessChallenge.BLINK_AND_HEAD_TURN
    } else {
        LivenessChallenge.BLINK_TWICE
    },
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) {
    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000L
        const val MIN_FACE_WIDTH_RATIO = 0.16f
        const val MIN_CONSECUTIVE_FRAMES = 6
        const val EYE_OPEN_THRESHOLD = 0.55f
        const val EYE_CLOSED_THRESHOLD = 0.30f
        const val HEAD_TURN_ANGLE_DEG = 10.0f
        const val HEAD_CENTER_ANGLE_DEG = 8.0f
        const val MIN_MOTION_ACCUMULATION = 0.015f
        const val STATIC_FRAME_LIMIT = 24
    }

    private enum class EyePhase {
        NEED_INITIAL_OPEN,
        SAW_OPEN_WAITING_BLINK,
        SAW_CLOSED_WAITING_REOPEN
    }

    private var sessionStartMs: Long = -1L
    private var validFrameCount: Int = 0
    private var eyePhase: EyePhase = EyePhase.NEED_INITIAL_OPEN
    private var completedBlinks: Int = 0
    private var sawHeadTurn: Boolean = false
    private var returnedToCenterAfterTurn: Boolean = false
    private var prevNoseX: Float? = null
    private var prevNoseY: Float? = null
    private var prevYaw: Float? = null
    private var accumulatedMotion: Float = 0f
    private var staticStreakCount: Int = 0

    fun reset() {
        sessionStartMs = -1L
        validFrameCount = 0
        eyePhase = EyePhase.NEED_INITIAL_OPEN
        completedBlinks = 0
        sawHeadTurn = false
        returnedToCenterAfterTurn = false
        prevNoseX = null
        prevNoseY = null
        prevYaw = null
        accumulatedMotion = 0f
        staticStreakCount = 0
    }

    fun evaluateFrame(obs: LivenessFrameObservation): LivenessEvaluation {
        if (sessionStartMs < 0L) {
            sessionStartMs = obs.timestampMs
        }

        if (obs.timestampMs - sessionStartMs > timeoutMs) {
            return LivenessEvaluation(
                status = LivenessStatus.FAILED_TIMEOUT,
                challenge = challenge,
                message = "Unable to confirm a live person within time limit. Static images cannot pass verification.",
                progressFraction = 0f
            )
        }

        if (obs.faceCount == 0) {
            // Reset partial progress on tracking loss so a photo swap cannot inherit blink progress
            validFrameCount = 0
            eyePhase = EyePhase.NEED_INITIAL_OPEN
            completedBlinks = 0
            sawHeadTurn = false
            returnedToCenterAfterTurn = false
            prevNoseX = null
            prevNoseY = null
            return LivenessEvaluation(
                status = LivenessStatus.NO_FACE,
                challenge = challenge,
                message = "Checking authorized adult presence... Position your face toward the camera.",
                progressFraction = 0f
            )
        }

        if (obs.faceCount > 1) {
            validFrameCount = 0
            eyePhase = EyePhase.NEED_INITIAL_OPEN
            completedBlinks = 0
            sawHeadTurn = false
            returnedToCenterAfterTurn = false
            prevNoseX = null
            prevNoseY = null
            return LivenessEvaluation(
                status = LivenessStatus.MULTIPLE_FACES,
                challenge = challenge,
                message = "Multiple faces detected. Ensure only one person is in front of the camera.",
                progressFraction = 0f
            )
        }

        if (obs.faceWidthRatio < MIN_FACE_WIDTH_RATIO) {
            return LivenessEvaluation(
                status = LivenessStatus.FACE_TOO_SMALL,
                challenge = challenge,
                message = "Please move slightly closer to the device for verification.",
                progressFraction = 0.1f
            )
        }

        if (obs.leftEyeOpenProb < 0f || obs.rightEyeOpenProb < 0f) {
            return LivenessEvaluation(
                status = LivenessStatus.EYES_UNAVAILABLE,
                challenge = challenge,
                message = "Face unclear. Ensure eyes and face are well-lit and unobstructed.",
                progressFraction = 0.1f
            )
        }

        validFrameCount++

        // Measure inter-frame landmark & yaw variance to reject stationary photos
        val pNoseX = prevNoseX
        val pNoseY = prevNoseY
        val pYaw = prevYaw
        if (pNoseX != null && pNoseY != null && pYaw != null) {
            val noseDelta = hypot((obs.noseXNormalized - pNoseX).toDouble(), (obs.noseYNormalized - pNoseY).toDouble()).toFloat()
            val yawDelta = abs(obs.headEulerAngleY - pYaw)
            val combinedDelta = noseDelta + (yawDelta / 45f)
            accumulatedMotion += combinedDelta
            if (combinedDelta < 0.0025f && abs(obs.leftEyeOpenProb - 0.5f) > 0f) {
                staticStreakCount++
            } else {
                staticStreakCount = 0
            }
        }
        prevNoseX = obs.noseXNormalized
        prevNoseY = obs.noseYNormalized
        prevYaw = obs.headEulerAngleY

        // Update blink state machine
        val bothOpen = obs.leftEyeOpenProb >= EYE_OPEN_THRESHOLD && obs.rightEyeOpenProb >= EYE_OPEN_THRESHOLD
        val bothClosed = obs.leftEyeOpenProb <= EYE_CLOSED_THRESHOLD && obs.rightEyeOpenProb <= EYE_CLOSED_THRESHOLD

        when (eyePhase) {
            EyePhase.NEED_INITIAL_OPEN -> {
                if (bothOpen) eyePhase = EyePhase.SAW_OPEN_WAITING_BLINK
            }
            EyePhase.SAW_OPEN_WAITING_BLINK -> {
                if (bothClosed) eyePhase = EyePhase.SAW_CLOSED_WAITING_REOPEN
            }
            EyePhase.SAW_CLOSED_WAITING_REOPEN -> {
                if (bothOpen) {
                    completedBlinks++
                    eyePhase = EyePhase.SAW_OPEN_WAITING_BLINK
                }
            }
        }

        // Track head yaw turn + center return
        if (abs(obs.headEulerAngleY) >= HEAD_TURN_ANGLE_DEG) {
            sawHeadTurn = true
        } else if (sawHeadTurn && abs(obs.headEulerAngleY) <= HEAD_CENTER_ANGLE_DEG) {
            returnedToCenterAfterTurn = true
        }

        val challengeSatisfied = when (challenge) {
            LivenessChallenge.BLINK_TWICE -> completedBlinks >= 2
            LivenessChallenge.BLINK_AND_HEAD_TURN -> completedBlinks >= 1 && sawHeadTurn && returnedToCenterAfterTurn
        }

        val motionVerified = accumulatedMotion >= MIN_MOTION_ACCUMULATION
        val framesSatisfied = validFrameCount >= MIN_CONSECUTIVE_FRAMES

        if (staticStreakCount >= STATIC_FRAME_LIMIT && !challengeSatisfied) {
            return LivenessEvaluation(
                status = LivenessStatus.STATIC_INPUT_SUSPECTED,
                challenge = challenge,
                message = "Static face detected. ${challenge.instructionText}",
                progressFraction = 0.25f
            )
        }

        if (challengeSatisfied && motionVerified && framesSatisfied) {
            return LivenessEvaluation(
                status = LivenessStatus.PASSED,
                challenge = challenge,
                message = "Live person confirmed. Evaluating age band...",
                progressFraction = 1.0f
            )
        }

        val progress = when (challenge) {
            LivenessChallenge.BLINK_TWICE -> {
                val blinkProg = (completedBlinks.coerceAtMost(2) / 2f) * 0.8f
                val frameProg = (validFrameCount.coerceAtMost(MIN_CONSECUTIVE_FRAMES) / MIN_CONSECUTIVE_FRAMES.toFloat()) * 0.2f
                (blinkProg + frameProg).coerceIn(0.15f, 0.95f)
            }
            LivenessChallenge.BLINK_AND_HEAD_TURN -> {
                var score = 0f
                if (completedBlinks >= 1) score += 0.45f
                if (sawHeadTurn) score += 0.25f
                if (returnedToCenterAfterTurn) score += 0.2f
                if (framesSatisfied) score += 0.1f
                score.coerceIn(0.15f, 0.95f)
            }
        }

        return LivenessEvaluation(
            status = LivenessStatus.IN_PROGRESS,
            challenge = challenge,
            message = challenge.instructionText,
            progressFraction = progress
        )
    }
}
