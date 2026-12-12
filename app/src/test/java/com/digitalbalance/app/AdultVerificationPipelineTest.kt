package com.digitalbalance.app

import com.digitalbalance.app.camera.AgeBandClassifier
import com.digitalbalance.app.camera.AgeBandOutcome
import com.digitalbalance.app.camera.LivenessAssessor
import com.digitalbalance.app.camera.LivenessChallenge
import com.digitalbalance.app.camera.LivenessFrameObservation
import com.digitalbalance.app.camera.LivenessStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AdultVerificationPipelineTest {

    private fun obs(
        ts: Long,
        faceCount: Int = 1,
        widthRatio: Float = 0.35f,
        leftEye: Float = 0.90f,
        rightEye: Float = 0.90f,
        yaw: Float = 0f,
        noseX: Float = 0.50f,
        noseY: Float = 0.50f
    ) = LivenessFrameObservation(
        timestampMs = ts,
        faceCount = faceCount,
        faceWidthRatio = widthRatio,
        leftEyeOpenProb = leftEye,
        rightEyeOpenProb = rightEye,
        headEulerAngleY = yaw,
        headEulerAngleZ = 0f,
        noseXNormalized = noseX,
        noseYNormalized = noseY
    )

    @Test
    fun singleFrame_cannotPassLiveness() {
        val assessor = LivenessAssessor(challenge = LivenessChallenge.BLINK_TWICE)
        val result = assessor.evaluateFrame(obs(ts = 1000L))
        assertNotEquals(LivenessStatus.PASSED, result.status)
        assertEquals(LivenessStatus.IN_PROGRESS, result.status)
    }

    @Test
    fun staticPhotoFrames_areSuspectedThenFailTimeout() {
        val assessor = LivenessAssessor(challenge = LivenessChallenge.BLINK_TWICE, timeoutMs = 6000L)
        var lastStatus = LivenessStatus.IN_PROGRESS
        for (i in 0 until 26) {
            lastStatus = assessor.evaluateFrame(obs(ts = 1000L + i * 200L)).status
        }
        assertEquals(LivenessStatus.STATIC_INPUT_SUSPECTED, lastStatus)

        val timeoutResult = assessor.evaluateFrame(obs(ts = 7500L))
        assertEquals(LivenessStatus.FAILED_TIMEOUT, timeoutResult.status)
    }

    @Test
    fun missingEyeClassification_failsClosedAsUnavailable() {
        val assessor = LivenessAssessor(challenge = LivenessChallenge.BLINK_TWICE)
        val result = assessor.evaluateFrame(obs(ts = 1000L, leftEye = -1f, rightEye = -1f))
        assertEquals(LivenessStatus.EYES_UNAVAILABLE, result.status)
    }

    @Test
    fun multipleFaces_resetsProgressAndBlocks() {
        val assessor = LivenessAssessor(challenge = LivenessChallenge.BLINK_TWICE)
        assessor.evaluateFrame(obs(ts = 1000L, leftEye = 0.9f, rightEye = 0.9f))
        assessor.evaluateFrame(obs(ts = 1200L, leftEye = 0.1f, rightEye = 0.1f))
        assessor.evaluateFrame(obs(ts = 1400L, leftEye = 0.9f, rightEye = 0.9f))

        val multi = assessor.evaluateFrame(obs(ts = 1600L, faceCount = 2))
        assertEquals(LivenessStatus.MULTIPLE_FACES, multi.status)

        // Single subsequent blink must NOT reach PASSED because first blink was wiped
        val after = assessor.evaluateFrame(obs(ts = 1800L, leftEye = 0.1f, rightEye = 0.1f, noseX = 0.53f))
        assertNotEquals(LivenessStatus.PASSED, after.status)
    }

    @Test
    fun blinkTwiceWithNaturalMotion_passesLiveness() {
        val assessor = LivenessAssessor(challenge = LivenessChallenge.BLINK_TWICE)
        val frames = listOf(
            obs(ts = 1000L, leftEye = 0.9f, rightEye = 0.9f, noseX = 0.50f),
            obs(ts = 1200L, leftEye = 0.1f, rightEye = 0.1f, noseX = 0.51f),
            obs(ts = 1400L, leftEye = 0.9f, rightEye = 0.9f, noseX = 0.50f),
            obs(ts = 1600L, leftEye = 0.1f, rightEye = 0.1f, noseX = 0.52f),
            obs(ts = 1800L, leftEye = 0.9f, rightEye = 0.9f, noseX = 0.50f),
            obs(ts = 2000L, leftEye = 0.9f, rightEye = 0.9f, noseX = 0.51f)
        )
        var status = LivenessStatus.IN_PROGRESS
        frames.forEach { status = assessor.evaluateFrame(it).status }
        assertEquals(LivenessStatus.PASSED, status)
    }

    @Test
    fun blinkAndHeadTurnWithNaturalMotion_passesLiveness() {
        val assessor = LivenessAssessor(challenge = LivenessChallenge.BLINK_AND_HEAD_TURN)
        val frames = listOf(
            obs(ts = 1000L, leftEye = 0.9f, rightEye = 0.9f, yaw = 0f),
            obs(ts = 1200L, leftEye = 0.1f, rightEye = 0.1f, yaw = 2f),
            obs(ts = 1400L, leftEye = 0.9f, rightEye = 0.9f, yaw = 14f),
            obs(ts = 1600L, leftEye = 0.9f, rightEye = 0.9f, yaw = 16f),
            obs(ts = 1800L, leftEye = 0.9f, rightEye = 0.9f, yaw = 4f),
            obs(ts = 2000L, leftEye = 0.9f, rightEye = 0.9f, yaw = 1f)
        )
        var status = LivenessStatus.IN_PROGRESS
        frames.forEach { status = assessor.evaluateFrame(it).status }
        assertEquals(LivenessStatus.PASSED, status)
    }

    @Test
    fun ageClassifier_identifiesConfidentAdultAndChildAndBorderline() {
        val classifier = AgeBandClassifier(requiredSamples = 4)

        val adult = classifier.evaluateWindow(listOf(27f, 29f, 28f, 31f))
        assertEquals(AgeBandOutcome.ADULT, adult.outcome)

        val child = classifier.evaluateWindow(listOf(8f, 10f, 9f, 11f))
        assertEquals(AgeBandOutcome.CHILD, child.outcome)

        val borderline = classifier.evaluateWindow(listOf(17f, 18f, 19f, 20f))
        assertEquals(AgeBandOutcome.UNCERTAIN, borderline.outcome)

        val noisy = classifier.evaluateWindow(listOf(11f, 28f, 13f, 34f))
        assertEquals(AgeBandOutcome.UNCERTAIN, noisy.outcome)

        val adultWithLowDip = classifier.evaluateWindow(listOf(17.5f, 25f, 26f, 27f))
        assertEquals(AgeBandOutcome.UNCERTAIN, adultWithLowDip.outcome)
    }

    @Test
    fun ageClassifier_invalidSamples_neverClassifyAsAdult() {
        val classifier = AgeBandClassifier(requiredSamples = 4)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addSampleAndEvaluate(null).outcome)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addSampleAndEvaluate(Float.NaN).outcome)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addSampleAndEvaluate(-5f).outcome)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addSampleAndEvaluate(200f).outcome)
    }
}
