package com.digitalbalance.app.services.usage

import com.digitalbalance.app.data.local.entity.SessionEntity
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class RawUsageEvent(
    val packageName: String,
    val appName: String,
    val eventType: Int, // 1 = MOVE_TO_FOREGROUND (RESUMED), 2 = PAUSED, 3 = SCREEN_NON_INTERACTIVE, 4 = ACTIVITY_STOPPED
    val timestampMs: Long,
    val className: String = ""
)

object SessionReconstructor {

    const val EVENT_MOVE_TO_FOREGROUND = 1
    const val EVENT_MOVE_TO_BACKGROUND = 2
    const val EVENT_SCREEN_NON_INTERACTIVE = 3
    const val EVENT_ACTIVITY_STOPPED = 4

    private const val INTRA_APP_SWITCH_MERGE_GAP_MS = 1_500L

    private val defaultLauncherPackages = setOf(
        "com.google.android.apps.nexuslauncher",
        "com.sec.android.app.launcher",
        "com.miui.home",
        "com.oppo.launcher",
        "com.vivo.launcher",
        "com.bbk.launcher2",
        "com.oneplus.launcher",
        "com.android.launcher3"
    )

    /**
     * Reconstructs raw Android UsageEvents into accurate foreground sessions.
     *
     * Fixes component-level tracking across internal multi-Activity apps (e.g., Instagram
     * switching from MainActivity to Reels/ModalActivity): a delayed ACTIVITY_STOPPED from an
     * older Activity no longer terminates the active foreground session of a newly resumed
     * Activity in the same package.
     *
     * Excludes launcher idle time and DigitalBalance self-usage.
     * Closes sessions on SCREEN_NON_INTERACTIVE / KEYGUARD_SHOWN / DEVICE_SHUTDOWN.
     * Handles local calendar midnight splitting cleanly.
     */
    fun reconstructSessions(
        events: List<RawUsageEvent>,
        queryEndTimeMs: Long = System.currentTimeMillis(),
        selfPackageName: String = "com.digitalbalance.app",
        dynamicLaunchers: Set<String> = emptySet()
    ): List<SessionEntity> {
        val launcherPackages = defaultLauncherPackages + dynamicLaunchers
        val sortedEvents = events.sortedBy { it.timestampMs }

        val activeComponentsByPkg = mutableMapOf<String, MutableSet<String>>()
        val packageOpenStart = mutableMapOf<String, RawUsageEvent>()
        val resultSessions = mutableListOf<SessionEntity>()

        for (event in sortedEvents) {
            val pkg = event.packageName
            if (pkg.isNotBlank() && (pkg == selfPackageName || launcherPackages.contains(pkg))) {
                continue
            }

            val compKey = event.className.ifBlank { "__default__" }

            when (event.eventType) {
                EVENT_MOVE_TO_FOREGROUND -> {
                    val activeComps = activeComponentsByPkg.getOrPut(pkg) { mutableSetOf() }

                    if (compKey == "__default__" && activeComps.contains("__default__")) {
                        // Legacy classless event stream: close prior unclosed start before reopening
                        val prevStart = packageOpenStart.remove(pkg)
                        if (prevStart != null && event.timestampMs > prevStart.timestampMs) {
                            resultSessions.addAll(
                                splitSessionAtMidnight(
                                    pkg = prevStart.packageName,
                                    appName = prevStart.appName,
                                    startTimeMs = prevStart.timestampMs,
                                    endTimeMs = event.timestampMs
                                )
                            )
                        }
                        activeComps.clear()
                    }

                    val wasEmpty = activeComps.isEmpty()
                    activeComps.add(compKey)
                    if (wasEmpty) {
                        packageOpenStart[pkg] = event
                    }
                }

                EVENT_MOVE_TO_BACKGROUND -> {
                    val activeComps = activeComponentsByPkg[pkg] ?: continue
                    if (compKey == "__default__") {
                        activeComps.clear()
                    } else {
                        activeComps.remove(compKey)
                    }

                    if (activeComps.isEmpty()) {
                        activeComponentsByPkg.remove(pkg)
                        val startEvent = packageOpenStart.remove(pkg)
                        if (startEvent != null && event.timestampMs > startEvent.timestampMs) {
                            resultSessions.addAll(
                                splitSessionAtMidnight(
                                    pkg = startEvent.packageName,
                                    appName = startEvent.appName,
                                    startTimeMs = startEvent.timestampMs,
                                    endTimeMs = event.timestampMs
                                )
                            )
                        }
                    }
                }

                EVENT_ACTIVITY_STOPPED -> {
                    // Only close if this specific component was still considered foreground-active
                    // and removing it leaves the package with zero active foreground components.
                    val activeComps = activeComponentsByPkg[pkg] ?: continue
                    if (compKey != "__default__") {
                        val removed = activeComps.remove(compKey)
                        if (!removed) continue
                    } else {
                        continue
                    }

                    if (activeComps.isEmpty()) {
                        activeComponentsByPkg.remove(pkg)
                        val startEvent = packageOpenStart.remove(pkg)
                        if (startEvent != null && event.timestampMs > startEvent.timestampMs) {
                            resultSessions.addAll(
                                splitSessionAtMidnight(
                                    pkg = startEvent.packageName,
                                    appName = startEvent.appName,
                                    startTimeMs = startEvent.timestampMs,
                                    endTimeMs = event.timestampMs
                                )
                            )
                        }
                    }
                }

                EVENT_SCREEN_NON_INTERACTIVE -> {
                    for ((activePkg, startEvent) in packageOpenStart) {
                        if (event.timestampMs > startEvent.timestampMs) {
                            resultSessions.addAll(
                                splitSessionAtMidnight(
                                    pkg = activePkg,
                                    appName = startEvent.appName,
                                    startTimeMs = startEvent.timestampMs,
                                    endTimeMs = event.timestampMs
                                )
                            )
                        }
                    }
                    packageOpenStart.clear()
                    activeComponentsByPkg.clear()
                }
            }
        }

        // Clip still-open foreground sessions at queryEndTimeMs
        for ((pkg, startEvent) in packageOpenStart) {
            if (queryEndTimeMs > startEvent.timestampMs) {
                resultSessions.addAll(
                    splitSessionAtMidnight(
                        pkg = pkg,
                        appName = startEvent.appName,
                        startTimeMs = startEvent.timestampMs,
                        endTimeMs = queryEndTimeMs
                    )
                )
            }
        }

        return coalesceIntraAppTransitions(resultSessions)
    }

