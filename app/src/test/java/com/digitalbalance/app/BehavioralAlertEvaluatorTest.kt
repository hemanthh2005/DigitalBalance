package com.digitalbalance.app

import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.data.local.entity.NotificationEntity
import com.digitalbalance.app.domain.model.AlertTypes
import com.digitalbalance.app.domain.model.BehavioralAlertEvaluator
import com.digitalbalance.app.services.notifications.AlertScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class BehavioralAlertEvaluatorTest {

    private fun sampleApp(
        pkg: String,
        name: String,
        cat: String,
        minutes: Long,
        sessions: Int,
        social: Boolean
    ) = AppUsageEntity(
        date = "2026-12-09",
        packageName = pkg,
        appName = name,
        category = cat,
        foregroundTimeMs = minutes * 60_000L,
        sessionCount = sessions,
        isSocialMedia = social
    )

    @Test
    fun testAllUsageAlertConditionsTriggeredFromRealMetrics() {
        val today = listOf(
            sampleApp("com.instagram.android", "Instagram", "SOCIAL", 120, 30, true),
            sampleApp("com.google.android.youtube", "YouTube", "VIDEO", 75, 20, false)
        )
        val yesterday = listOf(
            sampleApp("com.instagram.android", "Instagram", "SOCIAL", 60, 10, true)
        )

        val alerts = BehavioralAlertEvaluator.evaluate(
            todayUsage = today,
            yesterdayUsage = yesterday,
            dailyGoalMinutes = 180,
            notificationsEnabled = true,
            existingTodayNotifications = emptyList(),
            nowMs = 1_700_000_000_000L
        )

        val types = alerts.map { it.type }.toSet()
        assertTrue(types.contains(AlertTypes.HIGH_SCREEN_TIME))
        assertTrue(types.contains(AlertTypes.EXCESSIVE_SOCIAL_MEDIA))
        assertTrue(types.contains(AlertTypes.FREQUENT_CHECKING))
        assertTrue(types.contains(AlertTypes.USAGE_INCREASE_VS_YESTERDAY))
        assertEquals(4, alerts.size)
    }

    @Test
    fun testDuplicateAlertsPreventedWithinSameLocalDay() {
        val today = listOf(
            sampleApp("com.instagram.android", "Instagram", "SOCIAL", 190, 50, true)
        )
        val existingToday = listOf(
            NotificationEntity(
                title = "High Daily Screen Time",
                message = "Existing",
                type = AlertTypes.HIGH_SCREEN_TIME,
                timestamp = 1_700_000_000_000L
            ),
            NotificationEntity(
                title = "Excessive Social Media Usage",
                message = "Existing",
                type = AlertTypes.EXCESSIVE_SOCIAL_MEDIA,
                timestamp = 1_700_000_000_000L
            )
        )

        val alerts = BehavioralAlertEvaluator.evaluate(
            todayUsage = today,
            yesterdayUsage = emptyList(),
            dailyGoalMinutes = 180,
            notificationsEnabled = true,
            existingTodayNotifications = existingToday,
            nowMs = 1_700_000_100_000L
        )

        val types = alerts.map { it.type }.toSet()
        assertEquals(setOf(AlertTypes.FREQUENT_CHECKING), types)
    }

    @Test
    fun testDisabledNotificationSettingSuppressesAlerts() {
        val today = listOf(
            sampleApp("com.instagram.android", "Instagram", "SOCIAL", 240, 80, true)
        )
        val alerts = BehavioralAlertEvaluator.evaluate(
            todayUsage = today,
            yesterdayUsage = emptyList(),
            dailyGoalMinutes = 180,
            notificationsEnabled = false,
            existingTodayNotifications = emptyList()
        )
        assertTrue(alerts.isEmpty())
    }

    @Test
    fun testSchedulerComputesAccurateDelayAcrossLocalTimezones() {
        val tz = TimeZone.getTimeZone("Asia/Kolkata")
        val cal = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 9, 8, 30, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val delayToNineAm = AlertScheduler.computeDelayToNextWindowMs(
            targetHour = 9,
            nowMs = cal.timeInMillis,
            timeZone = tz
        )
        assertEquals(30 * 60_000L, delayToNineAm)

        // When 09:00 already passed at 10:00, next 09:00 is 23 hours later
        cal.set(Calendar.HOUR_OF_DAY, 10)
        cal.set(Calendar.MINUTE, 0)
        val delayToTomorrowNineAm = AlertScheduler.computeDelayToNextWindowMs(
            targetHour = 9,
            nowMs = cal.timeInMillis,
            timeZone = tz
        )
        assertEquals(23 * 3600_000L, delayToTomorrowNineAm)
    }
}
