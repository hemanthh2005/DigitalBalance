package com.digitalbalance.app.ui.screens.reports

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.digitalbalance.app.data.local.dao.NotificationDao
import com.digitalbalance.app.data.local.dao.ReportDao
import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.data.local.entity.ProtectedAppEntity
import com.digitalbalance.app.data.local.entity.ReportEntity
import com.digitalbalance.app.domain.model.BehavioralRiskEngine
import com.digitalbalance.app.domain.repository.AuthRepository
import com.digitalbalance.app.domain.repository.ChildSafetyRepository
import com.digitalbalance.app.domain.repository.UsageRepository
import com.digitalbalance.app.services.analytics.AppAnalyticsTracker
import com.digitalbalance.app.ui.screens.home.DayUsageSummary
import com.digitalbalance.app.utils.PdfReportGenerator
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

enum class ReportPeriodMode {
    DAILY,
    WEEKLY
}

data class ReportDateOption(
    val dateStr: String,
    val label: String
)

data class ReportsUiState(
    val isLoading: Boolean = true,
    val isExportingPdf: Boolean = false,
    val periodMode: ReportPeriodMode = ReportPeriodMode.DAILY,
    val availableDates: List<ReportDateOption> = emptyList(),
    val selectedDateStr: String = "",
    val activeReport: ReportEntity? = null,
    val activeUsageList: List<AppUsageEntity> = emptyList(),
    val weeklyTrend: List<DayUsageSummary> = emptyList(),
    val weeklyReport: ReportEntity? = null,
    val weeklyAggregatedUsage: List<AppUsageEntity> = emptyList(),
    val trendComparisonText: String = "",
    val protectedApps: List<ProtectedAppEntity> = emptyList(),
    val unreadNotificationsCount: Int = 0,
    val isSignedIn: Boolean = false,
    val statusMessage: String? = null
)

