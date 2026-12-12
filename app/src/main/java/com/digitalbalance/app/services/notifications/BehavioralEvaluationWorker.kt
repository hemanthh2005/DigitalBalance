package com.digitalbalance.app.services.notifications

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.digitalbalance.app.domain.model.EvaluationWindow
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject

@HiltWorker
class BehavioralEvaluationWorker @AssistedInject constructor(
    @Assisted private val appContext: Context,
    @Assisted workerParams: WorkerParameters,
    private val alertCoordinator: AlertCoordinator,
    private val schedulePreferences: AlertSchedulePreferences
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val windowName = inputData.getString(AlertScheduler.KEY_WINDOW_NAME)
        val window = try {
            if (windowName != null) EvaluationWindow.valueOf(windowName) else EvaluationWindow.ON_APP_REFRESH
        } catch (_: Exception) {
            EvaluationWindow.ON_APP_REFRESH
        }

        return try {
            alertCoordinator.evaluateAndNotify(
                window = window,
                refreshUsageFirst = true
            )

            // Re-schedule next day's window cleanly (require >= 60m delay so near-simultaneous execution doesn't loop)
            if (window != EvaluationWindow.ON_APP_REFRESH) {
                AlertScheduler.scheduleWindow(
                    context = appContext,
                    window = window,
                    targetHour = schedulePreferences.getHourForWindow(window),
                    minDelayMinutes = 60L
                )
            }
            Result.success()
        } catch (e: Exception) {
            if (runAttemptCount < 3) Result.retry() else Result.failure()
        }
    }
}
