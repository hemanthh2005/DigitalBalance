package com.digitalbalance.app.services.notifications

import android.content.Context
import com.digitalbalance.app.domain.model.EvaluationWindow
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

data class EvaluationScheduleConfig(
    val morningHour: Int = EvaluationWindow.MORNING.defaultHour,
    val afternoonHour: Int = EvaluationWindow.AFTERNOON.defaultHour,
    val eveningHour: Int = EvaluationWindow.EVENING.defaultHour
)

@Singleton
class AlertSchedulePreferences @Inject constructor(
    @ApplicationContext context: Context
) {
    private val prefs = context.getSharedPreferences("digital_balance_alert_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_MORNING_HOUR = "morning_eval_hour"
        private const val KEY_AFTERNOON_HOUR = "afternoon_eval_hour"
        private const val KEY_EVENING_HOUR = "evening_eval_hour"
    }

    fun getConfig(): EvaluationScheduleConfig {
        return EvaluationScheduleConfig(
            morningHour = prefs.getInt(KEY_MORNING_HOUR, EvaluationWindow.MORNING.defaultHour).coerceIn(5, 11),
            afternoonHour = prefs.getInt(KEY_AFTERNOON_HOUR, EvaluationWindow.AFTERNOON.defaultHour).coerceIn(12, 17),
            eveningHour = prefs.getInt(KEY_EVENING_HOUR, EvaluationWindow.EVENING.defaultHour).coerceIn(18, 23)
        )
    }

    fun getHourForWindow(window: EvaluationWindow): Int {
        val cfg = getConfig()
        return when (window) {
            EvaluationWindow.MORNING -> cfg.morningHour
            EvaluationWindow.AFTERNOON -> cfg.afternoonHour
            EvaluationWindow.EVENING -> cfg.eveningHour
            EvaluationWindow.ON_APP_REFRESH -> -1
        }
    }

    fun updateWindowHour(window: EvaluationWindow, hour: Int) {
        val editor = prefs.edit()
        when (window) {
            EvaluationWindow.MORNING -> editor.putInt(KEY_MORNING_HOUR, hour.coerceIn(5, 11))
            EvaluationWindow.AFTERNOON -> editor.putInt(KEY_AFTERNOON_HOUR, hour.coerceIn(12, 17))
            EvaluationWindow.EVENING -> editor.putInt(KEY_EVENING_HOUR, hour.coerceIn(18, 23))
            EvaluationWindow.ON_APP_REFRESH -> Unit
        }
        editor.apply()
    }
}
