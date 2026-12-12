package com.digitalbalance.app.services.notifications

import android.content.Context
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.digitalbalance.app.domain.model.EvaluationWindow
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.TimeUnit

object AlertScheduler {

    const val KEY_WINDOW_NAME = "evaluation_window_name"
    private const val WORK_PREFIX = "digitalbalance_eval_window_"

    fun scheduleAllWindows(context: Context) {
        val prefs = AlertSchedulePreferences(context)
        listOf(
            EvaluationWindow.MORNING,
            EvaluationWindow.AFTERNOON,
            EvaluationWindow.EVENING
        ).forEach { window ->
            scheduleWindow(context, window, prefs.getHourForWindow(window))
        }
    }

    fun scheduleWindow(
        context: Context,
        window: EvaluationWindow,
        targetHour: Int,
        minDelayMinutes: Long = 0L
    ) {
        if (window == EvaluationWindow.ON_APP_REFRESH || targetHour !in 0..23) return

        val delayMs = computeDelayToNextWindowMs(
            targetHour = targetHour,
            nowMs = System.currentTimeMillis(),
            timeZone = TimeZone.getDefault(),
            minDelayMs = minDelayMinutes * 60_000L
        )

        val request = OneTimeWorkRequestBuilder<BehavioralEvaluationWorker>()
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_WINDOW_NAME to window.name))
            .addTag(WORK_PREFIX + window.name)
            .build()

        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_PREFIX + window.name,
            ExistingWorkPolicy.REPLACE,
            request
        )
    }

    /**
     * Computes local-timezone delay until the next occurrence of [targetHour]:00.
     * Naturally adapts to DST transitions and device timezone updates.
     */
    fun computeDelayToNextWindowMs(
        targetHour: Int,
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault(),
        minDelayMs: Long = 0L
    ): Long {
        val target = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, targetHour)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= nowMs + minDelayMs) {
                add(Calendar.DAY_OF_YEAR, 1)
            }
        }
        return (target.timeInMillis - nowMs).coerceAtLeast(60_000L)
    }
}
