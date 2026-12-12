package com.digitalbalance.app

import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.domain.model.BehavioralRiskEngine
import com.digitalbalance.app.domain.model.RecommendationEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RecommendationEngineTest {

    @Test
    fun testEmptyUsageProducesNoFakeRecommendations() {
        val risk = BehavioralRiskEngine.calculateRiskScore(emptyList())
        val recs = RecommendationEngine.generateRecommendations(risk, dailyGoalMinutes = 180)
        assertTrue(recs.isEmpty())
    }

    @Test
    fun testHighScreenTimeHighSocialAndFrequentCheckingGenerateTargetedRecommendations() {
        val usage = listOf(
            AppUsageEntity(
                date = "2026-12-09",
                packageName = "com.instagram.android",
                appName = "Instagram",
                category = "SOCIAL",
                foregroundTimeMs = 150 * 60_000L,
                sessionCount = 35,
                isSocialMedia = true
            ),
            AppUsageEntity(
                date = "2026-12-09",
                packageName = "com.android.chrome",
                appName = "Chrome",
                category = "PRODUCTIVITY",
                foregroundTimeMs = 60 * 60_000L,
                sessionCount = 15,
                isSocialMedia = false
            )
        )
        val risk = BehavioralRiskEngine.calculateRiskScore(usage)
        val recs = RecommendationEngine.generateRecommendations(risk, dailyGoalMinutes = 180)

        val categories = recs.map { it.category }.toSet()
        assertTrue(categories.contains("SCREEN_TIME"))
        assertTrue(categories.contains("SOCIAL_MEDIA"))
        assertTrue(categories.contains("SESSION_FREQUENCY"))
        assertEquals(3, recs.size)
        assertTrue(recs.all { it.reason.isNotBlank() && it.explanation.isNotBlank() })
    }

    @Test
    fun testBalancedUsageGeneratesSinglePositiveRecommendation() {
        val usage = listOf(
            AppUsageEntity(
                date = "2026-12-09",
                packageName = "com.android.chrome",
                appName = "Chrome",
                category = "PRODUCTIVITY",
                foregroundTimeMs = 45 * 60_000L,
                sessionCount = 10,
                isSocialMedia = false
            )
        )
        val risk = BehavioralRiskEngine.calculateRiskScore(usage)
        val recs = RecommendationEngine.generateRecommendations(risk, dailyGoalMinutes = 180)

        assertEquals(1, recs.size)
        assertEquals("HEALTHY", recs[0].category)
    }

    @Test
    fun testDuplicatePreventionReconcilesIdenticalAndUpdatedRecommendations() {
        val usage = listOf(
            AppUsageEntity(
                date = "2026-12-09",
                packageName = "com.android.chrome",
                appName = "Chrome",
                category = "PRODUCTIVITY",
                foregroundTimeMs = 45 * 60_000L,
                sessionCount = 10,
                isSocialMedia = false
            )
        )
        val risk = BehavioralRiskEngine.calculateRiskScore(usage)
        val firstRun = RecommendationEngine.generateRecommendations(risk, dailyGoalMinutes = 180, nowMs = 1000L)
            .mapIndexed { idx, r -> r.copy(id = (idx + 1).toLong()) }

        // Identical refresh should skip inserting duplicates
        val secondRunRaw = RecommendationEngine.generateRecommendations(risk, dailyGoalMinutes = 180, nowMs = 2000L)
        val reconciledUnchanged = RecommendationEngine.reconcileForToday(secondRunRaw, firstRun)
        assertTrue(reconciledUnchanged.isEmpty())

        // Changed usage metrics should update existing row id rather than creating duplicate row
        val increasedUsage = listOf(usage[0].copy(foregroundTimeMs = 90 * 60_000L))
        val updatedRisk = BehavioralRiskEngine.calculateRiskScore(increasedUsage)
        val thirdRunRaw = RecommendationEngine.generateRecommendations(updatedRisk, dailyGoalMinutes = 180, nowMs = 3000L)
        val reconciledUpdated = RecommendationEngine.reconcileForToday(thirdRunRaw, firstRun)
        assertEquals(1, reconciledUpdated.size)
        assertEquals(1L, reconciledUpdated[0].id)
    }
}
