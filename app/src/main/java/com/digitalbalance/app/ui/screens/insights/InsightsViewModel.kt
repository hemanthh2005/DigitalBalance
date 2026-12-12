package com.digitalbalance.app.ui.screens.insights

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.data.local.entity.RecommendationEntity
import com.digitalbalance.app.domain.model.RiskAssessmentResult
import com.digitalbalance.app.domain.repository.UsageRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class InsightsUiState(
    val isLoading: Boolean = true,
    val isRefreshing: Boolean = false,
    val errorMessage: String? = null,
    val usageList: List<AppUsageEntity> = emptyList(),
    val riskResult: RiskAssessmentResult? = null,
    val recommendations: List<RecommendationEntity> = emptyList()
)

@HiltViewModel
class InsightsViewModel @Inject constructor(
    private val usageRepository: UsageRepository
) : ViewModel() {

    private val _uiState = MutableStateFlow(InsightsUiState())
    val uiState: StateFlow<InsightsUiState> = _uiState.asStateFlow()

    init {
        observeInsights()
    }

    private fun observeInsights() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true, errorMessage = null)
            usageRepository.getTodayUsage().collect { usage ->
                val risk = usageRepository.calculateTodayRisk()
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

    fun refreshInsights() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isRefreshing = true, errorMessage = null)
            try {
                usageRepository.refreshUsageForToday()
                val risk = usageRepository.calculateTodayRisk()
                _uiState.value = _uiState.value.copy(
                    isRefreshing = false,
                    riskResult = risk
                )
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isRefreshing = false,
                    errorMessage = e.localizedMessage ?: "Failed to refresh behavioral insights."
                )
            }
        }
    }
}
