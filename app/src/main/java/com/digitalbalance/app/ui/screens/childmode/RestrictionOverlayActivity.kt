package com.digitalbalance.app.ui.screens.childmode

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.digitalbalance.app.camera.UnifiedVerificationAnalyzer
import com.digitalbalance.app.camera.UnifiedVerificationListener
import com.digitalbalance.app.camera.VerificationProgress
import com.digitalbalance.app.domain.repository.ChildSafetyRepository
import com.digitalbalance.app.services.accessibility.AccessControlState
import com.digitalbalance.app.services.accessibility.AppProtectionAccessibilityService
import com.digitalbalance.app.services.notifications.AlertCoordinator
import com.digitalbalance.app.ui.theme.DigitalBalanceTheme
import com.digitalbalance.app.ui.theme.RiskHighColor
import com.digitalbalance.app.ui.theme.RiskLowColor
import com.digitalbalance.app.ui.theme.RiskModerateColor
import com.digitalbalance.app.ui.theme.StitchBorderColor
import com.digitalbalance.app.ui.theme.StitchCardSurface
import com.digitalbalance.app.ui.theme.StitchCyanTeal
import com.digitalbalance.app.ui.theme.StitchDarkBackground
import com.digitalbalance.app.ui.theme.StitchInnerSurface
import com.digitalbalance.app.ui.theme.StitchPrimaryIndigo
import com.digitalbalance.app.ui.theme.TextMutedSecondary
import com.digitalbalance.app.ui.theme.TextWhitePrimary
import dagger.hilt.android.AndroidEntryPoint
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class RestrictionOverlayActivity : ComponentActivity() {

    @Inject
    lateinit var childSafetyRepository: ChildSafetyRepository

    @Inject
    lateinit var alertCoordinator: AlertCoordinator

    private var blockedPackageState = mutableStateOf("Protected Application")
    private var blockedAppLabelState = mutableStateOf("Protected Application")
    private var verificationProgressState by mutableStateOf(
        VerificationProgress(
            accessState = AccessControlState.RESTRICTION_DISPLAYED,
            title = "Application Access Restricted",
            statusMessage = "Checking adult presence...",
            progressFraction = 0.05f,
            allowFallback = false
        )
    )
    private var isCameraActiveState by mutableStateOf(false)
    private var showPinFallbackState by mutableStateOf(false)
    private var pinInputState by mutableStateOf("")
    private var pinErrorState by mutableStateOf<String?>(null)
    private var isVerifyingPinState by mutableStateOf(false)
    private var hasHandledTerminalOutcome = false
    private var lockedAsConfirmedChildInSession = false

    @Volatile
    private var verificationSessionToken: Long = 0L

    private val cameraExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var boundImageAnalysis: ImageAnalysis? = null
    private var verificationAnalyzer: UnifiedVerificationAnalyzer? = null
    private val pinRateLimiter by lazy {
        val prefs = getSharedPreferences("db_pin_security", MODE_PRIVATE)
        com.digitalbalance.app.camera.GuardianPinRateLimiter(
            initialFailedAttempts = prefs.getInt("failed_attempts", 0),
            initialLockedUntilMs = prefs.getLong("locked_until_ms", 0L),
            onPersist = { attempts, lockedUntil ->
                prefs.edit()
                    .putInt("failed_attempts", attempts)
                    .putLong("locked_until_ms", lockedUntil)
                    .apply()
            }
        )
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startHeadlessCameraVerification(verificationSessionToken, blockedPackageState.value)
        } else {
            onCameraUnavailableOrDenied(
                expectedToken = verificationSessionToken,
                expectedPackage = blockedPackageState.value,
                permissionDenied = true,
                initFailed = false,
                message = "Camera permission unavailable. Use Guardian PIN fallback or grant camera permission."
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        updateBlockedPackage(intent.getStringExtra("BLOCKED_PACKAGE_NAME"))
        AppProtectionAccessibilityService.updateAccessState(AccessControlState.RESTRICTION_DISPLAYED)

        // Prevent bypass via Back button — return cleanly to launcher
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                returnToHomeLauncher()
            }
        })

        setContent {
            DigitalBalanceTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = StitchDarkBackground
                ) {
                    UnifiedRestrictionContent(
                        appName = blockedAppLabelState.value,
                        packageName = blockedPackageState.value,
                        progress = verificationProgressState,
                        isCameraActive = isCameraActiveState,
                        showPinFallback = showPinFallbackState,
                        pinInput = pinInputState,
                        pinError = pinErrorState,
                        isVerifyingPin = isVerifyingPinState,
                        onRetryClick = { retryVerification() },
                        onTogglePinFallback = {
                            if (!lockedAsConfirmedChildInSession) {
                                stopCameraAnalysis()
                                showPinFallbackState = !showPinFallbackState
                                pinErrorState = null
                            }
                        },
                        onPinChange = { updated ->
                            if (updated.length <= 8 && updated.all { it.isDigit() }) {
                                pinInputState = updated
                                pinErrorState = null
                            }
                        },
                        onSubmitPin = { verifyGuardianPinFallback() },
                        onExitClick = { returnToHomeLauncher() }
                    )
                }
            }
        }

        beginVerificationFlow()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val incomingPkg = intent.getStringExtra("BLOCKED_PACKAGE_NAME")
        if (!incomingPkg.isNullOrBlank() && incomingPkg != blockedPackageState.value) {
            lockedAsConfirmedChildInSession = false
            updateBlockedPackage(incomingPkg)
            stopCameraAnalysis()
            beginVerificationFlow()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        stopCameraAnalysis()
        try {
            verificationAnalyzer?.close()
        } catch (_: Exception) {
        }
        verificationAnalyzer = null
        cameraExecutor.shutdownNow()
    }

    private fun updateBlockedPackage(rawPkg: String?) {
        val pkg = rawPkg?.takeIf { it.isNotBlank() } ?: "Protected Application"
        blockedPackageState.value = pkg
        blockedAppLabelState.value = resolveAppLabel(pkg)
    }

    private fun resolveAppLabel(packageName: String): String {
        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            packageManager.getApplicationLabel(appInfo).toString()
        } catch (_: Exception) {
            packageName
        }
    }

    private fun beginVerificationFlow() {
        if (lockedAsConfirmedChildInSession) return

        verificationSessionToken++
        val sessionToken = verificationSessionToken
        val targetPackage = blockedPackageState.value

        hasHandledTerminalOutcome = false
        showPinFallbackState = false
        pinInputState = ""
        pinErrorState = null

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startHeadlessCameraVerification(sessionToken, targetPackage)
        } else {
            AppProtectionAccessibilityService.updateAccessState(AccessControlState.CAMERA_INITIALIZING)
            verificationProgressState = VerificationProgress(
                sessionToken = sessionToken,
                targetPackage = targetPackage,
                accessState = AccessControlState.CAMERA_INITIALIZING,
                title = "Application Access Restricted",
                statusMessage = "Requesting camera access for verification...",
                challengeInstruction = "Camera frames are processed in memory only.",
                progressFraction = 0.05f,
                allowFallback = true
            )
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun retryVerification() {
        // Never allow Retry to weaken a confirmed CHILD_DENIED block into a PIN fallback
        if (lockedAsConfirmedChildInSession) return
        stopCameraAnalysis()
        beginVerificationFlow()
    }

    private fun startHeadlessCameraVerification(expectedToken: Long, expectedPackage: String) {
        if (isFinishing || isDestroyed || lockedAsConfirmedChildInSession) return
        if (expectedToken != verificationSessionToken || expectedPackage != blockedPackageState.value) return

        val camStartMs = SystemClock.elapsedRealtime()
        AppProtectionAccessibilityService.updateAccessState(AccessControlState.CAMERA_INITIALIZING)
        verificationProgressState = VerificationProgress(
            sessionToken = expectedToken,
            targetPackage = expectedPackage,
            accessState = AccessControlState.CAMERA_INITIALIZING,
            title = "Application Access Restricted",
            statusMessage = "Checking authorized adult presence...",
            progressFraction = 0.08f,
            allowFallback = false
        )

        // Listener forwards each progress payload carrying its own sessionToken & targetPackage,
        // eliminating stale closure bugs across retries.
        val analyzer = verificationAnalyzer ?: UnifiedVerificationAnalyzer(
            context = applicationContext,
            listener = object : UnifiedVerificationListener {
                override fun onVerificationProgress(progress: VerificationProgress) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            handleAnalyzerProgress(progress)
                        }
                    }
                }
            }
        ).also { verificationAnalyzer = it }
        analyzer.startNewSession(expectedToken, expectedPackage)

        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener(
            {
                if (isFinishing || isDestroyed || lockedAsConfirmedChildInSession) return@addListener
                if (expectedToken != verificationSessionToken || expectedPackage != blockedPackageState.value) {
                    return@addListener
                }
                try {
                    val provider = providerFuture.get()
                    cameraProvider = provider

                    val hasFrontCamera = try {
                        provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)
                    } catch (_: Exception) {
                        false
                    }
                    if (!hasFrontCamera) {
                        onCameraUnavailableOrDenied(
                            expectedToken = expectedToken,
                            expectedPackage = expectedPackage,
                            permissionDenied = false,
                            initFailed = true,
                            message = "Front camera unavailable. Use Guardian PIN fallback."
                        )
                        return@addListener
                    }

                    val existing = boundImageAnalysis
                    if (existing != null && provider.isBound(existing)) {
                        existing.setAnalyzer(cameraExecutor, analyzer)
                        isCameraActiveState = true
                        return@addListener
                    }

                    val resolutionSelector = ResolutionSelector.Builder()
                        .setResolutionStrategy(
                            ResolutionStrategy(
                                Size(640, 480),
                                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                            )
                        )
                        .build()

                    val imageAnalysis = ImageAnalysis.Builder()
                        .setResolutionSelector(resolutionSelector)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                        .also { analysis ->
                            analysis.setAnalyzer(cameraExecutor, analyzer)
                        }

                    provider.unbindAll()
                    provider.bindToLifecycle(
                        this,
                        CameraSelector.DEFAULT_FRONT_CAMERA,
                        imageAnalysis
                    )
                    boundImageAnalysis = imageAnalysis
                    isCameraActiveState = true
                    val cameraInitMs = (SystemClock.elapsedRealtime() - camStartMs).coerceAtLeast(0L)
                    Log.d("VERIFICATION_PERF", "cameraInitMs=$cameraInitMs token=$expectedToken")
                } catch (_: Exception) {
                    onCameraUnavailableOrDenied(
                        expectedToken = expectedToken,
                        expectedPackage = expectedPackage,
                        permissionDenied = false,
                        initFailed = true,
                        message = "Camera initialization failed. Retry or use Guardian PIN fallback."
                    )
                }
            },
            ContextCompat.getMainExecutor(this)
        )
    }

    private fun handleAnalyzerProgress(progress: VerificationProgress) {
        if (hasHandledTerminalOutcome) return
        if (progress.sessionToken != verificationSessionToken ||
            progress.targetPackage != blockedPackageState.value
        ) {
            return
        }
        if (lockedAsConfirmedChildInSession) return

        verificationProgressState = progress
        AppProtectionAccessibilityService.updateAccessState(progress.accessState)

        val decision = progress.verificationResult
        when (decision?.finalDecision) {
            com.digitalbalance.app.camera.FinalAccessDecision.ALLOW_PERMITTED_FACE -> {
                hasHandledTerminalOutcome = true
                stopCameraAnalysis()
                authorizeFromPermittedFaceAndLaunch(
                    targetPackage = progress.targetPackage,
                    expectedToken = progress.sessionToken,
                    verificationResult = decision
                )
            }

            com.digitalbalance.app.camera.FinalAccessDecision.CHILD_DENIED -> {
                hasHandledTerminalOutcome = true
                lockedAsConfirmedChildInSession = true
                showPinFallbackState = false
                stopCameraAnalysis()
                val appLabel = blockedAppLabelState.value
                lifecycleScope.launch {
                    alertCoordinator.recordChildSafetyEvent(
                        title = "Child Access Blocked",
                        message = "Access to $appLabel was restricted by Child Safety Mode.",
                        postSystemNotification = true
                    )
                }
            }

            com.digitalbalance.app.camera.FinalAccessDecision.SPOOF_DENIED -> {
                hasHandledTerminalOutcome = true
                showPinFallbackState = false
                stopCameraAnalysis()
                val appLabel = blockedAppLabelState.value
                lifecycleScope.launch {
                    alertCoordinator.recordChildSafetyEvent(
                        title = "Spoof Attempt Blocked",
                        message = "Presentation attack blocked while attempting to open $appLabel.",
                        postSystemNotification = true
                    )
                }
            }

            com.digitalbalance.app.camera.FinalAccessDecision.UNCERTAIN_REQUIRE_PIN,
            com.digitalbalance.app.camera.FinalAccessDecision.SESSION_INVALID_DENY -> {
                hasHandledTerminalOutcome = true
                stopCameraAnalysis()
            }

            else -> Unit
        }
    }

    private fun onCameraUnavailableOrDenied(
        expectedToken: Long,
        expectedPackage: String,
        permissionDenied: Boolean,
        initFailed: Boolean,
        message: String
    ) {
        if (expectedToken != verificationSessionToken || expectedPackage != blockedPackageState.value) return
        if (lockedAsConfirmedChildInSession) return

        stopCameraAnalysis()
        hasHandledTerminalOutcome = true
        val decision = com.digitalbalance.app.camera.VerificationDecisionEngine.evaluateFaceVerification(
            com.digitalbalance.app.camera.FaceVerificationDecisionInput(
                facePresent = false,
                sessionIsCurrent = true,
                packageMatches = true,
                cameraPermissionDenied = permissionDenied,
                cameraInitFailed = initFailed,
                cameraOrModelError = message
            )
        )
        Log.i(
            "ACCESS_CONTROL_DIAG",
            "face=${decision.faceDetectionResult} pad=${decision.livenessResult} " +
                "ageBand=${decision.ageBand} authMethod=${decision.authorizationMethod} " +
                "decision=${decision.finalDecision} reason=${decision.reason}"
        )
        AppProtectionAccessibilityService.updateAccessState(AccessControlState.VERIFICATION_FAILED)
        verificationProgressState = VerificationProgress(
            sessionToken = expectedToken,
            targetPackage = expectedPackage,
            accessState = AccessControlState.VERIFICATION_FAILED,
            title = "Unable to Verify Presence",
            statusMessage = message,
            progressFraction = 0f,
            allowFallback = true,
            verificationResult = decision
        )
    }

    private fun verifyGuardianPinFallback() {
        val capturedToken = verificationSessionToken
        val targetPackage = blockedPackageState.value
        val currentResult = verificationProgressState.verificationResult
        val priorDecision = currentResult?.finalDecision

        // Strictly forbid PIN fallback if current launch is a confirmed child or spoof block
        if (lockedAsConfirmedChildInSession ||
            priorDecision == com.digitalbalance.app.camera.FinalAccessDecision.CHILD_DENIED ||
            priorDecision == com.digitalbalance.app.camera.FinalAccessDecision.SPOOF_DENIED
        ) {
            showPinFallbackState = false
            pinInputState = ""
            return
        }

        val lockoutSeconds = pinRateLimiter.getRemainingLockoutSeconds()
        if (lockoutSeconds > 0L) {
            pinInputState = ""
            pinErrorState = "Too many incorrect PIN attempts. Try again in ${lockoutSeconds}s."
            return
        }

        val pin = pinInputState.trim()
        if (pin.length < 4) {
            pinErrorState = "Enter at least a 4-digit Guardian PIN."
            return
        }

        isVerifyingPinState = true
        pinErrorState = null
        lifecycleScope.launch {
            val isValid = childSafetyRepository.verifyGuardianPin(pin)
            isVerifyingPinState = false
            if (isFinishing || isDestroyed || lockedAsConfirmedChildInSession) return@launch
            if (capturedToken != verificationSessionToken || targetPackage != blockedPackageState.value) {
                return@launch
            }

            if (isValid) {
                pinRateLimiter.recordSuccess()
                pinInputState = ""
                authorizeFromGuardianPinAndLaunch(
                    targetPackage = targetPackage,
                    expectedToken = capturedToken,
                    priorDecision = priorDecision,
                    lastMlResult = currentResult
                )
            } else {
                pinInputState = ""
                val waitSec = pinRateLimiter.recordFailure()
                pinErrorState = if (waitSec > 0L) {
                    "Incorrect Guardian PIN. Locked for ${waitSec}s after repeated attempts."
                } else {
                    "Incorrect or unconfigured Guardian PIN. Configure PIN in Child Mode."
                }
                Log.i(
                    "ACCESS_CONTROL_DIAG",
                    "authMethod=NONE decision=UNCERTAIN_REQUIRE_PIN reason=Incorrect Guardian PIN"
                )
            }
        }
    }

    private fun authorizeFromPermittedFaceAndLaunch(
        targetPackage: String,
        expectedToken: Long,
        verificationResult: com.digitalbalance.app.camera.VerificationResult
    ) {
        if (expectedToken != verificationSessionToken ||
            targetPackage != blockedPackageState.value ||
            lockedAsConfirmedChildInSession ||
            isFinishing ||
            isDestroyed
        ) {
            return
        }

        val session = AppProtectionAccessibilityService.authorizePackageFromPermittedFaceVerification(
            packageName = targetPackage,
            verificationResult = verificationResult,
            expectedSessionToken = expectedToken,
            currentSessionToken = verificationSessionToken
        ) ?: return

        Log.i(
            "ACCESS_CONTROL_DIAG",
            "face=${verificationResult.faceDetectionResult} pad=${verificationResult.livenessResult} " +
                "ageBand=${verificationResult.ageBand} predictedAge=${verificationResult.predictedMedianAgeYears ?: -1f} " +
                "ageConf=${verificationResult.ageConfidence} authMethod=${session.authorizationMethod} " +
                "expiresAtMs=${session.expiresAtMs} decision=${verificationResult.finalDecision} " +
                "reason=${verificationResult.reason}"
        )

        verificationProgressState = VerificationProgress(
            sessionToken = expectedToken,
            targetPackage = targetPackage,
            accessState = AccessControlState.ADULT_VERIFIED,
            title = "Verification Successful",
            statusMessage = "Access granted.",
            progressFraction = 1f,
            allowFallback = false,
            verificationResult = verificationResult.copy(authorizationExpiresAtMs = session.expiresAtMs)
        )

        launchAuthorizedPackageAndFinish(targetPackage)
    }

    private fun authorizeFromGuardianPinAndLaunch(
        targetPackage: String,
        expectedToken: Long,
        priorDecision: com.digitalbalance.app.camera.FinalAccessDecision?,
        lastMlResult: com.digitalbalance.app.camera.VerificationResult?
    ) {
        if (expectedToken != verificationSessionToken ||
            targetPackage != blockedPackageState.value ||
            lockedAsConfirmedChildInSession ||
            isFinishing ||
            isDestroyed
        ) {
            return
        }

        val decision = com.digitalbalance.app.camera.VerificationDecisionEngine.evaluateGuardianPinFallback(
            com.digitalbalance.app.camera.GuardianPinDecisionInput(
                pinVerified = true,
                rateLimited = false,
                priorDecision = priorDecision,
                sessionIsCurrent = true,
                packageMatches = true,
                lastMlResult = lastMlResult
            )
        )
        if (decision.finalDecision != com.digitalbalance.app.camera.FinalAccessDecision.ALLOW_GUARDIAN_PIN) {
            return
        }

        val session = AppProtectionAccessibilityService.authorizePackageFromGuardianPin(
            packageName = targetPackage,
            pinVerified = true,
            rateLimited = false,
            priorDecision = priorDecision
        ) ?: return

        Log.i(
            "ACCESS_CONTROL_DIAG",
            "face=${decision.faceDetectionResult} pad=${decision.livenessResult} " +
                "ageBand=${decision.ageBand} authMethod=${session.authorizationMethod} " +
                "expiresAtMs=${session.expiresAtMs} decision=${decision.finalDecision} " +
                "reason=${decision.reason}"
        )

        verificationProgressState = VerificationProgress(
            sessionToken = expectedToken,
            targetPackage = targetPackage,
            accessState = AccessControlState.ADULT_VERIFIED,
            title = "Guardian PIN Verified",
            statusMessage = "Access granted.",
            progressFraction = 1f,
            allowFallback = false,
            verificationResult = decision.copy(authorizationExpiresAtMs = session.expiresAtMs)
        )

        launchAuthorizedPackageAndFinish(targetPackage)
    }

    private fun launchAuthorizedPackageAndFinish(targetPackage: String) {
        stopCameraAnalysis()
        val launchIntent = packageManager.getLaunchIntentForPackage(targetPackage)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        if (launchIntent != null) {
            startActivity(launchIntent)
        }
        finish()
    }

    private fun stopCameraAnalysis() {
        isCameraActiveState = false
        boundImageAnalysis?.clearAnalyzer()
        boundImageAnalysis = null
        try {
            cameraProvider?.unbindAll()
        } catch (_: Exception) {
        }
    }

    private fun returnToHomeLauncher() {
        stopCameraAnalysis()
        AppProtectionAccessibilityService.updateAccessState(AccessControlState.ACCESS_REVOKED)
        val startMain = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(startMain)
        finish()
    }
}

