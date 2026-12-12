package com.digitalbalance.app.services.notifications

import com.digitalbalance.app.data.local.dao.AppUsageDao
import com.digitalbalance.app.data.local.dao.NotificationDao
import com.digitalbalance.app.data.local.dao.SettingsDao
import com.digitalbalance.app.data.local.entity.NotificationEntity
import com.digitalbalance.app.domain.model.AlertTypes
import com.digitalbalance.app.domain.model.BehavioralAlertEvaluator
import com.digitalbalance.app.domain.model.EvaluationWindow
import com.digitalbalance.app.domain.repository.UsageRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AlertCoordinator @Inject constructor(
    private val usageRepository: UsageRepository,
    private val appUsageDao: AppUsageDao,
    private val notificationDao: NotificationDao,
    private val settingsDao: SettingsDao,
    private val notificationHelper: NotificationHelper
) {
    private val evaluationMutex = Mutex()

    companion object {
        private const val CHILD_EVENT_COOLDOWN_MS = 15 * 60_000L
    }

    /**
     * Runs the complete behavioral alert workflow:
     * Usage Data -> Behavioral Evaluation -> Alert Decision -> Notification Generation -> Room History -> Android Notification.
     */
    suspend fun evaluateAndNotify(
        window: EvaluationWindow = EvaluationWindow.ON_APP_REFRESH,
        refreshUsageFirst: Boolean = false
    ): List<NotificationEntity> = withContext(Dispatchers.IO) {
        evaluationMutex.withLock {
            val settings = settingsDao.getSettingsSync()
            val notificationsEnabled = settings?.notificationEnabled ?: true
            if (!notificationsEnabled) {
                return@withLock emptyList()
            }

            if (refreshUsageFirst) {
                try {
                    usageRepository.refreshUsageForPast7Days()
                } catch (_: Exception) {
                    // Continue with latest persisted usage if system query fails
                }
            }

            val tz = TimeZone.getDefault()
            val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }
            val nowMs = System.currentTimeMillis()
            val todayStr = sdfDate.format(Date(nowMs))
            val yesterdayCal = Calendar.getInstance(tz).apply {
                timeInMillis = nowMs
                add(Calendar.DAY_OF_YEAR, -1)
            }
            val yesterdayStr = sdfDate.format(yesterdayCal.time)

            val todayUsage = appUsageDao.getUsageForDateSync(todayStr)
            val yesterdayUsage = appUsageDao.getUsageForDateSync(yesterdayStr)

            val todayMidnightMs = BehavioralAlertEvaluator.getLocalMidnightMs(nowMs, tz)
            val existingToday = notificationDao.getNotificationsSinceSync(todayMidnightMs)

            val dailyGoalMinutes = settings?.dailyGoalMinutes ?: 180
            val newAlerts = BehavioralAlertEvaluator.evaluate(
                todayUsage = todayUsage,
                yesterdayUsage = yesterdayUsage,
                dailyGoalMinutes = dailyGoalMinutes,
                notificationsEnabled = notificationsEnabled,
                existingTodayNotifications = existingToday,
                nowMs = nowMs
            )

            val persisted = mutableListOf<NotificationEntity>()
            for (alert in newAlerts) {
                val insertedId = notificationDao.insertNotification(alert)
                val saved = alert.copy(id = insertedId)
                persisted.add(saved)
                notificationHelper.postSystemNotification(
                    notificationId = insertedId.toInt(),
                    title = saved.title,
                    message = saved.message,
                    type = saved.type
                )
            }

            android.util.Log.d(
                "ALERT_WORKFLOW",
                "Evaluated window=${window.displayName}: generated=${persisted.size} new alert(s)"
            )
            return@withLock persisted
        }
    }

    /**
     * Records a Child Safety status or protection event with cooldown-based deduplication.
     */
    suspend fun recordChildSafetyEvent(
        title: String,
        message: String,
        postSystemNotification: Boolean = true
    ): NotificationEntity? = withContext(Dispatchers.IO) {
        evaluationMutex.withLock {
            val settings = settingsDao.getSettingsSync()
            if (settings?.notificationEnabled == false) {
                return@withLock null
            }

            val nowMs = System.currentTimeMillis()
            val recent = notificationDao.getNotificationsSinceSync(nowMs - CHILD_EVENT_COOLDOWN_MS)
            val isDuplicate = recent.any {
                it.type == AlertTypes.CHILD_MODE_EVENT &&
                    it.title == title &&
                    it.message == message
            }
            if (isDuplicate) {
                return@withLock null
            }

            val entity = NotificationEntity(
                title = title,
                message = message,
                type = AlertTypes.CHILD_MODE_EVENT,
                timestamp = nowMs,
                isRead = false
            )
            val insertedId = notificationDao.insertNotification(entity)
            val saved = entity.copy(id = insertedId)

            if (postSystemNotification) {
                notificationHelper.postSystemNotification(
                    notificationId = insertedId.toInt(),
                    title = saved.title,
                    message = saved.message,
                    type = saved.type
                )
            }
            return@withLock saved
        }
    }
}
