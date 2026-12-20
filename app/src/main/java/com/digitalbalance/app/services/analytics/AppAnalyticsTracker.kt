package com.digitalbalance.app.services.analytics

import android.content.Context
import android.os.Bundle
import com.google.firebase.analytics.FirebaseAnalytics
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class LoggedAnalyticsEvent(
    val name: String,
    val params: Map<String, Any>,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Pure Kotlin privacy filter ensuring no PINs, passwords, emails, package names,
 * face embeddings, or sensitive per-app details ever reach Firebase Analytics.
 */
object AnalyticsEventSanitizer {

    private val forbiddenKeyFragments = listOf(
        "pin",
        "pass",
        "email",
        "uid",
        "token",
        "hash",
        "salt",
        "face",
        "photo",
        "image",
        "frame",
        "embedding",
        "age_pred",
        "age_year",
        "logit",
        "package",
        "app_name",
        "app_label"
    )

    fun sanitizeParams(raw: Map<String, Any>): Map<String, Any> {
        val clean = LinkedHashMap<String, Any>()
        for ((key, value) in raw) {
            val lowerKey = key.lowercase()
            if (forbiddenKeyFragments.any { lowerKey.contains(it) }) continue

            when (value) {
                is String -> {
                    val trimmed = value.trim()
                    if (trimmed.contains("@") ||
                        trimmed.startsWith("com.") ||
                        trimmed.startsWith("org.") ||
                        trimmed.startsWith("in.")
                    ) {
                        continue
                    }
                    clean[key] = trimmed.take(64)
                }
                is Int, is Long, is Double, is Float, is Boolean -> {
                    clean[key] = value
                }
            }
        }
        return clean
    }
}

@Singleton
class AppAnalyticsTracker @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val analytics: FirebaseAnalytics? by lazy {
        try {
            FirebaseAnalytics.getInstance(context).apply {
                setAnalyticsCollectionEnabled(true)
            }
        } catch (_: Exception) {
            null
        }
    }

    private val _recentEvents = MutableStateFlow<List<LoggedAnalyticsEvent>>(emptyList())
    val recentEvents: StateFlow<List<LoggedAnalyticsEvent>> = _recentEvents.asStateFlow()

    fun logAppOpen() {
        logEvent(FirebaseAnalytics.Event.APP_OPEN, mapOf("source" to "android_app"))
    }

    fun logScreenView(screenRoute: String) {
        logEvent(
            FirebaseAnalytics.Event.SCREEN_VIEW,
            mapOf(
                FirebaseAnalytics.Param.SCREEN_NAME to screenRoute.take(40),
                FirebaseAnalytics.Param.SCREEN_CLASS to "DigitalBalanceCompose"
            )
        )
    }

    fun logReportExport(periodType: String) {
        logEvent(
            "report_export",
            mapOf(
                "period_type" to periodType,
                "format" to "pdf"
            )
        )
    }

    fun logChildModeChanged(enabled: Boolean) {
        logEvent(
            "child_mode_enabled",
            mapOf("enabled" to enabled)
        )
    }

    fun logProtectedAppToggled(isProtected: Boolean, protectedCount: Int) {
        logEvent(
            "protected_app_added",
            mapOf(
                "action" to if (isProtected) "enabled" else "disabled",
                "protected_count" to protectedCount
            )
        )
    }

    fun logRecommendationViewed(category: String) {
        logEvent(
            "recommendation_viewed",
            mapOf("category" to category.lowercase())
        )
    }

    fun logCloudSync(success: Boolean, itemCount: Int) {
        logEvent(
            "cloud_sync",
            mapOf(
                "success" to success,
                "items_count" to itemCount
            )
        )
    }

    fun logAccountAction(action: String) {
        logEvent(
            "guardian_account_action",
            mapOf("action" to action)
        )
    }

    fun logEvent(name: String, rawParams: Map<String, Any> = emptyMap()) {
        val safeName = name.take(40)
        val safeParams = AnalyticsEventSanitizer.sanitizeParams(rawParams)
        val event = LoggedAnalyticsEvent(name = safeName, params = safeParams)
        _recentEvents.value = (listOf(event) + _recentEvents.value).take(25)

        try {
            val bundle = Bundle()
            for ((k, v) in safeParams) {
                when (v) {
                    is String -> bundle.putString(k, v)
                    is Int -> bundle.putLong(k, v.toLong())
                    is Long -> bundle.putLong(k, v)
                    is Double -> bundle.putDouble(k, v)
                    is Float -> bundle.putDouble(k, v.toDouble())
                    is Boolean -> bundle.putLong(k, if (v) 1L else 0L)
                }
            }
            analytics?.logEvent(safeName, bundle)
        } catch (_: Exception) {
            // Analytics must never interrupt user flows.
        }
    }
}
