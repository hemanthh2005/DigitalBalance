package com.digitalbalance.app.data.repository

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import com.digitalbalance.app.data.local.dao.AppUsageDao
import com.digitalbalance.app.data.local.dao.RecommendationDao
import com.digitalbalance.app.data.local.dao.ReportDao
import com.digitalbalance.app.data.local.dao.SessionDao
import com.digitalbalance.app.data.local.dao.SettingsDao
import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.data.local.entity.RecommendationEntity
import com.digitalbalance.app.data.local.entity.ReportEntity
import com.digitalbalance.app.domain.model.BehavioralAlertEvaluator
import com.digitalbalance.app.domain.model.BehavioralRiskEngine
import com.digitalbalance.app.domain.model.RecommendationEngine
import com.digitalbalance.app.domain.model.RiskAssessmentResult
import com.digitalbalance.app.domain.repository.CloudSyncRepository
import com.digitalbalance.app.domain.repository.UsageRepository
import com.digitalbalance.app.services.usage.AppCategoryProvider
import com.digitalbalance.app.services.usage.DailyUsageAggregator
import com.digitalbalance.app.services.usage.RawUsageEvent
import com.digitalbalance.app.services.usage.SessionReconstructor
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class UsageRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val appUsageDao: AppUsageDao,
    private val sessionDao: SessionDao,
    private val recommendationDao: RecommendationDao,
    private val reportDao: ReportDao,
    private val settingsDao: SettingsDao,
    private val aggregator: DailyUsageAggregator,
    private val categoryProvider: AppCategoryProvider,
    private val cloudSyncRepository: CloudSyncRepository
) : UsageRepository {

    private val usageStatsManager =
        context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager

    private val selfPackageName: String = context.packageName
    private val refreshMutex = Mutex()
    private val userFacingCache = HashMap<String, Boolean>(128)
    @Volatile
    private var cachedDynamicLaunchers: Set<String>? = null

    private val systemLaunchers = setOf(
        "com.google.android.apps.nexuslauncher",
        "com.sec.android.app.launcher",
        "com.miui.home",
        "com.oppo.launcher",
        "com.vivo.launcher",
        "com.oneplus.launcher",
        "com.android.launcher3",
        "com.android.systemui"
    )

    override fun getTodayUsage(): Flow<List<AppUsageEntity>> {
        val todayStr = getTodayDateString()
        return appUsageDao.getUsageForDate(todayStr)
    }

    override fun getUsageForDate(date: String): Flow<List<AppUsageEntity>> {
        return appUsageDao.getUsageForDate(date)
    }

    override suspend fun refreshUsageForToday(): List<AppUsageEntity> = withContext(Dispatchers.IO) {
        val allMap = refreshUsageForPast7Days()
        val todayStr = getTodayDateString()
        return@withContext allMap[todayStr] ?: appUsageDao.getUsageForDateSync(todayStr)
    }

    override suspend fun refreshUsageForPast7Days(): Map<String, List<AppUsageEntity>> = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
        val timeZone = java.util.TimeZone.getDefault()
        val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { this.timeZone = timeZone }
        val sdfHuman = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { this.timeZone = timeZone }

        val endNowMs = System.currentTimeMillis()

        // Today midnight for forensic logging
        val calTodayMidnight = Calendar.getInstance(timeZone).apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayMidnightMs = calTodayMidnight.timeInMillis

        android.util.Log.d("USAGE_FORENSIC", "[USAGE_FORENSIC] START: ${sdfHuman.format(Date(todayMidnightMs))} ($todayMidnightMs) TimeZone: ${timeZone.id}")
        android.util.Log.d("USAGE_FORENSIC", "[USAGE_FORENSIC] END: ${sdfHuman.format(Date(endNowMs))} ($endNowMs) TimeZone: ${timeZone.id}")

        val pm = context.packageManager
        val dynamicLaunchers = cachedDynamicLaunchers ?: getInstalledLaunchers(pm).also {
            cachedDynamicLaunchers = it
        }
        val allExcludedLaunchers = systemLaunchers + dynamicLaunchers
        val resultMap = mutableMapOf<String, List<AppUsageEntity>>()
        val appNameCache = HashMap<String, String>(64)

        fun resolveAppNameCached(pkg: String): String {
            return appNameCache.getOrPut(pkg) { getAppNameForPackage(pm, pkg) }
        }

        if (usageStatsManager != null) {
            val todayStr = sdfDate.format(Date(endNowMs))
            val datesList = mutableListOf<String>()
            val allDaySessions = mutableListOf<com.digitalbalance.app.data.local.entity.SessionEntity>()

            for (i in 6 downTo 0) {
                val calDayStart = Calendar.getInstance(timeZone).apply {
                    add(Calendar.DAY_OF_YEAR, -i)
                    set(Calendar.HOUR_OF_DAY, 0)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                val dateStr = sdfDate.format(calDayStart.time)
                datesList.add(dateStr)

                val dayStartMs = calDayStart.timeInMillis
                val dayEndMs = if (dateStr == todayStr) {
                    endNowMs
                } else {
                    (calDayStart.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }.timeInMillis
                }

                // Look back 6h before midnight to capture sessions crossing 00:00 cleanly,
                // while isolating each day from multi-day UsageEvents buffer truncation.
                val queryStartMs = dayStartMs - (6L * 60L * 60L * 1000L)
                val usageEvents = usageStatsManager.queryEvents(queryStartMs, dayEndMs)
                val rawEvents = mutableListOf<RawUsageEvent>()
                val event = UsageEvents.Event()

                while (usageEvents.hasNextEvent()) {
                    usageEvents.getNextEvent(event)
                    val mappedType = when (event.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED -> SessionReconstructor.EVENT_MOVE_TO_FOREGROUND
                        UsageEvents.Event.ACTIVITY_PAUSED -> SessionReconstructor.EVENT_MOVE_TO_BACKGROUND
                        UsageEvents.Event.ACTIVITY_STOPPED -> SessionReconstructor.EVENT_ACTIVITY_STOPPED
                        UsageEvents.Event.SCREEN_NON_INTERACTIVE,
                        UsageEvents.Event.KEYGUARD_SHOWN,
                        UsageEvents.Event.DEVICE_SHUTDOWN -> SessionReconstructor.EVENT_SCREEN_NON_INTERACTIVE
                        else -> continue
                    }
                    val pkg = event.packageName ?: continue
                    rawEvents.add(
                        RawUsageEvent(
                            packageName = pkg,
                            appName = resolveAppNameCached(pkg),
                            eventType = mappedType,
                            timestampMs = event.timeStamp,
                            className = event.className ?: ""
                        )
                    )
                }

                val daySessions = SessionReconstructor.reconstructSessions(
                    events = rawEvents,
                    queryEndTimeMs = dayEndMs,
                    selfPackageName = selfPackageName,
                    dynamicLaunchers = dynamicLaunchers
                ).filter { it.date == dateStr }

                allDaySessions.addAll(daySessions)

                val rawDailyList = aggregator.aggregateSessionsToDailyUsage(dateStr, daySessions)

                var rawTotalMs = 0L
                var filteredTotalMs = 0L
                val finalFilteredList = mutableListOf<AppUsageEntity>()

                for (item in rawDailyList) {
                    rawTotalMs += item.foregroundTimeMs
                    val pkg = item.packageName

                    val isSelf = (pkg == selfPackageName)
                    val isLauncher = allExcludedLaunchers.contains(pkg)
                    val isFacing = isUserFacingApp(pm, pkg)
                    val excluded = isSelf || isLauncher || !isFacing

                    val reason = when {
                        isSelf -> "SELF_PACKAGE"
                        isLauncher -> "LAUNCHER_SYSTEM_UI"
                        !isFacing -> "NON_USER_FACING"
                        else -> "USER_FACING_APP"
                    }

                    if (!excluded && item.foregroundTimeMs > 0L) {
                        filteredTotalMs += item.foregroundTimeMs
                        finalFilteredList.add(item)
                    }

                    if (dateStr == todayStr) {
                        android.util.Log.d(
                            "USAGE_FORENSIC",
                            "[USAGE_FORENSIC] date=$dateStr timezone=${timeZone.id} package=$pkg app=${item.appName} rawUsageMs=${item.foregroundTimeMs} included=${!excluded} reason=$reason finalUsageMs=${if (excluded) 0L else item.foregroundTimeMs}"
                        )
                    }
                }

                // Fallback ONLY for past days where circular UsageEvents buffer no longer retains events
                if (finalFilteredList.isEmpty() && dateStr != todayStr) {
                    val sysStats = usageStatsManager.queryUsageStats(
                        UsageStatsManager.INTERVAL_DAILY,
                        dayStartMs,
                        dayEndMs
                    )
                    if (!sysStats.isNullOrEmpty()) {
                        val mergedByPkg = mutableMapOf<String, Long>()
                        for (stat in sysStats) {
                            // Only include daily buckets whose window substantially belongs to this local day
                            if (stat.firstTimeStamp >= dayEndMs || stat.lastTimeStamp <= dayStartMs) continue
                            val pkg = stat.packageName ?: continue
                            if (pkg == selfPackageName || allExcludedLaunchers.contains(pkg)) continue
                            if (stat.totalTimeInForeground > 0L && isUserFacingApp(pm, pkg)) {
                                mergedByPkg[pkg] = maxOf(mergedByPkg[pkg] ?: 0L, stat.totalTimeInForeground)
                            }
                        }
                        for ((pkg, fgMs) in mergedByPkg) {
                            val appName = resolveAppNameCached(pkg)
                            val cat = categoryProvider.getCategory(pkg)
                            finalFilteredList.add(
                                AppUsageEntity(
                                    date = dateStr,
                                    packageName = pkg,
                                    appName = appName,
                                    category = cat.name,
                                    foregroundTimeMs = fgMs,
                                    sessionCount = 1,
                                    isSocialMedia = categoryProvider.isSocialMedia(pkg),
                                    isSyncPending = true,
                                    updatedAt = System.currentTimeMillis()
                                )
                            )
                            filteredTotalMs += fgMs
                        }
                    }
                }

                if (dateStr == todayStr) {
                    android.util.Log.d("USAGE_FORENSIC", "[USAGE_FORENSIC] TOTAL_RAW_USAGE_MS=$rawTotalMs")
                    android.util.Log.d("USAGE_FORENSIC", "[USAGE_FORENSIC] TOTAL_AFTER_FILTERING_MS=$filteredTotalMs")
                }

                finalFilteredList.sortByDescending { it.foregroundTimeMs }
                appUsageDao.replaceUsageForDate(dateStr, finalFilteredList)
                resultMap[dateStr] = finalFilteredList

                val h = filteredTotalMs / (1000 * 60 * 60)
                val m = (filteredTotalMs / (1000 * 60)) % 60
                android.util.Log.d(
                    "SCREEN_TIME_HISTORY",
                    "[SCREEN_TIME_HISTORY] $dateStr = $filteredTotalMs ms (${h}h ${m}m)"
                )
            }

            try {
                sessionDao.replaceSessionsForDates(datesList, allDaySessions)
            } catch (_: Exception) {
            }
        }

        // Calculate risk & generate deduplicated recommendations for today
        val todayStr = sdfDate.format(Date())
        val todayList = resultMap[todayStr] ?: emptyList()
        val riskResult = BehavioralRiskEngine.calculateRiskScore(todayList)
        val dailyGoalMinutes = settingsDao.getSettingsSync()?.dailyGoalMinutes ?: RecommendationEngine.DEFAULT_DAILY_GOAL_MINUTES
        val generatedRecs = RecommendationEngine.generateRecommendations(
            riskResult = riskResult,
            dailyGoalMinutes = dailyGoalMinutes,
            nowMs = endNowMs
        )
        val todayMidnight = BehavioralAlertEvaluator.getLocalMidnightMs(endNowMs, timeZone)
        val existingTodayRecs = recommendationDao.getRecommendationsSinceSync(todayMidnight)
        val reconciled = RecommendationEngine.reconcileForToday(generatedRecs, existingTodayRecs)
        if (reconciled.isNotEmpty()) {
            recommendationDao.insertRecommendations(reconciled)
        }
        generateDailyReport(todayStr)
        resultMap.keys.filter { it != todayStr }.forEach { dateKey ->
            if (reportDao.getReportForDateSync(dateKey) == null) {
                generateDailyReport(dateKey)
            }
        }

        resultMap
        }
    }

    override suspend fun getUsageForDateRangeSync(startDate: String, endDate: String): List<AppUsageEntity> =
        withContext(Dispatchers.IO) {
            appUsageDao.getUsageBetweenDatesSync(startDate, endDate)
        }

    override suspend fun calculateTodayRisk(): RiskAssessmentResult = withContext(Dispatchers.IO) {
        val todayStr = getTodayDateString()
        var usageList = appUsageDao.getUsageForDateSync(todayStr)
        if (usageList.isEmpty()) {
            usageList = refreshUsageForToday()
        }
        return@withContext BehavioralRiskEngine.calculateRiskScore(usageList)
    }

    override fun getRecommendations(): Flow<List<RecommendationEntity>> {
        return recommendationDao.getAllRecommendations()
    }

    override fun getReportForDate(date: String): Flow<ReportEntity?> {
        return reportDao.getReportForDate(date)
    }

    override suspend fun generateDailyReport(date: String): ReportEntity = withContext(Dispatchers.IO) {
        val usageList = appUsageDao.getUsageForDateSync(date)
        val riskResult = BehavioralRiskEngine.calculateRiskScore(usageList)

        val topAppsSummary = usageList.take(5).joinToString(", ") { "${it.appName} (${it.foregroundTimeMs / 60000}m)" }
        val reasonsText = riskResult.reasons.joinToString("\n• ")

        val report = ReportEntity(
            reportDate = date,
            totalScreenTimeMs = riskResult.totalScreenTimeMs,
            socialMediaTimeMs = riskResult.highRiskCategoryTimeMs,
            totalSessions = riskResult.totalSessions,
            riskScore = riskResult.score,
            riskLevel = riskResult.riskLevel.name,
            topAppsSummary = if (topAppsSummary.isBlank()) "No usage recorded" else topAppsSummary,
            riskReasons = "• $reasonsText",
            generatedAt = System.currentTimeMillis()
        )

        reportDao.insertOrUpdateReport(report)
        return@withContext report
    }

    override suspend fun syncPendingUsageWithBackend(): Boolean = withContext(Dispatchers.IO) {
        val settings = settingsDao.getSettingsSync()
        if (settings?.syncEnabled == false) return@withContext false
        return@withContext cloudSyncRepository.syncAllUserData(manualTrigger = false) is
            com.digitalbalance.app.data.remote.SyncOperationResult.Success
    }

    private fun getInstalledLaunchers(pm: PackageManager): Set<String> {
        val launchers = mutableSetOf<String>()
        try {
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).apply {
                addCategory(android.content.Intent.CATEGORY_HOME)
            }
            val resolveInfos = pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
            for (info in resolveInfos) {
                info.activityInfo?.packageName?.let { pkg ->
                    launchers.add(pkg)
                }
            }
        } catch (_: Exception) {}
        return launchers
    }

    private fun isUserFacingApp(pm: PackageManager, packageName: String): Boolean {
        userFacingCache[packageName]?.let { return it }
        val dynamicLaunchers = cachedDynamicLaunchers ?: getInstalledLaunchers(pm).also {
            cachedDynamicLaunchers = it
        }
        val result = when {
            packageName == selfPackageName || systemLaunchers.contains(packageName) || dynamicLaunchers.contains(packageName) -> false
            pm.getLaunchIntentForPackage(packageName) != null -> true
            else -> categoryProvider.isSocialMedia(packageName)
        }
        userFacingCache[packageName] = result
        return result
    }

    private fun getAppNameForPackage(pm: PackageManager, pkg: String): String {
        return try {
            val appInfo = pm.getApplicationInfo(pkg, 0)
            pm.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            pkg
        }
    }

    private fun getTodayDateString(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = java.util.TimeZone.getDefault()
        }
        return sdf.format(Date())
    }
}
