package com.digitalbalance.app.ui.screens.settings

import android.app.AppOpsManager
import android.content.Context
import android.os.Process
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.digitalbalance.app.data.local.dao.NotificationDao
import com.digitalbalance.app.data.local.dao.SettingsDao
import com.digitalbalance.app.data.local.entity.SettingsEntity
import com.digitalbalance.app.data.local.entity.UserEntity
import com.digitalbalance.app.data.remote.CloudSyncSummary
import com.digitalbalance.app.data.remote.SyncOperationResult
import com.digitalbalance.app.domain.model.EvaluationWindow
import com.digitalbalance.app.domain.repository.AuthRepository
import com.digitalbalance.app.domain.repository.CloudSyncRepository
import com.digitalbalance.app.services.accessibility.AppProtectionAccessibilityService
import com.digitalbalance.app.services.notifications.AlertSchedulePreferences
import com.digitalbalance.app.services.notifications.AlertScheduler
import com.digitalbalance.app.services.notifications.EvaluationScheduleConfig
import com.digitalbalance.app.services.notifications.NotificationHelper
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SettingsUiState(
    val currentUser: UserEntity? = null,
    val hasUsagePermission: Boolean = false,
    val hasAccessibilityPermission: Boolean = false,
    val hasCameraPermission: Boolean = false,
    val hasNotificationPermission: Boolean = true,
    val notificationsEnabled: Boolean = true,
    val syncEnabled: Boolean = true,
    val dailyGoalMinutes: Int = 180,
    val scheduleConfig: EvaluationScheduleConfig = EvaluationScheduleConfig(),
    val syncSummary: CloudSyncSummary = CloudSyncSummary(),
    val unreadNotificationsCount: Int = 0,
    val syncActionMessage: String? = null
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val authRepository: AuthRepository,
    private val cloudSyncRepository: CloudSyncRepository,
    private val settingsDao: SettingsDao,
    private val notificationDao: NotificationDao,
    private val schedulePreferences: AlertSchedulePreferences,
    private val notificationHelper: NotificationHelper
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    init {
        refreshPermissionsAndSchedule()
        observeSettingsStreamsOnce()
    }

    private fun observeSettingsStreamsOnce() {
        viewModelScope.launch {
            authRepository.getCurrentUser().collect { user ->
                _uiState.value = _uiState.value.copy(
                    currentUser = user,
                    hasUsagePermission = checkUsagePermission(),
                    hasAccessibilityPermission = checkAccessibilityPermission(),
                    hasCameraPermission = checkCameraPermission(),
                    hasNotificationPermission = notificationHelper.hasNotificationPermission()
                )
                cloudSyncRepository.refreshStatus()
            }
        }
        viewModelScope.launch {
            settingsDao.getSettings().collect { settings ->
                _uiState.value = _uiState.value.copy(
                    notificationsEnabled = settings?.notificationEnabled ?: true,
                    syncEnabled = settings?.syncEnabled ?: true,
                    dailyGoalMinutes = settings?.dailyGoalMinutes ?: 180
                )
            }
        }
        viewModelScope.launch {
            cloudSyncRepository.syncSummary.collect { summary ->
                _uiState.value = _uiState.value.copy(syncSummary = summary)
            }
        }
        viewModelScope.launch {
            notificationDao.getUnreadCount().collect { count ->
                _uiState.value = _uiState.value.copy(unreadNotificationsCount = count)
            }
        }
    }

    fun refreshPermissionsAndSchedule() {
        _uiState.value = _uiState.value.copy(
            hasUsagePermission = checkUsagePermission(),
            hasAccessibilityPermission = checkAccessibilityPermission(),
            hasCameraPermission = checkCameraPermission(),
            hasNotificationPermission = notificationHelper.hasNotificationPermission(),
            scheduleConfig = schedulePreferences.getConfig()
        )
        viewModelScope.launch {
            cloudSyncRepository.refreshStatus()
        }
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val current = settingsDao.getSettingsSync() ?: SettingsEntity()
            settingsDao.updateSettings(current.copy(notificationEnabled = enabled))
        }
    }

    fun setAutoSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            cloudSyncRepository.setAutoSyncEnabled(enabled)
        }
    }

    fun syncNow() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(syncActionMessage = null)
            when (val res = cloudSyncRepository.syncAllUserData(manualTrigger = true)) {
                is SyncOperationResult.Success -> {
                    _uiState.value = _uiState.value.copy(syncActionMessage = "Cloud sync complete.")
                }
                is SyncOperationResult.Failed -> {
                    _uiState.value = _uiState.value.copy(syncActionMessage = res.message)
                }
            }
        }
    }

    fun setDailyGoalMinutes(minutes: Int) {
        viewModelScope.launch(Dispatchers.IO) {
            val current = settingsDao.getSettingsSync() ?: SettingsEntity()
            settingsDao.updateSettings(current.copy(dailyGoalMinutes = minutes.coerceIn(30, 600)))
        }
    }

    fun updateWindowHour(window: EvaluationWindow, hour: Int) {
        schedulePreferences.updateWindowHour(window, hour)
        _uiState.value = _uiState.value.copy(scheduleConfig = schedulePreferences.getConfig())
        AlertScheduler.scheduleAllWindows(context)
    }

    fun logout() {
        viewModelScope.launch {
            authRepository.logout()
            cloudSyncRepository.refreshStatus()
        }
    }

    private fun checkUsagePermission(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        @Suppress("DEPRECATION")
        val mode = appOps.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            Process.myUid(),
            context.packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun checkAccessibilityPermission(): Boolean {
        return AppProtectionAccessibilityService.isAccessibilitySettingEnabled(context)
    }

    private fun checkCameraPermission(): Boolean {
        return context.checkSelfPermission(android.Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }
}
