package com.digitalbalance.app.domain.model

import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.data.local.entity.NotificationEntity
import java.util.Calendar
import java.util.TimeZone

enum class EvaluationWindow(val displayName: String, val defaultHour: Int) {
    MORNING("Morning", 9),
    AFTERNOON("Afternoon", 14),
    EVENING("Evening", 20),
    ON_APP_REFRESH("Manual / App Refresh", -1)
}

object AlertTypes {
    const val HIGH_SCREEN_TIME = "ALERT_SCREEN_TIME"
    const val EXCESSIVE_SOCIAL_MEDIA = "ALERT_SOCIAL_MEDIA"
    const val FREQUENT_CHECKING = "ALERT_FREQUENT_CHECKING"
    const val USAGE_INCREASE_VS_YESTERDAY = "ALERT_USAGE_SPIKE"
    const val CHILD_MODE_EVENT = "CHILD_MODE"
}

/**
 * Pure behavioral alert decision engine derived strictly from actual UsageStatsManager data.
 * Prevents duplicate alerts within the same local calendar day.
 */
object BehavioralAlertEvaluator {

    const val EXCESSIVE_SOCIAL_MINUTES_THRESHOLD = 60
    const val EXCESSIVE_SOCIAL_SHARE_PERCENT_THRESHOLD = 40f
    const val FREQUENT_CHECKING_SESSIONS_THRESHOLD = 45
    const val SIGNIFICANT_INCREASE_MINUTES_THRESHOLD = 30
    const val SIGNIFICANT_INCREASE_RATIO_THRESHOLD = 1.35f
    const val MIN_YESTERDAY_BASELINE_MINUTES = 15

    fun evaluate(
        todayUsage: List<AppUsageEntity>,
        yesterdayUsage: List<AppUsageEntity>,
        dailyGoalMinutes: Int,
        notificationsEnabled: Boolean,
        existingTodayNotifications: List<NotificationEntity>,
        nowMs: Long = System.currentTimeMillis()
    ): List<NotificationEntity> {
        if (!notificationsEnabled || todayUsage.isEmpty()) {
            return emptyList()
        }

        val existingTypesToday = existingTodayNotifications.map { it.type }.toSet()
        val alerts = mutableListOf<NotificationEntity>()

        val todayTotalMs = todayUsage.sumOf { it.foregroundTimeMs }
        val todayMinutes = (todayTotalMs / 60_000L).toInt()
        val yesterdayTotalMs = yesterdayUsage.sumOf { it.foregroundTimeMs }
        val yesterdayMinutes = (yesterdayTotalMs / 60_000L).toInt()

        val socialMs = todayUsage.filter { it.isSocialMedia || it.category.equals("SOCIAL", ignoreCase = true) }
            .sumOf { it.foregroundTimeMs }
        val socialMinutes = (socialMs / 60_000L).toInt()
        val socialSharePct = if (todayTotalMs > 0L) (socialMs.toFloat() / todayTotalMs.toFloat()) * 100f else 0f

        val totalSessions = todayUsage.sumOf { it.sessionCount }

        // 1. High daily screen-time alert
        if (dailyGoalMinutes > 0 &&
            todayMinutes >= dailyGoalMinutes &&
            !existingTypesToday.contains(AlertTypes.HIGH_SCREEN_TIME)
        ) {
            alerts.add(
                NotificationEntity(
                    title = "High Daily Screen Time",
                    message = "Today's screen time (${formatMinutes(todayMinutes)}) has reached your daily goal of ${formatMinutes(dailyGoalMinutes)}.",
                    type = AlertTypes.HIGH_SCREEN_TIME,
                    timestamp = nowMs,
                    isRead = false
                )
            )
        }

        // 2. Excessive social-media usage alert
        if ((socialMinutes >= EXCESSIVE_SOCIAL_MINUTES_THRESHOLD &&
                (socialSharePct >= EXCESSIVE_SOCIAL_SHARE_PERCENT_THRESHOLD || socialMinutes >= 90)) &&
            !existingTypesToday.contains(AlertTypes.EXCESSIVE_SOCIAL_MEDIA)
        ) {
            alerts.add(
                NotificationEntity(
                    title = "Excessive Social Media Usage",
                    message = "Social media apps account for ${formatMinutes(socialMinutes)} (${socialSharePct.toInt()}% of today's screen time).",
                    type = AlertTypes.EXCESSIVE_SOCIAL_MEDIA,
                    timestamp = nowMs,
                    isRead = false
                )
            )
        }

        // 3. Frequent application checking alert
        if (totalSessions >= FREQUENT_CHECKING_SESSIONS_THRESHOLD &&
            !existingTypesToday.contains(AlertTypes.FREQUENT_CHECKING)
        ) {
            alerts.add(
                NotificationEntity(
                    title = "Frequent App Checking",
                    message = "$totalSessions app launches recorded today, indicating frequent checking cycles.",
                    type = AlertTypes.FREQUENT_CHECKING,
                    timestamp = nowMs,
                    isRead = false
                )
            )
        }

        // 4. Significant increase compared with previous day
        if (yesterdayMinutes >= MIN_YESTERDAY_BASELINE_MINUTES &&
            todayMinutes - yesterdayMinutes >= SIGNIFICANT_INCREASE_MINUTES_THRESHOLD &&
            todayMinutes >= (yesterdayMinutes * SIGNIFICANT_INCREASE_RATIO_THRESHOLD).toInt() &&
            !existingTypesToday.contains(AlertTypes.USAGE_INCREASE_VS_YESTERDAY)
        ) {
            val diffMinutes = todayMinutes - yesterdayMinutes
            alerts.add(
                NotificationEntity(
                    title = "Usage Spike vs Yesterday",
                    message = "Screen time (${formatMinutes(todayMinutes)}) is up ${formatMinutes(diffMinutes)} compared to yesterday (${formatMinutes(yesterdayMinutes)}).",
                    type = AlertTypes.USAGE_INCREASE_VS_YESTERDAY,
                    timestamp = nowMs,
                    isRead = false
                )
            )
        }

        return alerts
    }

    fun getLocalMidnightMs(nowMs: Long = System.currentTimeMillis(), timeZone: TimeZone = TimeZone.getDefault()): Long {
        return Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    fun formatMinutes(totalMinutes: Int): String {
        val h = totalMinutes / 60
        val m = totalMinutes % 60
        return if (h > 0) "${h}h ${m}m" else "${m}m"
    }
}
