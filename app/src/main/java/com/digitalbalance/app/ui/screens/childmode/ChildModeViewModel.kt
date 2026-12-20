package com.digitalbalance.app.ui.screens.childmode

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.digitalbalance.app.data.local.dao.NotificationDao
import com.digitalbalance.app.data.local.entity.ProtectedAppEntity
import com.digitalbalance.app.domain.repository.AuthRepository
import com.digitalbalance.app.domain.repository.ChildSafetyRepository
import com.digitalbalance.app.services.accessibility.AppProtectionAccessibilityService
import com.digitalbalance.app.services.analytics.AppAnalyticsTracker
import com.digitalbalance.app.services.notifications.AlertCoordinator
import com.digitalbalance.app.services.usage.AppCategoryProvider
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class InstalledAppInfo(
    val packageName: String,
    val appName: String,
    val category: String,
    val isProtected: Boolean
)

data class ChildModeUiState(
    val isChildModeEnabled: Boolean = false,
    val isAccessibilityEnabled: Boolean = false,
    val isAccessibilityServiceConnected: Boolean = false,
    val hasCameraPermission: Boolean = false,
    val protectedApps: List<ProtectedAppEntity> = emptyList(),
    val installedApps: List<InstalledAppInfo> = emptyList(),
    val isLoadingApps: Boolean = true,
    val searchQuery: String = "",
    val selectedFilter: String = "ALL", // "ALL", "PROTECTED", "UNPROTECTED"
    val guardianPinSet: Boolean = false,
    val protectedCount: Int = 0,
    val unreadNotificationsCount: Int = 0,
    val isSignedIn: Boolean = false,
    val pinFeedback: String? = null
)

