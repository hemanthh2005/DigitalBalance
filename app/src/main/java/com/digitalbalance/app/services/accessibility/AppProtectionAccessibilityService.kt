package com.digitalbalance.app.services.accessibility

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import com.digitalbalance.app.domain.repository.ChildSafetyRepository
import com.digitalbalance.app.services.notifications.AlertCoordinator
import com.digitalbalance.app.ui.screens.childmode.RestrictionOverlayActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class AppProtectionAccessibilityService : AccessibilityService() {

    @Inject
    lateinit var childSafetyRepository: ChildSafetyRepository

    @Inject
    lateinit var alertCoordinator: AlertCoordinator

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val knownLaunchers = setOf(
        "com.google.android.apps.nexuslauncher",
        "com.sec.android.app.launcher",
        "com.miui.home",
        "com.oppo.launcher",
        "com.vivo.launcher",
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

    companion object {
        val accessControlManager = AccessControlManager()

        fun authorizePackageTemporarily(packageName: String, @Suppress("UNUSED_PARAMETER") durationMinutes: Int = 1) {
            accessControlManager.authorizePackageTemporarily(packageName)
        }

        fun clearAuthorization() {
            accessControlManager.clearAuthorization()
        }

        fun updateAccessState(state: AccessControlState) {
            accessControlManager.updateState(state)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Fail closed on service/process restart: never retain stale authorization
        accessControlManager.clearAuthorization()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return
        }

        val packageName = event.packageName?.toString() ?: return
        val launchers = getLauncherPackages()
        val isTransient = transientSystemPackages.contains(packageName) || packageName.contains("inputmethod")

        val decision = accessControlManager.onWindowStateChanged(
            packageName = packageName,
            selfPackage = applicationContext.packageName,
            launcherPackages = launchers,
            isTransientSystemUi = isTransient
        )

        if (decision != ForegroundDecision.EVALUATE_PROTECTION) {
            return
        }

        serviceScope.launch(Dispatchers.IO) {
            val isProtected = childSafetyRepository.isAppProtected(packageName)
            if (isProtected) {
                accessControlManager.updateState(AccessControlState.PROTECTED_APP_DETECTED)
                val intent = Intent(applicationContext, RestrictionOverlayActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                    putExtra("BLOCKED_PACKAGE_NAME", packageName)
                }
                startActivity(intent)
                accessControlManager.updateState(AccessControlState.RESTRICTION_DISPLAYED)
                try {
                    alertCoordinator.recordChildSafetyEvent(
                        title = "Protected App Intercepted",
                        message = "Child Safety Mode intercepted launch of $packageName pending verification.",
                        postSystemNotification = false
                    )
                } catch (_: Exception) {}
            }
        }
    }

    private fun getLauncherPackages(): Set<String> {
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
        return knownLaunchers + dynamic
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        accessControlManager.clearAuthorization()
        super.onDestroy()
    }
}
