package com.digitalbalance.app

import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.data.local.entity.NotificationEntity
import com.digitalbalance.app.data.local.entity.RecommendationEntity
import com.digitalbalance.app.data.local.entity.ReportEntity
import com.digitalbalance.app.data.local.entity.SettingsEntity
import com.digitalbalance.app.data.local.entity.UserEntity
import com.digitalbalance.app.data.remote.CloudSyncStatus
import com.digitalbalance.app.data.remote.CloudSyncSummary
import com.digitalbalance.app.data.remote.FirestoreSyncPayloadMapper
import com.digitalbalance.app.data.repository.AuthInputAndErrorHelper
import com.digitalbalance.app.services.analytics.AnalyticsEventSanitizer
import com.digitalbalance.app.services.notifications.EvaluationScheduleConfig
import com.digitalbalance.app.ui.components.formatDurationHuman
import com.digitalbalance.app.ui.navigation.Screen
import com.digitalbalance.app.ui.navigation.bottomNavScreens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FirebaseProfileAndSyncTest {

    @Test
    fun navigationRoutes_includeProfileAndDistinctTabs() {
        val routes = listOf(
            Screen.Home.route,
            Screen.Insights.route,
            Screen.ChildMode.route,
            Screen.Reports.route,
            Screen.Settings.route,
            Screen.Profile.route,
            Screen.Notifications.route,
            Screen.Login.route,
            Screen.SignUp.route
        )
        assertEquals(routes.size, routes.toSet().size)
        assertTrue(routes.all { it.isNotBlank() })
        assertEquals("profile", Screen.Profile.route)
        assertEquals(5, bottomNavScreens.size)
        assertFalse(bottomNavScreens.any { it.route == Screen.Profile.route })
    }

    @Test
    fun firebaseAuthValidation_rejectsMalformedLoginAndSignUp() {
        assertNotNull(AuthInputAndErrorHelper.validateLoginInputs("", "secret123"))
        assertNotNull(AuthInputAndErrorHelper.validateLoginInputs("bad-email", "secret123"))
        assertNotNull(AuthInputAndErrorHelper.validateLoginInputs("parent@example.com", ""))
        assertNull(AuthInputAndErrorHelper.validateLoginInputs("parent@example.com", "secret123"))

        assertNotNull(AuthInputAndErrorHelper.validateSignUpInputs("parent@example.com", "secret123", "A"))
        assertNotNull(AuthInputAndErrorHelper.validateSignUpInputs("invalid", "secret123", "Parent"))
        assertNotNull(AuthInputAndErrorHelper.validateSignUpInputs("parent@example.com", "123", "Parent"))
        assertNull(AuthInputAndErrorHelper.validateSignUpInputs("parent@example.com", "123456", "Parent"))
    }

    @Test
    fun firebaseAuthErrors_mapDuplicateWrongCredsNetworkAndDemoConfigClearly() {
        val dupMsg = AuthInputAndErrorHelper.mapAuthErrorMessage(
            errorCode = "ERROR_EMAIL_ALREADY_IN_USE",
            rawMessage = null,
            isNetworkError = false,
            isDemoConfig = false
        )
        assertTrue(dupMsg.contains("already exists", ignoreCase = true))

        val wrongPass = AuthInputAndErrorHelper.mapAuthErrorMessage(
            errorCode = "ERROR_INVALID_CREDENTIAL",
            rawMessage = null,
            isNetworkError = false,
            isDemoConfig = false
        )
        assertTrue(wrongPass.contains("Incorrect", ignoreCase = true))

        val netErr = AuthInputAndErrorHelper.mapAuthErrorMessage(
            errorCode = null,
            rawMessage = "network error",
            isNetworkError = true,
            isDemoConfig = false
        )
        assertTrue(netErr.contains("Network unavailable", ignoreCase = true))

        val demoErr = AuthInputAndErrorHelper.mapAuthErrorMessage(
            errorCode = null,
            rawMessage = "API key not valid",
            isNetworkError = false,
            isDemoConfig = true
        )
        assertTrue(demoErr.contains("google-services.json", ignoreCase = true))
    }

    @Test
    fun firestoreMapper_usesDeterministicDocIdsAndExcludesPinAndBiometricSecrets() {
        assertEquals(
            "2026-12-20_com_google_android_youtube",
            FirestoreSyncPayloadMapper.usageDocId("2026-12-20", "com.google.android.youtube")
        )
        assertEquals("2026-12-20", FirestoreSyncPayloadMapper.reportDocId("2026-12-20"))

        val rec1 = RecommendationEntity(
            id = 1L,
            title = "Take a Screen-Time Break",
            explanation = "Screen time exceeded goal.",
            reason = "Goal reached",
            suggestedAction = "Step away for 15 minutes.",
            priority = "HIGH",
            category = "SCREEN_TIME",
            timestamp = 1797724800000L
        )
        val rec2 = rec1.copy(id = 99L)
        assertEquals(
            FirestoreSyncPayloadMapper.recommendationDocId(rec1),
            FirestoreSyncPayloadMapper.recommendationDocId(rec2)
        )

        val settingsWithSecretPin = SettingsEntity(
            id = 1,
            childModeEnabled = true,
            guardianPinHash = "abcd1234:deadbeef998877",
            syncEnabled = true,
            notificationEnabled = true,
            dailyGoalMinutes = 240,
            lastSyncTimestamp = 1000L
        )
        val user = UserEntity(
            uid = "uid_123",
            email = "guardian@example.com",
            displayName = "Hemanth",
            isGuardian = true
        )
        val settingsMap = FirestoreSyncPayloadMapper.toSettingsMap(
            settings = settingsWithSecretPin,
            schedule = EvaluationScheduleConfig(9, 14, 20),
            user = user,
            syncedAtMs = 5000L
        )

        assertFalse(settingsMap.containsKey("guardianPinHash"))
        assertFalse(settingsMap.containsKey("pin"))
        assertFalse(settingsMap.containsKey("password"))
        assertEquals(true, settingsMap["childModeEnabled"])
        assertEquals(240, settingsMap["dailyGoalMinutes"])
        assertEquals("Hemanth", settingsMap["displayName"])

        val usageMap = FirestoreSyncPayloadMapper.toUsageMap(
            AppUsageEntity(
                date = "2026-12-20",
                packageName = "com.instagram.android",
                appName = "Instagram",
                category = "SOCIAL",
                foregroundTimeMs = 120_000L,
                sessionCount = 4,
                isSocialMedia = true
            ),
            syncedAtMs = 5000L
        )
        assertEquals("Instagram", usageMap["appName"])

        val reportMap = FirestoreSyncPayloadMapper.toReportMap(
            ReportEntity(
                reportDate = "2026-12-20",
                totalScreenTimeMs = 300_000L,
                socialMediaTimeMs = 120_000L,
                totalSessions = 10,
                riskScore = 72,
                riskLevel = "LOW",
                topAppsSummary = "Instagram (2m)",
                riskReasons = "• Balanced"
            ),
            syncedAtMs = 5000L
        )
        assertEquals(72, reportMap["riskScore"])

        val notifId = FirestoreSyncPayloadMapper.notificationDocId(
            NotificationEntity(title = "Alert", message = "High usage", type = "ALERT", timestamp = 9001L)
        )
        assertEquals("alert_9001", notifId)
    }

    @Test
    fun firestoreSecurityRules_existAndIsolateUsers() {
        val rulesFile = listOf(File("firestore.rules"), File("../firestore.rules")).firstOrNull { it.exists() }
        assertNotNull("firestore.rules file must exist", rulesFile)
        val content = rulesFile!!.readText()
        assertTrue(content.contains("request.auth != null && request.auth.uid == userId"))
        assertTrue(content.contains("match /usage/{docId}"))
        assertTrue(content.contains("match /reports/{docId}"))
        assertTrue(content.contains("match /recommendations/{docId}"))
        assertTrue(content.contains("match /notifications/{docId}"))
        assertTrue(content.contains("match /meta/{docId}"))
        assertTrue(content.contains("guardianPinHash"))
        assertTrue(content.contains("allow read, write: if false;"))
    }

    @Test
    fun analyticsSanitizer_stripsSensitiveParametersAndRetainsSafeMetrics() {
        val dirty = mapOf(
            "screen_name" to "profile",
            "guardian_pin" to "1234",
            "password" to "hunter2",
            "user_email" to "guardian@example.com",
            "face_embedding" to "vector",
            "blocked_package" to "com.instagram.android",
            "raw_str_email" to "test@domain.com",
            "raw_str_pkg" to "com.whatsapp",
            "protected_count" to 3,
            "enabled" to true,
            "period_type" to "weekly"
        )
        val clean = AnalyticsEventSanitizer.sanitizeParams(dirty)
        assertEquals("profile", clean["screen_name"])
        assertEquals(3, clean["protected_count"])
        assertEquals(true, clean["enabled"])
        assertEquals("weekly", clean["period_type"])
        assertFalse(clean.containsKey("guardian_pin"))
        assertFalse(clean.containsKey("password"))
        assertFalse(clean.containsKey("user_email"))
        assertFalse(clean.containsKey("face_embedding"))
        assertFalse(clean.containsKey("blocked_package"))
        assertFalse(clean.containsKey("raw_str_email"))
        assertFalse(clean.containsKey("raw_str_pkg"))
    }

    @Test
    fun syncSummaryDefaultsAndDurationFormatting_areAccurate() {
        val defaultSummary = CloudSyncSummary()
        assertEquals(CloudSyncStatus.SIGNED_OUT_LOCAL, defaultSummary.status)
        assertEquals(0L, defaultSummary.lastSyncTimestampMs)

        assertEquals("0m", formatDurationHuman(0L))
        assertEquals("45m", formatDurationHuman(45 * 60_000L))
        assertEquals("2h", formatDurationHuman(120 * 60_000L))
        assertEquals("5h 19m", formatDurationHuman((5 * 60 + 19) * 60_000L))
    }

    @Test
    fun screenUiStates_enforceFailSafeDefaultsAndNoFakeUserData() {
        val profileDefault = com.digitalbalance.app.ui.screens.profile.ProfileUiState()
        assertNull(profileDefault.currentUser)
        assertEquals(CloudSyncStatus.SIGNED_OUT_LOCAL, profileDefault.syncSummary.status)

        val settingsDefault = com.digitalbalance.app.ui.screens.settings.SettingsUiState()
        assertNull(settingsDefault.currentUser)
        assertEquals(180, settingsDefault.dailyGoalMinutes)
        assertTrue(settingsDefault.syncEnabled)

        val reportsDefault = com.digitalbalance.app.ui.screens.reports.ReportsUiState()
        assertEquals(com.digitalbalance.app.ui.screens.reports.ReportPeriodMode.DAILY, reportsDefault.periodMode)
        assertFalse(reportsDefault.isExportingPdf)

        val childDefault = com.digitalbalance.app.ui.screens.childmode.ChildModeUiState()
        assertFalse(childDefault.isChildModeEnabled)
        assertFalse(childDefault.guardianPinSet)
        assertEquals("ALL", childDefault.selectedFilter)

        val offlineSummary = CloudSyncSummary(
            status = CloudSyncStatus.OFFLINE_QUEUED,
            pendingCount = 5,
            isDemoFirebaseConfig = false
        )
        assertEquals(CloudSyncStatus.OFFLINE_QUEUED, offlineSummary.status)
        assertEquals(5, offlineSummary.pendingCount)
    }
}
