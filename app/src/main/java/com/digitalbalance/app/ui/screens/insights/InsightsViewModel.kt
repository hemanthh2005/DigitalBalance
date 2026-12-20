package com.digitalbalance.app.ui.screens.insights

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.digitalbalance.app.data.local.dao.NotificationDao
import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.data.local.entity.RecommendationEntity
import com.digitalbalance.app.domain.model.BehavioralRiskEngine
import com.digitalbalance.app.domain.model.RiskAssessmentResult
import com.digitalbalance.app.domain.repository.AuthRepository
import com.digitalbalance.app.domain.repository.UsageRepository
import com.digitalbalance.app.services.analytics.AppAnalyticsTracker
import com.digitalbalance.app.ui.screens.home.DayUsageSummary
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.inject.Inject

data class InsightsUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
    val usageList: List<AppUsageEntity> = emptyList(),
    val riskResult: RiskAssessmentResult? = null,
    val weeklyTrend: List<DayUsageSummary> = emptyList(),
    val recommendations: List<RecommendationEntity> = emptyList(),
    val unreadNotificationsCount: Int = 0,
    val isSignedIn: Boolean = false
)

@HiltViewModel
class InsightsViewModel @Inject constructor(
    private val usageRepository: UsageRepository,
    private val notificationDao: NotificationDao,
    private val authRepository: AuthRepository,
    private val analyticsTracker: AppAnalyticsTracker
) : ViewModel() {

    private val _uiState = MutableStateFlow(InsightsUiState())
    val uiState: StateFlow<InsightsUiState> = _uiState.asStateFlow()

    init {
        observeInsights()
        loadWeeklyTrend()
    }

    private fun observeInsights() {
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
            usageRepository.getTodayUsage().collect { usage ->
                val risk = withContext(Dispatchers.Default) {
                    BehavioralRiskEngine.calculateRiskScore(usage)
                }
                _uiState.value = _uiState.value.copy(
                    isLoading = false,
                    usageList = usage,
                    riskResult = risk
                )
            }
        }
        viewModelScope.launch {
            usageRepository.getRecommendations().collect { recs ->
                _uiState.value = _uiState.value.copy(recommendations = recs)
            }
        }
    }

    private fun loadWeeklyTrend() {
        viewModelScope.launch {
            try {
                val tz = TimeZone.getDefault()
                val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }
                val sdfLabel = SimpleDateFormat("EEE", Locale.US).apply { timeZone = tz }
                val calStart = Calendar.getInstance(tz).apply { add(Calendar.DAY_OF_YEAR, -6) }
                val startStr = sdfDate.format(calStart.time)
                val endStr = sdfDate.format(Date())

                val rangeRows = usageRepository.getUsageForDateRangeSync(startStr, endStr)
                val grouped = rangeRows.groupBy { it.date }
                val summaries = (6 downTo 0).map { offset ->
                    val cal = Calendar.getInstance(tz).apply { add(Calendar.DAY_OF_YEAR, -offset) }
                    val dStr = sdfDate.format(cal.time)
                    val total = grouped[dStr]?.sumOf { it.foregroundTimeMs } ?: 0L
                    DayUsageSummary(
                        dateStr = dStr,
                        dayLabel = if (offset == 0) "Tod" else sdfLabel.format(cal.time).take(3),
                        totalScreenTimeMs = total,
                        isToday = (offset == 0)
                    )
                }
                _uiState.value = _uiState.value.copy(weeklyTrend = summaries)
            } catch (_: Exception) {
            }
        }
    }

    fun refreshInsights() {
        if (_uiState.value.isRefreshing) return
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isRefreshing = true, errorMessage = null)
            try {
                val updatedToday = usageRepository.refreshUsageForToday()
                val risk = withContext(Dispatchers.Default) {
                    BehavioralRiskEngine.calculateRiskScore(updatedToday)
                }
                loadWeeklyTrend()
                _uiState.value = _uiState.value.copy(
                    isRefreshing = false,
                    riskResult = risk
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isRefreshing = false,
                    errorMessage = e.localizedMessage ?: "Failed to refresh insights."
                )
            }
        }
    }

    fun onRecommendationExpanded(category: String) {
        analyticsTracker.logRecommendationViewed(category)
    }
}