@HiltViewModel
class ReportsViewModel @Inject constructor(
    private val reportDao: ReportDao,
    private val usageRepository: UsageRepository,
    private val childSafetyRepository: ChildSafetyRepository,
    private val notificationDao: NotificationDao,
    private val authRepository: AuthRepository,
    private val analyticsTracker: AppAnalyticsTracker
) : ViewModel() {

    private val _uiState = MutableStateFlow(ReportsUiState())
    val uiState: StateFlow<ReportsUiState> = _uiState.asStateFlow()

    private var cachedWeeklyRows: Map<String, List<AppUsageEntity>> = emptyMap()
    private var cachedReportsByDate: Map<String, ReportEntity> = emptyMap()

    init {
        observeStaticStreamsOnce()
        loadInitialData()
    }

    private fun observeStaticStreamsOnce() {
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
            childSafetyRepository.getProtectedApps().collect { apps ->
                _uiState.value = _uiState.value.copy(protectedApps = apps.filter { it.isProtected })
            }
        }
    }

    private fun loadInitialData() {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isLoading = true)
            val tz = TimeZone.getDefault()
            val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }
            val sdfChip = SimpleDateFormat("EEE d", Locale.US).apply { timeZone = tz }
            val todayStr = sdfDate.format(Date())

            val dates = (0..6).map { daysAgo ->
                val cal = Calendar.getInstance(tz).apply { add(Calendar.DAY_OF_YEAR, -daysAgo) }
                val dateStr = sdfDate.format(cal.time)
                val label = when (daysAgo) {
                    0 -> "Today"
                    1 -> "Yesterday"
                    else -> sdfChip.format(cal.time)
                }
                ReportDateOption(dateStr, label)
            }

            withContext(Dispatchers.IO) {
                val startStr = dates.last().dateStr
                var allRange = usageRepository.getUsageForDateRangeSync(startStr, todayStr)
                if (allRange.isEmpty()) {
                    try {
                        usageRepository.refreshUsageForPast7Days()
                        allRange = usageRepository.getUsageForDateRangeSync(startStr, todayStr)
                    } catch (_: Exception) {
                    }
                }
                if (reportDao.getReportForDateSync(todayStr) == null) {
                    usageRepository.generateDailyReport(todayStr)
                }

                cachedWeeklyRows = allRange.groupBy { it.date }
                val recentReports = reportDao.getRecentReportsSync().associateBy { it.reportDate }.toMutableMap()
                for (opt in dates) {
                    if (!recentReports.containsKey(opt.dateStr)) {
                        recentReports[opt.dateStr] = usageRepository.generateDailyReport(opt.dateStr)
                    }
                }
                cachedReportsByDate = recentReports
            }

            val weeklyTrend = dates.reversed().map { opt ->
                val dayUsage = cachedWeeklyRows[opt.dateStr].orEmpty()
                DayUsageSummary(
                    dateStr = opt.dateStr,
                    dayLabel = when (opt.label) {
                        "Today" -> "Tod"
                        "Yesterday" -> "Yes"
                        else -> opt.label.take(3)
                    },
                    totalScreenTimeMs = dayUsage.sumOf { it.foregroundTimeMs },
                    isToday = opt.dateStr == todayStr
                )
            }

            val (weeklyReport, weeklyUsage) = buildWeeklySummary(dates.last().dateStr, todayStr)

            _uiState.value = _uiState.value.copy(
                isLoading = false,
                availableDates = dates,
                weeklyTrend = weeklyTrend,
                weeklyReport = weeklyReport,
                weeklyAggregatedUsage = weeklyUsage
            )
            selectDate(todayStr)
        }
    }

    fun selectPeriodMode(mode: ReportPeriodMode) {
        _uiState.value = _uiState.value.copy(periodMode = mode)
    }

    fun selectDate(dateStr: String) {
        val report = cachedReportsByDate[dateStr]
        val usageList = cachedWeeklyRows[dateStr].orEmpty().sortedByDescending { it.foregroundTimeMs }

        val tz = TimeZone.getDefault()
        val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = tz }
        val calPrev = Calendar.getInstance(tz).apply {
            time = sdfDate.parse(dateStr) ?: Date()
            add(Calendar.DAY_OF_YEAR, -1)
        }
        val prevDateStr = sdfDate.format(calPrev.time)
        val prevMs = cachedWeeklyRows[prevDateStr]?.sumOf { it.foregroundTimeMs } ?: 0L
        val currMs = usageList.sumOf { it.foregroundTimeMs }
        val trendText = computeDiffText(currMs, prevMs)

        _uiState.value = _uiState.value.copy(
            selectedDateStr = dateStr,
            activeReport = report,
            activeUsageList = usageList,
            trendComparisonText = trendText
        )
    }

    private fun buildWeeklySummary(startDateStr: String, endDateStr: String): Pair<ReportEntity, List<AppUsageEntity>> {
        val allRows = cachedWeeklyRows.values.flatten()
        val mergedApps = allRows
            .groupBy { it.packageName }
            .map { (pkg, entries) ->
                val sample = entries.first()
                AppUsageEntity(
                    date = "$startDateStr to $endDateStr",
                    packageName = pkg,
                    appName = sample.appName,
                    category = sample.category,
                    foregroundTimeMs = entries.sumOf { it.foregroundTimeMs },
                    sessionCount = entries.sumOf { it.sessionCount },
                    isSocialMedia = sample.isSocialMedia
                )
            }
            .sortedByDescending { it.foregroundTimeMs }

        val activeDayReports = cachedReportsByDate.values.filter { it.reportDate >= startDateStr }
        val totalMs = mergedApps.sumOf { it.foregroundTimeMs }
        val socialMs = mergedApps.filter {
            it.category == "SOCIAL" || it.category == "VIDEO" || it.category == "GAMING"
        }.sumOf { it.foregroundTimeMs }
        val totalSessions = mergedApps.sumOf { it.sessionCount }
        val avgScore = if (activeDayReports.isNotEmpty()) {
            activeDayReports.map { it.riskScore }.average().toInt()
        } else {
            BehavioralRiskEngine.calculateRiskScore(mergedApps).score
        }
        val level = when {
            avgScore >= 70 -> "LOW"
            avgScore >= 40 -> "MODERATE"
            else -> "HIGH"
        }
        val topSummary = mergedApps.take(5).joinToString(", ") { "${it.appName} (${it.foregroundTimeMs / 60000}m)" }
        val dailyAvgMins = (totalMs / 7L) / 60000L
        val socialPct = if (totalMs > 0L) ((socialMs.toFloat() / totalMs.toFloat()) * 100f).toInt() else 0
        val reasons = listOf(
            "7-day total screen time: ${totalMs / 3600000}h ${(totalMs / 60000) % 60}m (avg ${dailyAvgMins / 60}h ${dailyAvgMins % 60}m/day)",
            "Social & video apps accounted for $socialPct% of weekly usage",
            "Recorded $totalSessions total app launches across the past 7 days"
        ).joinToString("\n• ", prefix = "• ")

        return ReportEntity(
            reportDate = "$startDateStr..$endDateStr",
            totalScreenTimeMs = totalMs,
            socialMediaTimeMs = socialMs,
            totalSessions = totalSessions,
            riskScore = avgScore,
            riskLevel = level,
            topAppsSummary = if (topSummary.isBlank()) "No weekly usage recorded" else topSummary,
            riskReasons = reasons,
            generatedAt = System.currentTimeMillis()
        ) to mergedApps
    }

    fun downloadAndOpenPdfReport(context: Context) {
        if (_uiState.value.isExportingPdf) return
        val isWeekly = _uiState.value.periodMode == ReportPeriodMode.WEEKLY
        val report = if (isWeekly) _uiState.value.weeklyReport else _uiState.value.activeReport
        val usage = if (isWeekly) _uiState.value.weeklyAggregatedUsage else _uiState.value.activeUsageList
        if (report == null) return

        val protectedList = _uiState.value.protectedApps

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(isExportingPdf = true, statusMessage = null)
            val file = withContext(Dispatchers.IO) {
                PdfReportGenerator.generateAndSavePdfReport(
                    context = context,
                    report = report,
                    usageList = usage,
                    protectedApps = protectedList
                )
            }

            if (file != null && file.exists()) {
                analyticsTracker.logReportExport(if (isWeekly) "weekly" else "daily")
                _uiState.value = _uiState.value.copy(
                    isExportingPdf = false,
                    statusMessage = "Report PDF saved to Downloads."
                )
                PdfReportGenerator.openOrSharePdf(context, file)
            } else {
                _uiState.value = _uiState.value.copy(
                    isExportingPdf = false,
                    statusMessage = "Unable to generate PDF report."
                )
            }
        }
    }

    fun clearStatusMessage() {
        _uiState.value = _uiState.value.copy(statusMessage = null)
    }

    private fun computeDiffText(currMs: Long, prevMs: Long): String {
        val diffMins = (currMs - prevMs) / 60_000L
        return when {
            diffMins < 0 -> {
                val absM = kotlin.math.abs(diffMins)
                if (absM >= 60) "${absM / 60}h ${absM % 60}m less than previous day" else "${absM}m less than previous day"
            }
            diffMins > 0 -> {
                if (diffMins >= 60) "${diffMins / 60}h ${diffMins % 60}m more than previous day" else "${diffMins}m more than previous day"
            }
            else -> "Same as previous day"
        }
    }
}
