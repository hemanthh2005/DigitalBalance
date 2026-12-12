package com.digitalbalance.app.domain.model

import com.digitalbalance.app.data.local.entity.RecommendationEntity

object RecommendationEngine {

    const val DEFAULT_DAILY_GOAL_MINUTES = 180
    const val HIGH_SOCIAL_SHARE_PERCENT = 35f
    const val HIGH_FREQUENCY_SESSIONS = 40

    /**
     * Generates explainable, rule-based healthy usage recommendations directly from
     * actual behavioral risk indicators. Returns an empty list if no real usage is recorded yet.
     * Note: These are deterministic rule-based insights, not predictions from a trained ML model.
     */
    fun generateRecommendations(
        riskResult: RiskAssessmentResult,
        dailyGoalMinutes: Int = DEFAULT_DAILY_GOAL_MINUTES,
        nowMs: Long = System.currentTimeMillis()
    ): List<RecommendationEntity> {
        if (riskResult.totalScreenTimeMs <= 0L && riskResult.totalSessions <= 0) {
            return emptyList()
        }

        val list = mutableListOf<RecommendationEntity>()
        val totalMinutes = (riskResult.totalScreenTimeMs / 60_000L).toInt()
        val formattedTotal = BehavioralAlertEvaluator.formatMinutes(totalMinutes)
        val formattedGoal = BehavioralAlertEvaluator.formatMinutes(dailyGoalMinutes)

        if (dailyGoalMinutes > 0 && (totalMinutes > dailyGoalMinutes || riskResult.screenTimePenalty >= 20)) {
            list.add(
                RecommendationEntity(
                    title = "Take a Screen-Time Break",
                    explanation = "Your screen time ($formattedTotal) is higher than your configured daily goal ($formattedGoal). Consider taking a short break.",
                    reason = "Rule trigger: Daily screen time $formattedTotal > $formattedGoal goal (Score penalty -${riskResult.screenTimePenalty} pts)",
                    suggestedAction = "Step away from your device for 15–20 minutes and enable scheduled focus breaks.",
                    priority = if (totalMinutes >= dailyGoalMinutes + 60) "HIGH" else "MEDIUM",
                    category = "SCREEN_TIME",
                    timestamp = nowMs
                )
            )
        }

        if (riskResult.highRiskPercentage >= HIGH_SOCIAL_SHARE_PERCENT || riskResult.categorySharePenalty >= 15) {
            val highRiskMins = (riskResult.highRiskCategoryTimeMs / 60_000L).toInt()
            val formattedSocial = BehavioralAlertEvaluator.formatMinutes(highRiskMins)
            list.add(
                RecommendationEntity(
                    title = "Set Dedicated Social & Media Windows",
                    explanation = "Social media & video apps are contributing significantly (${riskResult.highRiskPercentage.toInt()}%, $formattedSocial) to your daily screen time. Try setting a dedicated usage window.",
                    reason = "Rule trigger: High-risk app share at ${riskResult.highRiskPercentage.toInt()}% of total usage",
                    suggestedAction = "Schedule two or three 20-minute social windows instead of continuous scrolling.",
                    priority = if (riskResult.highRiskPercentage >= 55f) "HIGH" else "MEDIUM",
                    category = "SOCIAL_MEDIA",
                    timestamp = nowMs
                )
            )
        }

        if (riskResult.totalSessions >= HIGH_FREQUENCY_SESSIONS || riskResult.frequencyPenalty >= 15) {
            list.add(
                RecommendationEntity(
                    title = "Batch App & Notification Checks",
                    explanation = "Frequent app openings (${riskResult.totalSessions} today) may interrupt your concentration. Consider checking notifications at planned intervals.",
                    reason = "Rule trigger: ${riskResult.totalSessions} foreground launches exceeded $HIGH_FREQUENCY_SESSIONS/day concentration threshold",
                    suggestedAction = "Mute non-essential notifications and review updates once every 45–60 minutes.",
                    priority = if (riskResult.totalSessions >= 65) "HIGH" else "MEDIUM",
                    category = "SESSION_FREQUENCY",
                    timestamp = nowMs
                )
            )
        }

        if (list.isEmpty()) {
            list.add(
                RecommendationEntity(
                    title = "Balanced Digital Routine",
                    explanation = "Your application usage ($formattedTotal, ${riskResult.totalSessions} opens) is currently within your configured limits ($formattedGoal). Continue maintaining this pattern.",
                    reason = "Rule evaluation: Low risk score (${riskResult.score}/100) with balanced usage indicators",
                    suggestedAction = "Keep maintaining steady offline breaks throughout the day.",
                    priority = "LOW",
                    category = "HEALTHY",
                    timestamp = nowMs
                )
            )
        }

        return list
    }

    /**
     * Prevents duplicate recommendations within the same local calendar day.
     * - If the same (category, title) already exists today with identical explanation, skips insertion.
     * - If the explanation changed because today's metrics updated, returns an updated entity using the existing id.
     */
    fun reconcileForToday(
        generated: List<RecommendationEntity>,
        existingToday: List<RecommendationEntity>
    ): List<RecommendationEntity> {
        val existingByCategoryAndTitle = existingToday.associateBy { it.category to it.title }
        val toPersist = mutableListOf<RecommendationEntity>()

        for (candidate in generated) {
            val match = existingByCategoryAndTitle[candidate.category to candidate.title]
            if (match == null) {
                toPersist.add(candidate)
            } else if (match.explanation != candidate.explanation || match.reason != candidate.reason) {
                toPersist.add(candidate.copy(id = match.id, isRead = match.isRead))
            }
        }
        return toPersist
    }
}
