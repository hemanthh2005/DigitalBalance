package com.digitalbalance.app.services.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import com.digitalbalance.app.domain.repository.ChildSafetyRepository
import com.digitalbalance.app.services.notifications.AlertCoordinator
import com.digitalbalance.app.ui.screens.childmode.RestrictionOverlayActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class AppProtectionAccessibilityService : AccessibilityService() {

    @Inject
    lateinit var childSafetyRepository: ChildSafetyRepository

    @Inject
    lateinit var alertCoordinator: AlertCoordinator

    private var serviceScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var collectorJob: Job? = null

    private val knownLaunchers = setOf(
        "com.google.android.apps.nexuslauncher",
        "com.sec.android.app.launcher",
        "com.miui.home",
        "com.oppo.launcher",
        "com.vivo.launcher",
        "com.bbk.launcher2",
        "com.oneplus.launcher",
        "com.android.launcher",
        "com.android.launcher3"
    )

    private val transientSystemPackages = setOf(
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.google.android.inputmethod.latin"
    )

    @Volatile
    private var isChildModeEnabledFast: Boolean = false

    @Volatile
    private var protectedPackagesFast: Set<String> = emptySet()

    @Volatile
    private var cachedLaunchersFast: Set<String> = knownLaunchers

    @Volatile
    private var lastOverlayPackage: String? = null

    @Volatile
    private var lastOverlayLaunchMs: Long = 0L

    @Volatile
    private var currentForegroundPackage: String? = null

    private val expiryHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var pendingExpiryRunnable: Runnable? = null

    private val screenOffOrShutdownReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_OFF || action == Intent.ACTION_SHUTDOWN) {
                accessControlManager.clearAuthorization()
                cancelExpiryTimer()
                lastOverlayPackage = null
            }
        }
    }

    private var receiverRegistered = false

    companion object {
        private const val TAG = "CHILD_SAFETY_PERF"
        private const val TAG_ACCESS = "ACCESS_CONTROL_DIAG"
        private const val OVERLAY_DEBOUNCE_MS = 450L

        val accessControlManager = AccessControlManager()

        @Volatile
        private var activeServiceInstance: AppProtectionAccessibilityService? = null

        @Volatile
        var isServiceConnected: Boolean = false
            private set

        @Volatile
        var lastInterceptLatencyMs: Long = 0L
            private set

        fun authorizePackageFromPermittedFaceVerification(
            packageName: String,
            verificationResult: com.digitalbalance.app.camera.VerificationResult,
            expectedSessionToken: Long,
            currentSessionToken: Long,
            sessionTtlMs: Long = AccessControlManager.DEFAULT_SESSION_TTL_MS
        ): AuthorizationSession? {
            val session = accessControlManager.authorizePackageFromPermittedFaceVerification(
                packageName = packageName,
                verificationResult = verificationResult,
                expectedSessionToken = expectedSessionToken,
                currentSessionToken = currentSessionToken,
                sessionTtlMs = sessionTtlMs
            )
            if (session != null) {
                activeServiceInstance?.scheduleSessionExpiryCheck(session.packageName, session.expiresAtMs)
            }
            return session
        }

        fun authorizePackageFromGuardianPin(
            packageName: String,
            pinVerified: Boolean,
            rateLimited: Boolean,
            priorDecision: com.digitalbalance.app.camera.FinalAccessDecision?,
            sessionTtlMs: Long = AccessControlManager.DEFAULT_SESSION_TTL_MS
        ): AuthorizationSession? {
            val session = accessControlManager.authorizePackageFromGuardianPin(
                packageName = packageName,
                pinVerified = pinVerified,
                rateLimited = rateLimited,
                priorDecision = priorDecision,
                sessionTtlMs = sessionTtlMs
            )
            if (session != null) {
                activeServiceInstance?.scheduleSessionExpiryCheck(session.packageName, session.expiresAtMs)
            }
            return session
        }

        fun clearAuthorization() {
            accessControlManager.clearAuthorization()
            activeServiceInstance?.cancelExpiryTimer()
        }

        fun updateAccessState(state: AccessControlState) {
            accessControlManager.updateState(state)
        }

        fun getAuthorizationSnapshot(targetPackage: String? = null): AuthorizationStatusSnapshot {
            return accessControlManager.getAuthorizationSnapshot(targetPackage)
        }

        /**
         * Authoritative check across both AccessibilityManager enabled list and Settings.Secure,
         * matching both canonical and shortened ComponentName string representations.
         */
        fun isAccessibilitySettingEnabled(context: Context): Boolean {
            val expectedComponent = ComponentName(context, AppProtectionAccessibilityService::class.java)

            try {
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                val enabledList = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                if (enabledList?.any { info ->
                        val si = info.resolveInfo?.serviceInfo
                        si != null && si.packageName == expectedComponent.packageName &&
                            si.name == expectedComponent.className
                    } == true
                ) {
                    return true
                }
            } catch (_: Exception) {
            }

            val enabledServices = try {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            } catch (_: Exception) {
                null
            } ?: return false

            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                val flattened = splitter.next()
                val parsed = ComponentName.unflattenFromString(flattened)
                if (parsed == expectedComponent) {
                    return true
                }
            }
            return false
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeServiceInstance = this
        isServiceConnected = true
        // Fail closed on service/process restart: never retain stale authorization
        accessControlManager.clearAuthorization()

        if (!serviceScope.coroutineContext[Job]?.isActive.let { it == true }) {
            serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        }

        startPreloadingCaches()
        registerScreenOffAndShutdownReceiver()
    }

    private fun startPreloadingCaches() {
        collectorJob?.cancel()
        collectorJob = serviceScope.launch {
            cachedLaunchersFast = queryLauncherPackages()
            com.digitalbalance.app.camera.TfliteAgeEstimator.warmUp(applicationContext)
            com.digitalbalance.app.camera.TflitePadDetector.warmUp(applicationContext)

            launch {
                childSafetyRepository.getSettings().collect { settings ->
                    val enabled = settings?.childModeEnabled == true
                    isChildModeEnabledFast = enabled
                    accessControlManager.onProtectionStateChanged(enabled, protectedPackagesFast)
                    if (!enabled) cancelExpiryTimer()
                }
            }
            launch {
                childSafetyRepository.getProtectedApps().collect { apps ->
                    val newSet = apps.filter { it.isProtected }.map { it.packageName }.toSet()
                    protectedPackagesFast = newSet
                    accessControlManager.onProtectionStateChanged(isChildModeEnabledFast, newSet)
                }
            }
        }
    }

    private fun registerScreenOffAndShutdownReceiver() {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SHUTDOWN)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffOrShutdownReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOffOrShutdownReceiver, filter)
            }
            receiverRegistered = true
        } catch (_: Exception) {
        }
    }

    private fun scheduleSessionExpiryCheck(packageName: String, expiresAtMs: Long) {
        expiryHandler.post {
            cancelExpiryTimer()
            val delayMs = (expiresAtMs - System.currentTimeMillis()).coerceAtLeast(50L)
            val runnable = Runnable {
                val expired = accessControlManager.expireIfNeeded()
                val fg = currentForegroundPackage
                if (expired && isChildModeEnabledFast && fg == packageName && protectedPackagesFast.contains(packageName)) {
                    Log.i(TAG_ACCESS, "Authorization expired for $packageName; re-displaying restriction.")
                    lastOverlayPackage = null
                    launchRestrictionOverlay(packageName, SystemClock.elapsedRealtime())
                }
            }
            pendingExpiryRunnable = runnable
            expiryHandler.postDelayed(runnable, delayMs)
        }
    }

    private fun cancelExpiryTimer() {
        pendingExpiryRunnable?.let { expiryHandler.removeCallbacks(it) }
        pendingExpiryRunnable = null
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return
        }

        val eventStartNs = SystemClock.elapsedRealtimeNanos()
        val packageName = event.packageName?.toString() ?: return
        currentForegroundPackage = packageName
        val isTransient = transientSystemPackages.contains(packageName) || packageName.contains("inputmethod")

        val decision = accessControlManager.onWindowStateChanged(
            packageName = packageName,
            selfPackage = applicationContext.packageName,
            launcherPackages = cachedLaunchersFast,
            isTransientSystemUi = isTransient
        )

        if (decision != ForegroundDecision.EVALUATE_PROTECTION) {
            if (decision == ForegroundDecision.ALLOW_SYSTEM_EXEMPT) {
                lastOverlayPackage = null
            }
            return
        }

        // Fast-path synchronous check in RAM (zero SQLite / PackageManager IPC on foreground switches)
        if (!isChildModeEnabledFast || !protectedPackagesFast.contains(packageName)) {
            return
        }

        val nowMs = SystemClock.elapsedRealtime()
        if (packageName == lastOverlayPackage &&
            (nowMs - lastOverlayLaunchMs) < OVERLAY_DEBOUNCE_MS &&
            accessControlManager.currentState == AccessControlState.RESTRICTION_DISPLAYED
        ) {
            return
        }

        launchRestrictionOverlay(packageName, nowMs)

        val latencyMs = ((SystemClock.elapsedRealtimeNanos() - eventStartNs) / 1_000_000L).coerceAtLeast(0L)
        lastInterceptLatencyMs = latencyMs
        Log.d(TAG, "Intercepted protected app $packageName in ${latencyMs}ms")

        serviceScope.launch {
            try {
                alertCoordinator.recordChildSafetyEvent(
                    title = "Protected App Intercepted",
                    message = "Child Safety Mode intercepted launch of $packageName pending Guardian authorization.",
                    postSystemNotification = false
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun launchRestrictionOverlay(packageName: String, nowMs: Long) {
        lastOverlayPackage = packageName
        lastOverlayLaunchMs = nowMs
        accessControlManager.updateState(AccessControlState.PROTECTED_APP_DETECTED)

        val intent = Intent(applicationContext, RestrictionOverlayActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            putExtra("BLOCKED_PACKAGE_NAME", packageName)
            putExtra("INTERCEPT_START_ELAPSED_MS", nowMs)
        }
        startActivity(intent)
        accessControlManager.updateState(AccessControlState.RESTRICTION_DISPLAYED)
    }

    private fun queryLauncherPackages(): Set<String> {
        return try {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
            }
            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(intent, 0)
            }
            val dynamic = resolveInfos.mapNotNull { it.activityInfo?.packageName }.toSet()
            knownLaunchers + dynamic
        } catch (_: Exception) {
            knownLaunchers
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        isServiceConnected = false
        if (activeServiceInstance === this) {
            activeServiceInstance = null
        }
        cancelExpiryTimer()
        accessControlManager.clearAuthorization()
        if (receiverRegistered) {
            try {
                unregisterReceiver(screenOffOrShutdownReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        collectorJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }
}
