package com.digitalbalance.app.domain.repository

import com.digitalbalance.app.data.remote.CloudSyncSummary
import com.digitalbalance.app.data.remote.SyncOperationResult
import kotlinx.coroutines.flow.StateFlow

interface CloudSyncRepository {
    val syncSummary: StateFlow<CloudSyncSummary>
    suspend fun refreshStatus()
    suspend fun syncAllUserData(manualTrigger: Boolean = false): SyncOperationResult
    suspend fun setAutoSyncEnabled(enabled: Boolean)
    suspend fun restoreCloudSettingsIfNewer(): Boolean
}
