package com.digitalbalance.app.data.remote

import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.data.local.entity.NotificationEntity
import com.digitalbalance.app.data.local.entity.RecommendationEntity
import com.digitalbalance.app.data.local.entity.ReportEntity
import com.digitalbalance.app.data.local.entity.SettingsEntity
import com.digitalbalance.app.data.local.entity.UserEntity
import com.digitalbalance.app.services.notifications.EvaluationScheduleConfig
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class CloudSyncStatus {
    SIGNED_OUT_LOCAL,
    CONFIG_REQUIRED,
    IDLE,
    SYNCING,
    SYNCED,
    OFFLINE_QUEUED,
    ERROR
}

data class CloudSyncSummary(
    val status: CloudSyncStatus = CloudSyncStatus.SIGNED_OUT_LOCAL,
    val lastSyncTimestampMs: Long = 0L,
    val pendingCount: Int = 0,
    val lastSyncedItemsCount: Int = 0,
    val isDemoFirebaseConfig: Boolean = false,
    val errorMessage: String? = null
)

sealed class SyncOperationResult {
    data class Success(val syncedItems: Int, val syncedAtMs: Long) : SyncOperationResult()
    data class Failed(val message: String, val isOffline: Boolean = false) : SyncOperationResult()
}

/**
 * Pure Kotlin Firestore schema mapper ensuring deterministic document IDs,
 * user-scoped isolation (`users/{uid}/...`), and strict omission of Guardian PIN secrets.
 */
object FirestoreSyncPayloadMapper {

    fun usageDocId(date: String, packageName: String): String {
        val safeDate = date.replace("/", "_")
        val safePkg = packageName.replace('.', '_').replace('/', '_')
        return "${safeDate}_${safePkg}"
    }

    fun reportDocId(reportDate: String): String {
        return reportDate.replace("/", "_")
    }

    fun recommendationDocId(entity: RecommendationEntity): String {
        val dateStr = formatDate(entity.timestamp)
        val slug = entity.category.lowercase().replace(Regex("[^a-z0-9_]+"), "_")
        val titleHash = entity.title.lowercase().hashCode().toUInt().toString(16)
        return "${dateStr}_${slug}_${titleHash}"
    }

    fun notificationDocId(entity: NotificationEntity): String {
        val safeType = entity.type.lowercase().replace(Regex("[^a-z0-9_]+"), "_")
        return "${safeType}_${entity.timestamp}"
    }

    fun toUsageMap(entity: AppUsageEntity, syncedAtMs: Long): Map<String, Any> {
        return mapOf(
            "date" to entity.date,
            "packageName" to entity.packageName,
            "appName" to entity.appName,
            "category" to entity.category,
            "foregroundTimeMs" to entity.foregroundTimeMs,
            "sessionCount" to entity.sessionCount,
            "isSocialMedia" to entity.isSocialMedia,
            "updatedAt" to entity.updatedAt,
            "syncedAt" to syncedAtMs
        )
    }

    fun toReportMap(entity: ReportEntity, syncedAtMs: Long): Map<String, Any> {
        return mapOf(
            "reportDate" to entity.reportDate,
            "totalScreenTimeMs" to entity.totalScreenTimeMs,
            "socialMediaTimeMs" to entity.socialMediaTimeMs,
            "totalSessions" to entity.totalSessions,
            "riskScore" to entity.riskScore,
            "riskLevel" to entity.riskLevel,
            "topAppsSummary" to entity.topAppsSummary,
            "riskReasons" to entity.riskReasons,
            "generatedAt" to entity.generatedAt,
            "syncedAt" to syncedAtMs
        )
    }

    fun toRecommendationMap(entity: RecommendationEntity, syncedAtMs: Long): Map<String, Any> {
        return mapOf(
            "title" to entity.title,
            "explanation" to entity.explanation,
            "reason" to entity.reason,
            "suggestedAction" to entity.suggestedAction,
            "priority" to entity.priority,
            "category" to entity.category,
            "timestamp" to entity.timestamp,
            "syncedAt" to syncedAtMs
        )
    }

    fun toNotificationMap(entity: NotificationEntity, syncedAtMs: Long): Map<String, Any> {
        return mapOf(
            "title" to entity.title,
            "message" to entity.message,
            "type" to entity.type,
            "timestamp" to entity.timestamp,
            "isRead" to entity.isRead,
            "syncedAt" to syncedAtMs
        )
    }

    /**
     * Never exports `guardianPinHash`, plaintext PIN, or local database primary keys.
     */
    fun toSettingsMap(
        settings: SettingsEntity,
        schedule: EvaluationScheduleConfig,
        user: UserEntity?,
        syncedAtMs: Long
    ): Map<String, Any> {
        val map = LinkedHashMap<String, Any>()
        map["childModeEnabled"] = settings.childModeEnabled
        map["syncEnabled"] = settings.syncEnabled
        map["notificationEnabled"] = settings.notificationEnabled
        map["dailyGoalMinutes"] = settings.dailyGoalMinutes
        map["morningHour"] = schedule.morningHour
        map["afternoonHour"] = schedule.afternoonHour
        map["eveningHour"] = schedule.eveningHour
        map["displayName"] = user?.displayName ?: ""
        map["email"] = user?.email ?: ""
        map["updatedAt"] = syncedAtMs
        return map
    }

    private fun formatDate(tsMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return sdf.format(Date(tsMs))
    }
}