@Composable
private fun UnifiedRestrictionContent(
    appName: String,
    packageName: String,
    progress: VerificationProgress,
    isCameraActive: Boolean,
    showPinFallback: Boolean,
    pinInput: String,
    pinError: String?,
    isVerifyingPin: Boolean,
    onRetryClick: () -> Unit,
    onTogglePinFallback: () -> Unit,
    onPinChange: (String) -> Unit,
    onSubmitPin: () -> Unit,
    onExitClick: () -> Unit
) {
    val isAdultVerified = progress.accessState == AccessControlState.ADULT_VERIFIED
    val isChildBlocked = progress.accessState == AccessControlState.CHILD_DETECTED
    val isFailed = progress.accessState == AccessControlState.VERIFICATION_FAILED

    val accentColor = when {
        isAdultVerified -> RiskLowColor
        isChildBlocked -> RiskHighColor
        isFailed -> RiskModerateColor
        else -> StitchPrimaryIndigo
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        // Privacy Indicator Pill (while camera is actively processing frames in memory)
        if (isCameraActive) {
            Surface(
                color = StitchInnerSurface,
                shape = RoundedCornerShape(999.dp),
                border = BorderStroke(1.dp, StitchCyanTeal.copy(alpha = 0.45f))
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Videocam,
                        contentDescription = null,
                        tint = StitchCyanTeal,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "On-device verification active • No video stored",
                        color = StitchCyanTeal,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            Spacer(modifier = Modifier.height(20.dp))
        }

        // Primary Lock / Result Badge
        Box(
            modifier = Modifier
                .size(88.dp)
                .clip(CircleShape)
                .background(accentColor.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isAdultVerified) Icons.Default.VerifiedUser else Icons.Default.Lock,
                contentDescription = progress.title,
                tint = accentColor,
                modifier = Modifier.size(44.dp)
            )
        }

        Spacer(modifier = Modifier.height(20.dp))

        Text(
            text = progress.title,
            color = TextWhitePrimary,
            fontSize = 23.sp,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(8.dp))

        Text(
            text = if (isChildBlocked) {
                "Child Safety Mode is active."
            } else {
                "Child Safety Mode is active for $appName."
            },
            color = TextMutedSecondary,
            fontSize = 14.sp,
            textAlign = TextAlign.Center
        )

        if (appName != packageName && packageName.isNotBlank()) {
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = packageName,
                color = TextMutedSecondary.copy(alpha = 0.7f),
                fontSize = 11.sp,
                textAlign = TextAlign.Center
            )
        }

        Spacer(modifier = Modifier.height(22.dp))

        // Unified Verification Status Card (No visible camera preview)
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
            border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = progress.statusMessage,
                    color = if (isChildBlocked) RiskHighColor else TextWhitePrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center
                )

                if (progress.challengeInstruction.isNotBlank() && !isAdultVerified && !isChildBlocked && !isFailed) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = progress.challengeInstruction,
                        color = StitchCyanTeal,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        textAlign = TextAlign.Center
                    )
                }

                if (isChildBlocked) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "Please contact your parent or guardian.",
                        color = TextMutedSecondary,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }

                if (!isFailed && !isChildBlocked) {
                    Spacer(modifier = Modifier.height(14.dp))
                    LinearProgressIndicator(
                        progress = progress.progressFraction.coerceIn(0.05f, 1f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = accentColor,
                        trackColor = StitchInnerSurface
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(20.dp))

        // Retry verification ONLY on uncertain/failed outcomes (never on confirmed CHILD block)
        if (isFailed && !isChildBlocked) {
            Button(
                onClick = onRetryClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = StitchPrimaryIndigo)
            ) {
                Icon(
                    imageVector = Icons.Default.Refresh,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Retry Verification",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        // Guardian PIN Fallback (ONLY on uncertain/camera-error outcomes; never for confirmed CHILD or SPOOF)
        if (progress.allowFallback && !isChildBlocked && !isAdultVerified) {
            TextButton(onClick = onTogglePinFallback) {
                Icon(
                    imageVector = Icons.Default.Security,
                    contentDescription = null,
                    tint = StitchCyanTeal,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = if (showPinFallback) "Hide Guardian PIN Fallback" else "Use Guardian PIN Fallback",
                    color = StitchCyanTeal,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium
                )
            }

            if (showPinFallback) {
                Spacer(modifier = Modifier.height(8.dp))
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                    border = BorderStroke(1.dp, StitchBorderColor)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Guardian PIN Fallback",
                            color = TextWhitePrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedTextField(
                            value = pinInput,
                            onValueChange = onPinChange,
                            label = { Text("Enter Guardian PIN") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                            isError = pinError != null,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = StitchCyanTeal,
                                unfocusedBorderColor = StitchBorderColor,
                                focusedTextColor = TextWhitePrimary,
                                unfocusedTextColor = TextWhitePrimary
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (pinError != null) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = pinError,
                                color = RiskHighColor,
                                fontSize = 12.sp
                            )
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = onSubmitPin,
                            enabled = !isVerifyingPin && pinInput.length >= 4,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(46.dp),
                            shape = RoundedCornerShape(10.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = StitchCyanTeal)
                        ) {
                            Text(
                                text = if (isVerifyingPin) "Verifying..." else "Authorize with Guardian PIN",
                                color = Color(0xFF042F2E),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }

        if (!isAdultVerified) {
            OutlinedButton(
                onClick = onExitClick,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(12.dp),
                border = BorderStroke(1.dp, StitchBorderColor)
            ) {
                Text(
                    text = "Close App & Return Home",
                    color = TextWhitePrimary,
                    fontSize = 15.sp
                )
            }
        }
    }
}