@HiltViewModel
class ChildModeViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val childSafetyRepository: ChildSafetyRepository,
    private val categoryProvider: AppCategoryProvider,
    private val notificationDao: NotificationDao,
    private val alertCoordinator: AlertCoordinator,
    private val authRepository: AuthRepository,
    private val analyticsTracker: AppAnalyticsTracker
) : ViewModel() {

    private val _uiState = MutableStateFlow(ChildModeUiState())
    val uiState: StateFlow<ChildModeUiState> = _uiState.asStateFlow()

    @Volatile
    private var cachedRawApps: List<InstalledAppInfo>? = null

    @Volatile
    private var latestProtectedMap: Map<String, ProtectedAppEntity> = emptyMap()

    init {
        refreshRuntimeStatus()
        observeStreamsOnce()
        loadInstalledAppsMetadataOnce()
    }

    fun refreshRuntimeStatus() {
        _uiState.value = _uiState.value.copy(
            isAccessibilityEnabled = isAccessibilityServiceEnabled(),
            isAccessibilityServiceConnected = AppProtectionAccessibilityService.isServiceConnected,
            hasCameraPermission = hasCameraPermission()
        )
    }

    private fun observeStreamsOnce() {
        viewModelScope.launch {
            notificationDao.getUnreadCount().collect { count ->
                _uiState.value = _uiState.value.copy(unreadNotificationsCount = count)
            }
        }
        viewModelScope.launch {
            authRepository.getCurrentUser().collect { user ->
                _uiState.value = _uiState.value.copy(isSignedIn = user != null)
            }
        }
        viewModelScope.launch {
            childSafetyRepository.getSettings().collect { settings ->
                _uiState.value = _uiState.value.copy(
                    isChildModeEnabled = settings?.childModeEnabled == true,
                    guardianPinSet = !settings?.guardianPinHash.isNullOrBlank(),
                    isAccessibilityEnabled = isAccessibilityServiceEnabled(),
                    isAccessibilityServiceConnected = AppProtectionAccessibilityService.isServiceConnected,
                    hasCameraPermission = hasCameraPermission()
                )
            }
        }
        viewModelScope.launch {
            childSafetyRepository.getProtectedApps().collect { protectedList ->
                latestProtectedMap = protectedList.associateBy { it.packageName }
                val activeCount = protectedList.count { it.isProtected }
                val baseList = cachedRawApps
                if (baseList != null) {
                    val updated = baseList.map { app ->
                        app.copy(isProtected = latestProtectedMap[app.packageName]?.isProtected == true)
                    }
                    _uiState.value = _uiState.value.copy(
                        protectedApps = protectedList,
                        protectedCount = activeCount,
                        installedApps = updated,
                        isLoadingApps = false
                    )
                } else {
                    _uiState.value = _uiState.value.copy(
                        protectedApps = protectedList,
                        protectedCount = activeCount
                    )
                }
            }
        }
    }

    private fun loadInstalledAppsMetadataOnce() {
        viewModelScope.launch {
            val rawSorted = withContext(Dispatchers.IO) {
                val pm = context.packageManager
                val intent = Intent(Intent.ACTION_MAIN, null).apply {
                    addCategory(Intent.CATEGORY_LAUNCHER)
                }
                val resolveInfos = pm.queryIntentActivities(intent, 0)
                val appMap = LinkedHashMap<String, InstalledAppInfo>(resolveInfos.size)
                for (info in resolveInfos) {
                    val pkg = info.activityInfo?.packageName ?: continue
                    if (pkg == context.packageName || appMap.containsKey(pkg)) continue
                    val appName = info.loadLabel(pm).toString()
                    val cat = categoryProvider.getCategory(pkg).name
                        .lowercase()
                        .replaceFirstChar { it.uppercase() }
                    appMap[pkg] = InstalledAppInfo(
                        packageName = pkg,
                        appName = appName,
                        category = cat,
                        isProtected = false
                    )
                }
                appMap.values.sortedBy { it.appName.lowercase() }
            }
            cachedRawApps = rawSorted
            val pMap = latestProtectedMap
            _uiState.value = _uiState.value.copy(
                installedApps = rawSorted.map { it.copy(isProtected = pMap[it.packageName]?.isProtected == true) },
                isLoadingApps = false
            )
        }
    }

    fun updateSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
    }

    fun setFilter(filter: String) {
        _uiState.value = _uiState.value.copy(selectedFilter = filter)
    }

    fun toggleAppProtection(packageName: String, appName: String, protect: Boolean) {
        viewModelScope.launch {
            if (protect) {
                childSafetyRepository.addProtectedApp(packageName, appName, 60)
            } else {
                childSafetyRepository.removeProtectedApp(packageName)
            }
            val newCount = _uiState.value.protectedCount + if (protect) 1 else -1
            analyticsTracker.logProtectedAppToggled(protect, newCount.coerceAtLeast(0))
        }
    }

    fun toggleChildMode(enabled: Boolean) {
        viewModelScope.launch {
            childSafetyRepository.toggleChildMode(enabled)
            analyticsTracker.logChildModeChanged(enabled)
            alertCoordinator.recordChildSafetyEvent(
                title = if (enabled) "Child Safety Mode Enabled" else "Child Safety Mode Disabled",
                message = if (enabled) {
                    "Protected application interception and verification enforcement are now active."
                } else {
                    "Protected application restrictions are paused while Child Mode is turned off."
                },
                postSystemNotification = true
            )
        }
    }

    fun setGuardianPin(pin: String) {
        val clean = pin.trim()
        if (clean.length < 4 || !clean.all { it.isDigit() }) {
            _uiState.value = _uiState.value.copy(pinFeedback = "Enter a 4–6 digit numeric PIN.")
            return
        }
        viewModelScope.launch {
            val saved = childSafetyRepository.setGuardianPin(clean)
            _uiState.value = _uiState.value.copy(
                pinFeedback = if (saved) "Guardian PIN saved securely on this device." else "Unable to save PIN."
            )
        }
    }

    fun clearPinFeedback() {
        _uiState.value = _uiState.value.copy(pinFeedback = null)
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        return AppProtectionAccessibilityService.isAccessibilitySettingEnabled(context)
    }

    private fun hasCameraPermission(): Boolean {
        return context.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    }
}