    /**
     * Merges back-to-back internal Activity transitions within the same package on the same
     * calendar day when the inter-activity gap is <= 1.5s, summing exact active foreground durations
     * without inflating session launch counts.
     */
    private fun coalesceIntraAppTransitions(sessions: List<SessionEntity>): List<SessionEntity> {
        if (sessions.size <= 1) return sessions
        val sorted = sessions.sortedWith(compareBy<SessionEntity> { it.date }.thenBy { it.packageName }.thenBy { it.startTimeMs })
        val merged = mutableListOf<SessionEntity>()

        for (current in sorted) {
            val prev = merged.lastOrNull()
            if (prev != null &&
                prev.packageName == current.packageName &&
                prev.date == current.date &&
                (current.startTimeMs - prev.endTimeMs) in 0L..INTRA_APP_SWITCH_MERGE_GAP_MS
            ) {
                merged[merged.lastIndex] = prev.copy(
                    endTimeMs = maxOf(prev.endTimeMs, current.endTimeMs),
                    durationMs = prev.durationMs + current.durationMs,
                    isMidnightSplit = prev.isMidnightSplit || current.isMidnightSplit
                )
            } else {
                merged.add(current)
            }
        }
        return merged.sortedBy { it.startTimeMs }
    }

    /**
     * Splits a session if it crosses one or more local calendar midnight boundaries (00:00:00).
     */
    fun splitSessionAtMidnight(
        pkg: String,
        appName: String,
        startTimeMs: Long,
        endTimeMs: Long
    ): List<SessionEntity> {
        if (endTimeMs <= startTimeMs) return emptyList()

        val sessions = mutableListOf<SessionEntity>()
        var currentStart = startTimeMs

        while (currentStart < endTimeMs) {
            val nextMidnight = getNextMidnightMs(currentStart)

            if (nextMidnight in (currentStart + 1)..endTimeMs) {
                val duration = nextMidnight - currentStart
                val dateStr = formatDate(currentStart)
                sessions.add(
                    SessionEntity(
                        packageName = pkg,
                        appName = appName,
                        startTimeMs = currentStart,
                        endTimeMs = nextMidnight,
                        durationMs = duration,
                        date = dateStr,
                        isMidnightSplit = true
                    )
                )
                currentStart = nextMidnight
            } else {
                val duration = endTimeMs - currentStart
                val dateStr = formatDate(currentStart)
                sessions.add(
                    SessionEntity(
                        packageName = pkg,
                        appName = appName,
                        startTimeMs = currentStart,
                        endTimeMs = endTimeMs,
                        durationMs = duration,
                        date = dateStr,
                        isMidnightSplit = currentStart != startTimeMs
                    )
                )
                break
            }
        }

        return sessions
    }

    private fun getNextMidnightMs(timeMs: Long): Long {
        val calendar = Calendar.getInstance(TimeZone.getDefault())
        calendar.timeInMillis = timeMs
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        calendar.add(Calendar.DAY_OF_YEAR, 1)
        return calendar.timeInMillis
    }

    fun formatDate(timeMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }
        return sdf.format(Date(timeMs))
    }
}
