package com.digitalbalance.app

import com.digitalbalance.app.camera.AgeBandCategory
import com.digitalbalance.app.camera.AgeBandClassifier
import com.digitalbalance.app.camera.AgeBandOutcome
import com.digitalbalance.app.camera.AgeModelMode
import com.digitalbalance.app.camera.AgeModelRegistry
import com.digitalbalance.app.camera.LivenessAssessor
import com.digitalbalance.app.camera.LivenessChallenge
import com.digitalbalance.app.camera.LivenessFrameObservation
import com.digitalbalance.app.camera.LivenessStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
        val assessor = LivenessAssessor(challenge = LivenessChallenge.PASSIVE_TEMPORAL)
        val result = assessor.evaluateFrame(obs(ts = 1000L))
        assertNotEquals(LivenessStatus.PASSED, result.status)
        assertEquals(LivenessStatus.IN_PROGRESS, result.status)
    }

    @Test
    fun staticPhotoFrames_areSuspectedThenFailTimeout() {
        val assessor = LivenessAssessor(timeoutMs = 3000L)
        var lastStatus = LivenessStatus.IN_PROGRESS
        for (i in 0 until 20) {
            lastStatus = assessor.evaluateFrame(obs(ts = 1000L + i * 110L)).status
        }
        assertEquals(LivenessStatus.STATIC_INPUT_SUSPECTED, lastStatus)

        val timeoutResult = assessor.evaluateFrame(obs(ts = 5000L))
        assertEquals(LivenessStatus.FAILED_TIMEOUT, timeoutResult.status)
    }

    @Test
    fun missingEyeClassification_failsClosedAsUnavailable() {
        val assessor = LivenessAssessor()
        val result = assessor.evaluateFrame(obs(ts = 1000L, leftEye = -1f, rightEye = -1f))
        assertEquals(LivenessStatus.EYES_UNAVAILABLE, result.status)
    }

    @Test
    fun multipleFaces_resetsProgressAndBlocks() {
        val assessor = LivenessAssessor()
        assessor.evaluateFrame(obs(ts = 1000L, noseX = 0.50f))
        assessor.evaluateFrame(obs(ts = 1150L, noseX = 0.51f))
        assessor.evaluateFrame(obs(ts = 1300L, noseX = 0.52f))
        assessor.evaluateFrame(obs(ts = 1450L, noseX = 0.53f))

        val multi = assessor.evaluateFrame(obs(ts = 1600L, faceCount = 2))
        assertEquals(LivenessStatus.MULTIPLE_FACES, multi.status)

        // Immediately returning to single face cannot pass in 1 frame because streak was wiped
        val after = assessor.evaluateFrame(obs(ts = 1750L, noseX = 0.54f))
        assertNotEquals(LivenessStatus.PASSED, after.status)
    }

    @Test
    fun passiveTemporalNaturalMotion_passesFastWithinOneSecond() {
        val assessor = LivenessAssessor()
        val frames = listOf(
            obs(ts = 1000L, leftEye = 0.90f, rightEye = 0.90f, noseX = 0.500f, yaw = 0f),
            obs(ts = 1150L, leftEye = 0.88f, rightEye = 0.89f, noseX = 0.504f, yaw = 0.5f),
            obs(ts = 1300L, leftEye = 0.82f, rightEye = 0.84f, noseX = 0.508f, yaw = 1.0f),
            obs(ts = 1450L, leftEye = 0.89f, rightEye = 0.90f, noseX = 0.505f, yaw = 0.4f),
            obs(ts = 1600L, leftEye = 0.91f, rightEye = 0.90f, noseX = 0.509f, yaw = 0.9f)
        )
        var status = LivenessStatus.IN_PROGRESS
        frames.forEach { status = assessor.evaluateFrame(it).status }
        assertEquals(LivenessStatus.PASSED, status)
    }

    @Test
    fun ageClassifier_calibratedProbabilityWindow_matchesPythonPolicy() {
        val spec = AgeModelRegistry.MOBILENET_V3_SMALL_V1_SPEC
        val classifier = AgeBandClassifier(requiredSamples = 5)

        val permitted = classifier.evaluateProbabilityWindow(listOf(0.84f, 0.88f, 0.90f, 0.86f, 0.91f), spec)
        assertEquals(AgeBandOutcome.ADULT, permitted.outcome)
        assertEquals(AgeBandCategory.PERMITTED_AGE_BAND_15_PLUS, permitted.ageBand)

        val child = classifier.evaluateProbabilityWindow(listOf(0.06f, 0.11f, 0.08f, 0.14f, 0.12f), spec)
        assertEquals(AgeBandOutcome.CHILD, child.outcome)
        assertEquals(AgeBandCategory.CHILD_0_TO_14, child.ageBand)

        val borderline = classifier.evaluateProbabilityWindow(listOf(0.41f, 0.48f, 0.44f, 0.50f, 0.45f), spec)
        assertEquals(AgeBandOutcome.UNCERTAIN, borderline.outcome)
        assertEquals(AgeBandCategory.UNCERTAIN, borderline.ageBand)

        val highSpread = classifier.evaluateProbabilityWindow(listOf(0.42f, 0.88f, 0.85f, 0.90f, 0.87f), spec)
        assertEquals(AgeBandOutcome.UNCERTAIN, highSpread.outcome)

        val singleChildDip = classifier.evaluateProbabilityWindow(listOf(0.21f, 0.72f, 0.75f, 0.73f, 0.74f), spec)
        assertEquals(AgeBandOutcome.UNCERTAIN, singleChildDip.outcome)
    }

    @Test
    fun ageClassifier_calibratedInvalidProbabilitySamples_neverClassifyAsAdult() {
        val spec = AgeModelRegistry.MOBILENET_V3_SMALL_V1_SPEC
        val classifier = AgeBandClassifier(requiredSamples = 5)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addProbabilitySampleAndEvaluate(null, spec).outcome)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addProbabilitySampleAndEvaluate(Float.NaN, spec).outcome)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addProbabilitySampleAndEvaluate(-0.05f, spec).outcome)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addProbabilitySampleAndEvaluate(1.05f, spec).outcome)

        assertNull(AgeModelRegistry.logitToCalibratedPermittedProb(Float.NaN, spec))
        assertNull(AgeModelRegistry.logitToCalibratedPermittedProb(Float.POSITIVE_INFINITY, spec))
        val mid = AgeModelRegistry.logitToCalibratedPermittedProb(0f, spec)
        assertNotNull(mid)
        assertTrue(mid!! in 0.49f..0.51f)
    }

    @Test
    fun ageClassifier_legacyRollbackMethodsStillWork() {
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

        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addSampleAndEvaluate(null).outcome)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addSampleAndEvaluate(Float.NaN).outcome)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addSampleAndEvaluate(-5f).outcome)
        assertEquals(AgeBandOutcome.UNCERTAIN, classifier.addSampleAndEvaluate(200f).outcome)
        assertEquals("model_age_nonq.tflite", AgeModelRegistry.specFor(AgeModelMode.LEGACY_UTKFACE_REGRESSION_BACKUP).assetFileName)
    }
}
