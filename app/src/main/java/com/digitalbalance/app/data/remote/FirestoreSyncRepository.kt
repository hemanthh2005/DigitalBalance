package com.digitalbalance.app.data.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.digitalbalance.app.data.local.dao.AppUsageDao
import com.digitalbalance.app.data.local.dao.NotificationDao
import com.digitalbalance.app.data.local.dao.RecommendationDao
import com.digitalbalance.app.data.local.dao.ReportDao
import com.digitalbalance.app.data.local.dao.SettingsDao
import com.digitalbalance.app.data.local.dao.UserDao
import com.digitalbalance.app.data.local.entity.SettingsEntity
import com.digitalbalance.app.domain.repository.CloudSyncRepository
import com.digitalbalance.app.services.analytics.AppAnalyticsTracker
import com.digitalbalance.app.services.notifications.AlertSchedulePreferences
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Firebase Cloud Firestore synchronization manager preserving Room as the offline-first
 * local source of truth. Isolates every document strictly under `users/{uid}/...`
 * and never transmits Guardian PIN secrets or on-device facial verification assets.
 */
@Singleton
class FirestoreSyncRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appUsageDao: AppUsageDao,
    private val reportDao: ReportDao,
    private val recommendationDao: RecommendationDao,
    private val notificationDao: NotificationDao,
    private val settingsDao: SettingsDao,
    private val userDao: UserDao,
    private val schedulePreferences: AlertSchedulePreferences,
    private val analyticsTracker: AppAnalyticsTracker
) : CloudSyncRepository {

    companion object {
        private const val FIRESTORE_TIMEOUT_MS = 12_000L
        private const val MAX_BATCH_OPS = 400
    }

    private val syncMutex = Mutex()
    private val _syncSummary = MutableStateFlow(CloudSyncSummary())
    override val syncSummary: StateFlow<CloudSyncSummary> = _syncSummary.asStateFlow()

    override suspend fun refreshStatus(): Unit = withContext(Dispatchers.IO) {
        val pendingCount = safePendingUsageCount()
        val settings = settingsDao.getSettingsSync()
        val lastSyncMs = settings?.lastSyncTimestamp ?: 0L
        val isDemo = isDemoFirebaseConfig()
        val currentFirebaseUser = safeFirebaseUid()

        val status = when {
            currentFirebaseUser == null -> CloudSyncStatus.SIGNED_OUT_LOCAL
            isDemo -> CloudSyncStatus.CONFIG_REQUIRED
            !isNetworkAvailable() -> if (pendingCount > 0 || lastSyncMs == 0L) CloudSyncStatus.OFFLINE_QUEUED else CloudSyncStatus.SYNCED
            lastSyncMs > 0L -> CloudSyncStatus.SYNCED
            else -> CloudSyncStatus.IDLE
        }

        _syncSummary.value = _syncSummary.value.copy(
            status = status,
            lastSyncTimestampMs = lastSyncMs,
            pendingCount = pendingCount,
            isDemoFirebaseConfig = isDemo,
            errorMessage = if (isDemo && currentFirebaseUser != null) {
                "Replace placeholder google-services.json with your Firebase project config."
            } else null
        )
    }

    override suspend fun setAutoSyncEnabled(enabled: Boolean) {
        withContext(Dispatchers.IO) {
            val current = settingsDao.getSettingsSync() ?: SettingsEntity()
            settingsDao.updateSettings(current.copy(syncEnabled = enabled))
            refreshStatus()
        }
    }

    override suspend fun syncAllUserData(manualTrigger: Boolean): SyncOperationResult = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val uid = safeFirebaseUid()
            val pendingCount = safePendingUsageCount()
            val existingLastSync = settingsDao.getSettingsSync()?.lastSyncTimestamp ?: 0L

            if (uid == null) {
                _syncSummary.value = CloudSyncSummary(
                    status = CloudSyncStatus.SIGNED_OUT_LOCAL,
                    lastSyncTimestampMs = existingLastSync,
                    pendingCount = pendingCount,
                    isDemoFirebaseConfig = isDemoFirebaseConfig(),
                    errorMessage = null
                )
                return@withLock SyncOperationResult.Failed("Local profile — Sign in to enable cloud synchronization.")
            }

            if (isDemoFirebaseConfig()) {
                val msg = "Firebase demo configuration active. Download your project's google-services.json to enable live cloud sync."
                _syncSummary.value = CloudSyncSummary(
                    status = CloudSyncStatus.CONFIG_REQUIRED,
                    lastSyncTimestampMs = existingLastSync,
                    pendingCount = pendingCount,
                    isDemoFirebaseConfig = true,
                    errorMessage = msg
                )
                return@withLock SyncOperationResult.Failed(msg)
            }

            if (!isNetworkAvailable()) {
                val msg = "Offline — $pendingCount item(s) saved locally and queued for sync."
                _syncSummary.value = CloudSyncSummary(
                    status = CloudSyncStatus.OFFLINE_QUEUED,
                    lastSyncTimestampMs = existingLastSync,
                    pendingCount = pendingCount,
                    isDemoFirebaseConfig = false,
                    errorMessage = if (manualTrigger) msg else null
                )
                return@withLock SyncOperationResult.Failed(msg, isOffline = true)
            }

            _syncSummary.value = _syncSummary.value.copy(
                status = CloudSyncStatus.SYNCING,
                errorMessage = null
            )

            return@withLock try {
                val db = FirebaseFirestore.getInstance()
                val userRef = db.collection("users").document(uid)
                val nowMs = System.currentTimeMillis()

                val pendingUsage = appUsageDao.getPendingSyncUsage()
                val reports = reportDao.getRecentReportsSync()
                val weekAgoMs = nowMs - (7L * 24L * 60L * 60L * 1000L)
                val recommendations = recommendationDao.getRecommendationsSinceSync(weekAgoMs)
                val notifications = notificationDao.getNotificationsSinceSync(weekAgoMs).take(50)
                val settings = settingsDao.getSettingsSync() ?: SettingsEntity()
                val schedule = schedulePreferences.getConfig()
                val user = userDao.getCurrentUserSync()

                val ops = mutableListOf<Pair<com.google.firebase.firestore.DocumentReference, Map<String, Any>>>()

                pendingUsage.forEach { usage ->
                    val docId = FirestoreSyncPayloadMapper.usageDocId(usage.date, usage.packageName)
                    ops.add(
                        userRef.collection("usage").document(docId) to
                            FirestoreSyncPayloadMapper.toUsageMap(usage, nowMs)
                    )
                }

                reports.forEach { report ->
                    val docId = FirestoreSyncPayloadMapper.reportDocId(report.reportDate)
                    ops.add(
                        userRef.collection("reports").document(docId) to
                            FirestoreSyncPayloadMapper.toReportMap(report, nowMs)
                    )
                }

                recommendations.forEach { rec ->
                    val docId = FirestoreSyncPayloadMapper.recommendationDocId(rec)
                    ops.add(
                        userRef.collection("recommendations").document(docId) to
                            FirestoreSyncPayloadMapper.toRecommendationMap(rec, nowMs)
                    )
                }

                notifications.forEach { notif ->
                    val docId = FirestoreSyncPayloadMapper.notificationDocId(notif)
                    ops.add(
                        userRef.collection("notifications").document(docId) to
                            FirestoreSyncPayloadMapper.toNotificationMap(notif, nowMs)
                    )
                }

                ops.add(
                    userRef.collection("meta").document("settings") to
                        FirestoreSyncPayloadMapper.toSettingsMap(settings, schedule, user, nowMs)
                )

                withTimeout(FIRESTORE_TIMEOUT_MS) {
                    for (chunk in ops.chunked(MAX_BATCH_OPS)) {
                        val batch = db.batch()
                        chunk.forEach { (ref, data) ->
                            batch.set(ref, data, SetOptions.merge())
                        }
                        batch.commit().await()
                    }
                }

                if (pendingUsage.isNotEmpty()) {
                    appUsageDao.markSynced(pendingUsage.map { it.id })
                }
                settingsDao.updateSettings(settings.copy(lastSyncTimestamp = nowMs))

                _syncSummary.value = CloudSyncSummary(
                    status = CloudSyncStatus.SYNCED,
                    lastSyncTimestampMs = nowMs,
                    pendingCount = 0,
                    lastSyncedItemsCount = ops.size,
                    isDemoFirebaseConfig = false,
                    errorMessage = null
                )
                analyticsTracker.logCloudSync(success = true, itemCount = ops.size)
                SyncOperationResult.Success(syncedItems = ops.size, syncedAtMs = nowMs)
            } catch (e: Exception) {
                val friendly = mapFirestoreError(e)
                _syncSummary.value = CloudSyncSummary(
                    status = CloudSyncStatus.ERROR,
                    lastSyncTimestampMs = existingLastSync,
                    pendingCount = safePendingUsageCount(),
                    isDemoFirebaseConfig = isDemoFirebaseConfig(),
                    errorMessage = friendly
                )
                analyticsTracker.logCloudSync(success = false, itemCount = 0)
                SyncOperationResult.Failed(friendly)
            }
        }
    }

    override suspend fun restoreCloudSettingsIfNewer(): Boolean = withContext(Dispatchers.IO) {
        val uid = safeFirebaseUid() ?: return@withContext false
        if (isDemoFirebaseConfig() || !isNetworkAvailable()) return@withContext false

        return@withContext try {
            val snapshot = withTimeout(FIRESTORE_TIMEOUT_MS) {
                FirebaseFirestore.getInstance()
                    .collection("users")
                    .document(uid)
                    .collection("meta")
                    .document("settings")
                    .get()
                    .await()
            }
            if (!snapshot.exists()) return@withContext false

            val remoteGoal = (snapshot.getLong("dailyGoalMinutes") ?: 180L).toInt().coerceIn(30, 600)
            val remoteNotif = snapshot.getBoolean("notificationEnabled") ?: true
            val remoteSync = snapshot.getBoolean("syncEnabled") ?: true
            val remoteChildMode = snapshot.getBoolean("childModeEnabled") ?: false
            val remoteUpdatedAt = snapshot.getLong("updatedAt") ?: 0L

            val current = settingsDao.getSettingsSync() ?: SettingsEntity()
            if (remoteUpdatedAt > current.lastSyncTimestamp) {
                settingsDao.updateSettings(
                    current.copy(
                        childModeEnabled = remoteChildMode,
                        notificationEnabled = remoteNotif,
                        syncEnabled = remoteSync,
                        dailyGoalMinutes = remoteGoal,
                        lastSyncTimestamp = remoteUpdatedAt
                    )
                )
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun safePendingUsageCount(): Int {
        return try {
            appUsageDao.getPendingSyncUsage().size
        } catch (_: Exception) {
            0
        }
    }

    private fun safeFirebaseUid(): String? {
        return try {
            val uid = FirebaseAuth.getInstance().currentUser?.uid
            if (uid.isNullOrBlank() || uid.startsWith("local_")) null else uid
        } catch (_: Exception) {
            null
        }
    }

    private fun isDemoFirebaseConfig(): Boolean {
        return try {
            val opts = FirebaseApp.getInstance().options
            opts.projectId == "digitalbalance-demo" || opts.apiKey.startsWith("AIzaSyDemo")
        } catch (_: Exception) {
            false
        }
    }

    private fun isNetworkAvailable(): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } catch (_: Exception) {
            false
        }
    }

    private fun mapFirestoreError(error: Exception): String {
        val raw = error.localizedMessage.orEmpty()
        return when {
            raw.contains("PERMISSION_DENIED", ignoreCase = true) ->
                "Cloud database permission denied. Enable Firestore and deploy user-scoped security rules."
            raw.contains("NOT_FOUND", ignoreCase = true) || raw.contains("does not exist", ignoreCase = true) ->
                "Cloud Firestore database is not provisioned yet in your Firebase Console."
            raw.contains("UNAVAILABLE", ignoreCase = true) || raw.contains("Timed out", ignoreCase = true) ->
                "Cloud sync timed out or network unavailable. Local data remains safe."
            else -> raw.ifBlank { "Cloud synchronization failed. Check Firebase setup and retry." }
        }
    }
}
