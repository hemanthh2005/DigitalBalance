package com.digitalbalance.app.ui.screens.settings

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavController
import com.digitalbalance.app.data.remote.CloudSyncStatus
import com.digitalbalance.app.domain.model.EvaluationWindow
import com.digitalbalance.app.ui.components.BottomNavBar
import com.digitalbalance.app.ui.components.DigitalBalanceTopBar
import com.digitalbalance.app.ui.navigation.Screen
import com.digitalbalance.app.ui.navigation.navigateSingleTop
import com.digitalbalance.app.ui.theme.RiskHighColor
import com.digitalbalance.app.ui.theme.StitchAccentEmerald
import com.digitalbalance.app.ui.theme.StitchBorderColor
import com.digitalbalance.app.ui.theme.StitchCardSurface
import com.digitalbalance.app.ui.theme.StitchCyanTeal
import com.digitalbalance.app.ui.theme.StitchDarkBackground
import com.digitalbalance.app.ui.theme.StitchPrimaryIndigo
import com.digitalbalance.app.ui.theme.TextMutedSecondary
import com.digitalbalance.app.ui.theme.TextWhitePrimary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsScreen(
    navController: NavController,
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshPermissionsAndSchedule()
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshPermissionsAndSchedule()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        bottomBar = { BottomNavBar(navController = navController) },
        containerColor = StitchDarkBackground
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            item(key = "header") {
                DigitalBalanceTopBar(
                    title = "Settings",
                    subtitle = "Account, Privacy & Permissions",
                    unreadNotificationsCount = state.unreadNotificationsCount,
                    onNotificationsClick = { navController.navigateSingleTop(Screen.Notifications.route) },
                    onProfileClick = { navController.navigateSingleTop(Screen.Profile.route) },
                    isSignedIn = state.currentUser != null
                )
            }

            // 1. Account Section
            item(key = "account_section") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                    border = BorderStroke(1.dp, StitchBorderColor)
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            text = "Account",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = StitchCyanTeal
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        val user = state.currentUser
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { navController.navigateSingleTop(Screen.Profile.route) }
                        ) {
                            Icon(
                                imageVector = Icons.Default.Person,
                                contentDescription = "Profile",
                                tint = if (user != null) StitchCyanTeal else TextMutedSecondary,
                                modifier = Modifier.size(28.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = user?.displayName?.ifBlank { user.email.substringBefore("@") } ?: "Local Profile",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = TextWhitePrimary
                                )
                                Text(
                                    text = user?.email ?: "Local profile — Sign in to enable cloud synchronization.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextMutedSecondary
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        if (user == null) {
                            Button(
                                onClick = { navController.navigateSingleTop(Screen.Login.route) },
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = StitchCyanTeal,
                                    contentColor = StitchDarkBackground
                                ),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text("Sign In or Create Account", fontWeight = FontWeight.Bold)
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                OutlinedButton(
                                    onClick = { navController.navigateSingleTop(Screen.Profile.route) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text("Manage Profile", color = StitchCyanTeal, fontWeight = FontWeight.SemiBold)
                                }
                                OutlinedButton(
                                    onClick = { viewModel.logout() },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(10.dp)
                                ) {
                                    Text("Sign Out", color = RiskHighColor, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }

            // 2. Cloud Synchronization Section
            item(key = "cloud_sync_section") {
                val sync = state.syncSummary
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                    border = BorderStroke(1.dp, StitchBorderColor)
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            text = "Cloud Synchronization",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = StitchCyanTeal
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(
                                    imageVector = Icons.Default.CloudSync,
                                    contentDescription = null,
                                    tint = StitchCyanTeal,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = "Automatic Cloud Backup",
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = TextWhitePrimary
                                    )
                                    val statusText = when {
                                        state.currentUser == null -> "Sign in to back up summaries and reports"
                                        sync.status == CloudSyncStatus.SYNCED && sync.lastSyncTimestampMs > 0L -> {
                                            val t = SimpleDateFormat("MMM d, hh:mm a", Locale.US).format(Date(sync.lastSyncTimestampMs))
                                            "Last synced $t"
                                        }
                                        sync.status == CloudSyncStatus.OFFLINE_QUEUED -> "Offline — ${sync.pendingCount} pending"
                                        sync.status == CloudSyncStatus.CONFIG_REQUIRED -> "Firebase Console setup needed"
                                        sync.status == CloudSyncStatus.SYNCING -> "Syncing now..."
                                        sync.status == CloudSyncStatus.ERROR -> "Sync paused due to error"
                                        else -> "Ready to sync"
                                    }
                                    Text(
                                        text = statusText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextMutedSecondary
                                    )
                                }
                            }
                            Switch(
                                checked = state.syncEnabled,
                                onCheckedChange = { viewModel.setAutoSyncEnabled(it) },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = TextWhitePrimary,
                                    checkedTrackColor = StitchCyanTeal
                                )
                            )
                        }

                        state.syncActionMessage?.let { msg ->
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = StitchCyanTeal
                            )
                        }

                        if (state.currentUser != null) {
                            Spacer(modifier = Modifier.height(10.dp))
                            OutlinedButton(
                                onClick = { viewModel.syncNow() },
                                enabled = sync.status != CloudSyncStatus.SYNCING,
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Text(
                                    text = if (sync.status == CloudSyncStatus.SYNCING) "Syncing..." else "Sync Now",
                                    color = StitchCyanTeal,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                    }
                }
            }

            // 3. Notifications Section
            item(key = "notifications_section") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                    border = BorderStroke(1.dp, StitchBorderColor)
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            text = "Notifications",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = StitchCyanTeal
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(
                                    imageVector = Icons.Default.Notifications,
                                    contentDescription = null,
                                    tint = StitchCyanTeal,
                                    modifier = Modifier.size(22.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = "Wellbeing Alerts",
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.SemiBold,
                                        color = TextWhitePrimary
                                    )
                                    Text(
                                        text = "Scheduled morning, afternoon & evening check-ins",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextMutedSecondary
                                    )
                                }
                            }
                            Switch(
                                checked = state.notificationsEnabled,
                                onCheckedChange = { viewModel.setNotificationsEnabled(it) },
                                colors = SwitchDefaults.colors(
                                    checkedThumbColor = TextWhitePrimary,
                                    checkedTrackColor = StitchCyanTeal
                                )
                            )
                        }

                        Spacer(modifier = Modifier.height(12.dp))
                        Text(
                            text = "Daily Screen-Time Goal: ${state.dailyGoalMinutes / 60}h ${state.dailyGoalMinutes % 60}m",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = TextWhitePrimary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(120, 180, 240, 300).forEach { goalMins ->
                                FilterChip(
                                    selected = state.dailyGoalMinutes == goalMins,
                                    onClick = { viewModel.setDailyGoalMinutes(goalMins) },
                                    label = { Text("${goalMins / 60}h") },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = StitchPrimaryIndigo,
                                        selectedLabelColor = TextWhitePrimary
                                    )
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(10.dp))
                        HorizontalDivider(color = StitchBorderColor)
                        Spacer(modifier = Modifier.height(8.dp))

                        ScheduleHourRow("Morning Check-In", state.scheduleConfig.morningHour, 5, 11) {
                            viewModel.updateWindowHour(EvaluationWindow.MORNING, it)
                        }
                        ScheduleHourRow("Afternoon Check-In", state.scheduleConfig.afternoonHour, 12, 17) {
                            viewModel.updateWindowHour(EvaluationWindow.AFTERNOON, it)
                        }
                        ScheduleHourRow("Evening Check-In", state.scheduleConfig.eveningHour, 18, 23) {
                            viewModel.updateWindowHour(EvaluationWindow.EVENING, it)
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { navController.navigateSingleTop(Screen.Notifications.route) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("View Alert History", color = TextWhitePrimary, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // 4. Permissions Section
            item(key = "permissions_section") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                    border = BorderStroke(1.dp, StitchBorderColor)
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            text = "Permissions",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = StitchCyanTeal
                        )
                        Spacer(modifier = Modifier.height(10.dp))

                        PermissionItemRow(
                            title = "Usage Access",
                            description = "Allows screen-time and app usage summaries",
                            isGranted = state.hasUsagePermission,
                            onClick = { context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                        )
                        HorizontalDivider(color = StitchBorderColor)
                        PermissionItemRow(
                            title = "Accessibility Service",
                            description = "Detects protected apps when Child Mode is active",
                            isGranted = state.hasAccessibilityPermission,
                            onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                        )
                        HorizontalDivider(color = StitchBorderColor)
                        PermissionItemRow(
                            title = "Camera",
                            description = "Used for on-device face verification in Child Mode",
                            isGranted = state.hasCameraPermission,
                            onClick = {
                                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = android.net.Uri.fromParts("package", context.packageName, null)
                                }
                                context.startActivity(intent)
                            }
                        )
                        HorizontalDivider(color = StitchBorderColor)
                        PermissionItemRow(
                            title = "Notifications",
                            description = "Delivers scheduled daily wellbeing reminders",
                            isGranted = state.hasNotificationPermission,
                            onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !state.hasNotificationPermission) {
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                } else {
                                    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    }
                                    context.startActivity(intent)
                                }
                            }
                        )
                    }
                }
            }

            // 5. Privacy and Data Section
            item(key = "privacy_section") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                    border = BorderStroke(1.dp, StitchBorderColor)
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            text = "Privacy and Data",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = StitchCyanTeal
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                tint = StitchCyanTeal,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "On-Device Safety First",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = TextWhitePrimary
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "• Camera verification runs completely on your device; no photos or video frames are saved or uploaded.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMutedSecondary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "• Your Guardian PIN stays hashed locally on this device and is never sent to the cloud.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMutedSecondary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "• When signed in, only your usage summaries, reports, recommendations, and preferences sync to your private account.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMutedSecondary
                        )
                    }
                }
            }

            // 6. About DigitalBalance Section
            item(key = "about_section") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                    border = BorderStroke(1.dp, StitchBorderColor)
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Default.Info,
                                contentDescription = null,
                                tint = StitchCyanTeal,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "About DigitalBalance",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = TextWhitePrimary
                            )
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "DigitalBalance v1.0.0 — Screen-time insights, PDF reporting, child app protection, and optional cloud backup for families.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextWhitePrimary
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "DigitalBalance is an informational wellbeing and family-control assistant; it is not a medical tool and visual age checks are supplemented by your Guardian PIN.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMutedSecondary
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ScheduleHourRow(
    label: String,
    hour: Int,
    minHour: Int,
    maxHour: Int,
    onAdjust: (Int) -> Unit
) {
    val displayTime = String.format("%02d:00", hour)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium, color = TextWhitePrimary)
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { if (hour > minHour) onAdjust(hour - 1) },
                enabled = hour > minHour,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(imageVector = Icons.Default.Remove, contentDescription = "Decrease hour", tint = TextWhitePrimary)
            }
            Text(
                text = displayTime,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = StitchCyanTeal,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
            IconButton(
                onClick = { if (hour < maxHour) onAdjust(hour + 1) },
                enabled = hour < maxHour,
                modifier = Modifier.size(32.dp)
            ) {
                Icon(imageVector = Icons.Default.Add, contentDescription = "Increase hour", tint = TextWhitePrimary)
            }
        }
    }
}

@Composable
fun PermissionItemRow(
    title: String,
    description: String,
    isGranted: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = TextWhitePrimary
            )
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = TextMutedSecondary
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Button(
            onClick = onClick,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isGranted) StitchAccentEmerald.copy(alpha = 0.2f) else RiskHighColor.copy(alpha = 0.2f)
            ),
            shape = RoundedCornerShape(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = if (isGranted) Icons.Default.CheckCircle else Icons.Default.Warning,
                    contentDescription = "Status",
                    tint = if (isGranted) StitchAccentEmerald else RiskHighColor,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = if (isGranted) "Allowed" else "Configure",
                    color = if (isGranted) StitchAccentEmerald else RiskHighColor,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1
                )
            }
        }
    }
}
