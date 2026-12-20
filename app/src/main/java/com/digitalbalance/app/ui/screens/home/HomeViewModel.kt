package com.digitalbalance.app.ui.screens.home

import android.app.AppOpsManager
import android.content.Context
import android.os.Process
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.digitalbalance.app.data.local.dao.NotificationDao
import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.data.local.entity.RecommendationEntity
import com.digitalbalance.app.data.remote.CloudSyncSummary
import com.digitalbalance.app.domain.model.EvaluationWindow
import com.digitalbalance.app.domain.model.RiskAssessmentResult
import com.digitalbalance.app.domain.repository.AuthRepository
import com.digitalbalance.app.domain.repository.ChildSafetyRepository
import com.digitalbalance.app.domain.repository.CloudSyncRepository
import com.digitalbalance.app.domain.repository.UsageRepository
import com.digitalbalance.app.services.accessibility.AppProtectionAccessibilityService
import com.digitalbalance.app.services.notifications.AlertCoordinator
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject

data class DayUsageSummary(
    val dateStr: String,
    val dayLabel: String,
    val totalScreenTimeMs: Long,
    val isToday: Boolean = false
)

data class HomeUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val hasUsagePermission: Boolean = false,
    val selectedDateStr: String = "",
    val displayedUsage: List<AppUsageEntity> = emptyList(),
    val displayedScreenTimeMs: Long = 0L,
    val todayScreenTimeMs: Long = 0L,
    val yesterdayScreenTimeMs: Long = 0L,
    val vsYesterdayText: String = "",
    val weeklySummaries: List<DayUsageSummary> = emptyList(),
    val totalSessionsCount: Int = 0,
    val avgPickupDurationMs: Long = 0L,
    val riskResult: RiskAssessmentResult? = null,
    val recommendations: List<RecommendationEntity> = emptyList(),
    val isChildModeActive: Boolean = false,
    val isAccessibilityEnabled: Boolean = false,
    val protectedAppsCount: Int = 0,
    val protectedAppNamesSummary: String = "",
    val unreadNotificationsCount: Int = 0,
    val isSignedIn: Boolean = false,
    val syncSummary: CloudSyncSummary = CloudSyncSummary(),
    val errorMessage: String? = null
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val usageRepository: UsageRepository,
    private val childSafetyRepository: ChildSafetyRepository,
    private val notificationDao: NotificationDao,
    private val alertCoordinator: AlertCoordinator,
    private val authRepository: AuthRepository,
    private val cloudSyncRepository: CloudSyncRepository
) : ViewModel() {

    companion object {
        private const val REFRESH_CACHE_TTL_MS = 45_000L
    }

    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var past7DaysData: Map<String, List<AppUsageEntity>> = emptyMap()
    private var lastRefreshCompletedMs: Long = 0L
    private var autoSyncEnabled: Boolean = true

    init {
        observeStaticStreamsOnce()
        refreshIfNeeded(force = true)
    }

    private fun observeStaticStreamsOnce() {
        viewModelScope.launch {
            notificationDao.getUnreadCount().collect { count ->
                _uiState.value = _uiState.value.copy(unreadNotificationsCount = count)
            }
        }
        viewModelScope.launch {
            usageRepository.getRecommendations().collect { recs ->
                _uiState.value = _uiState.value.copy(recommendations = recs)
            }
        }
        viewModelScope.launch {
            childSafetyRepository.getSettings().collect { settings ->
                autoSyncEnabled = settings?.syncEnabled ?: true
                _uiState.value = _uiState.value.copy(
                    isChildModeActive = settings?.childModeEnabled == true,
                    isAccessibilityEnabled = AppProtectionAccessibilityService.isAccessibilitySettingEnabled(context)
                )
            }
        }
        viewModelScope.launch {
            childSafetyRepository.getProtectedApps().collect { apps ->
                val activeApps = apps.filter { it.isProtected }
                _uiState.value = _uiState.value.copy(
                    protectedAppsCount = activeApps.size,
                    protectedAppNamesSummary = activeApps.take(2).joinToString(", ") { it.appName }
                )
            }
        }
        viewModelScope.launch {
            authRepository.getCurrentUser().collect { user ->
                _uiState.value = _uiState.value.copy(isSignedIn = user != null)
                cloudSyncRepository.refreshStatus()
            }
        }
        viewModelScope.launch {
            cloudSyncRepository.syncSummary.collect { summary ->
                _uiState.value = _uiState.value.copy(syncSummary = summary)
            }
        }
    }

    fun onScreenResumed() {
        refreshIfNeeded(force = false)
    }

    fun manualRefresh() {
        refreshIfNeeded(force = true)
    }

    private fun refreshIfNeeded(force: Boolean) {
        val prevPerm = _uiState.value.hasUsagePermission
        val hasPermission = checkUsagePermission()
        val hasAccessibility = AppProtectionAccessibilityService.isAccessibilitySettingEnabled(context)

        _uiState.value = _uiState.value.copy(
            hasUsagePermission = hasPermission,
            isAccessibilityEnabled = hasAccessibility
        )

        if (!hasPermission) {
            _uiState.value = _uiState.value.copy(isLoading = false, isRefreshing = false)
            return
        }

        val nowMs = System.currentTimeMillis()
        val cacheFresh = past7DaysData.isNotEmpty() && (nowMs - lastRefreshCompletedMs) < REFRESH_CACHE_TTL_MS
        val permJustGranted = !prevPerm && hasPermission
        if (!force && cacheFresh && !permJustGranted) {
            return
        }
        if (_uiState.value.isRefreshing) {
            return
        }

        viewModelScope.launch {
            val showBlockingLoader = past7DaysData.isEmpty() && _uiState.value.isLoading
            _uiState.value = _uiState.value.copy(
                isLoading = showBlockingLoader,
                isRefreshing = !showBlockingLoader,
                errorMessage = null
            )

            try {
                past7DaysData = usageRepository.refreshUsageForPast7Days()

                val timeZone = TimeZone.getDefault()
                val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { this.timeZone = timeZone }
                val sdfLabel = SimpleDateFormat("EEE", Locale.US).apply { this.timeZone = timeZone }

                val todayStr = sdfDate.format(Date())
                val calYesterday = Calendar.getInstance(timeZone).apply { add(Calendar.DAY_OF_YEAR, -1) }
                val yesterdayStr = sdfDate.format(calYesterday.time)

                val summaries = mutableListOf<DayUsageSummary>()
                for (i in 6 downTo 0) {
                    val cal = Calendar.getInstance(timeZone).apply { add(Calendar.DAY_OF_YEAR, -i) }
                    val dateStr = sdfDate.format(cal.time)
                    val label = if (dateStr == todayStr) "Today" else sdfLabel.format(cal.time)
                    val dayList = past7DaysData[dateStr] ?: emptyList()
                    summaries.add(
                        DayUsageSummary(
                            dateStr = dateStr,
                            dayLabel = label,
                            totalScreenTimeMs = dayList.sumOf { it.foregroundTimeMs },
                            isToday = (dateStr == todayStr)
                        )
                    )
                }

                val todayList = past7DaysData[todayStr] ?: emptyList()
                val yesterdayList = past7DaysData[yesterdayStr] ?: emptyList()
                val todayMs = todayList.sumOf { it.foregroundTimeMs }
                val yesterdayMs = yesterdayList.sumOf { it.foregroundTimeMs }
                val risk = usageRepository.calculateTodayRisk()

                val activeSelectedDate = if (_uiState.value.selectedDateStr.isBlank()) todayStr else _uiState.value.selectedDateStr
                val selectedList = past7DaysData[activeSelectedDate] ?: todayList
                val selectedTotalMs = selectedList.sumOf { it.foregroundTimeMs }
                val selectedSessions = selectedList.sumOf { it.sessionCount }
                val selectedAvgPickupMs = if (selectedSessions > 0) selectedTotalMs / selectedSessions else 0L

                val calSelected = Calendar.getInstance(timeZone).apply {
                    time = sdfDate.parse(activeSelectedDate) ?: Date()
                    add(Calendar.DAY_OF_YEAR, -1)
                }
                val prevDateStr = sdfDate.format(calSelected.time)
                val prevMs = (past7DaysData[prevDateStr] ?: emptyList()).sumOf { it.foregroundTimeMs }

                lastRefreshCompletedMs = System.currentTimeMillis()
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    isRefreshing = false,
                    selectedDateStr = activeSelectedDate,
                    displayedUsage = selectedList,
                    displayedScreenTimeMs = selectedTotalMs,
                    todayScreenTimeMs = todayMs,
                    yesterdayScreenTimeMs = yesterdayMs,
                    vsYesterdayText = calculateVsYesterdayText(selectedTotalMs, prevMs),
                    weeklySummaries = summaries,
                    totalSessionsCount = selectedSessions,
                    avgPickupDurationMs = selectedAvgPickupMs,
                    riskResult = risk
                )

                alertCoordinator.evaluateAndNotify(
                    window = EvaluationWindow.ON_APP_REFRESH,
                    refreshUsageFirst = false
                )

                if (autoSyncEnabled && _uiState.value.isSignedIn) {
                    launch {
                        cloudSyncRepository.syncAllUserData(manualTrigger = false)
                    }
                } else {
                    cloudSyncRepository.refreshStatus()
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    isRefreshing = false,
                    errorMessage = e.localizedMessage ?: "Unable to load usage statistics."
                )
            }
        }
    }

    fun selectDate(dateStr: String) {
        val timeZone = TimeZone.getDefault()
        val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { this.timeZone = timeZone }

        val selectedList = past7DaysData[dateStr] ?: emptyList()
        val selectedTotalMs = selectedList.sumOf { it.foregroundTimeMs }
        val selectedSessions = selectedList.sumOf { it.sessionCount }
        val selectedAvgPickupMs = if (selectedSessions > 0) selectedTotalMs / selectedSessions else 0L

        val calSelected = Calendar.getInstance(timeZone).apply {
            time = sdfDate.parse(dateStr) ?: Date()
            add(Calendar.DAY_OF_YEAR, -1)
        }
        val prevDateStr = sdfDate.format(calSelected.time)
        val prevMs = (past7DaysData[prevDateStr] ?: emptyList()).sumOf { it.foregroundTimeMs }

        _uiState.value = _uiState.value.copy(
            selectedDateStr = dateStr,
            displayedUsage = selectedList,
            displayedScreenTimeMs = selectedTotalMs,
            totalSessionsCount = selectedSessions,
            avgPickupDurationMs = selectedAvgPickupMs,
            vsYesterdayText = calculateVsYesterdayText(selectedTotalMs, prevMs)
        )
    }

    private fun calculateVsYesterdayText(currentMs: Long, previousMs: Long): String {
        val diffMins = (currentMs - previousMs) / (1000 * 60)
        return when {
            diffMins < 0 -> {
                val absMins = kotlin.math.abs(diffMins)
                val h = absMins / 60
                val m = absMins % 60
                if (h > 0) "↓ ${h}h ${m}m vs prev day" else "↓ ${m}m vs prev day"
            }
            diffMins > 0 -> {
                val h = diffMins / 60
                val m = diffMins % 60
                if (h > 0) "↑ ${h}h ${m}m vs prev day" else "↑ ${m}m vs prev day"
            }
            else -> "Same as previous day"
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
}
