package com.digitalbalance.app.ui.screens.notifications

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.digitalbalance.app.data.local.dao.NotificationDao
import com.digitalbalance.app.data.local.dao.SettingsDao
import com.digitalbalance.app.data.local.entity.NotificationEntity
import com.digitalbalance.app.domain.model.EvaluationWindow
import com.digitalbalance.app.services.notifications.AlertCoordinator
import com.digitalbalance.app.services.notifications.NotificationHelper
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class NotificationsUiState(
    val isLoading: Boolean = true,
    val isEvaluating: Boolean = false,
    val notifications: List<NotificationEntity> = emptyList(),
    val notificationsEnabled: Boolean = true,
    val hasSystemPermission: Boolean = true,
    val statusMessage: String? = null
)

@HiltViewModel
class NotificationsViewModel @Inject constructor(
    private val notificationDao: NotificationDao,
    private val settingsDao: SettingsDao,
    private val alertCoordinator: AlertCoordinator,
    private val notificationHelper: NotificationHelper
) : ViewModel() {

    private val _uiState = MutableStateFlow(NotificationsUiState())
    val uiState: StateFlow<NotificationsUiState> = _uiState.asStateFlow()

    init {
        observeState()
    }

    private fun observeState() {
        refreshPermissionStatus()
        viewModelScope.launch {
            notificationDao.getAllNotifications().collect { list ->
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    notifications = list
                )
            }
        }
        viewModelScope.launch {
            settingsDao.getSettings().collect { settings ->
                _uiState.value = _uiState.value.copy(
                    notificationsEnabled = settings?.notificationEnabled ?: true
                )
            }
        }
    }

    fun refreshPermissionStatus() {
        _uiState.value = _uiState.value.copy(
            hasSystemPermission = notificationHelper.hasNotificationPermission()
        )
    }

    fun runEvaluationNow() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isEvaluating = true, statusMessage = null)
            val generated = alertCoordinator.evaluateAndNotify(
                window = EvaluationWindow.ON_APP_REFRESH,
                refreshUsageFirst = true
            )
            val msg = if (!_uiState.value.notificationsEnabled) {
                "Alerts are paused in Settings."
            } else if (generated.isEmpty()) {
                "Evaluation complete: no new alerts triggered."
            } else {
                "Evaluation complete: ${generated.size} new alert(s) recorded."
            }
            _uiState.value = _uiState.value.copy(
                isEvaluating = false,
                statusMessage = msg
            )
        }
    }

    fun markAsRead(id: Long) {
        viewModelScope.launch {
            notificationDao.markAsRead(id)
        }
    }

    fun markAllAsRead() {
        viewModelScope.launch {
            notificationDao.markAllAsRead()
        }
    }

    fun clearAll() {
        viewModelScope.launch {
            notificationDao.clearAll()
        }
    }

    fun clearStatusMessage() {
        _uiState.value = _uiState.value.copy(statusMessage = null)
    }
}
