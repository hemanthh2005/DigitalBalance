package com.digitalbalance.app.ui.screens.childmode

import android.content.Intent
import android.provider.Settings
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Pin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavController
import com.digitalbalance.app.ui.components.AsyncAppIcon
import com.digitalbalance.app.ui.components.BottomNavBar
import com.digitalbalance.app.ui.components.DigitalBalanceTopBar
import com.digitalbalance.app.ui.navigation.Screen
import com.digitalbalance.app.ui.navigation.navigateSingleTop
import com.digitalbalance.app.ui.theme.DarkNavySurface
import com.digitalbalance.app.ui.theme.RiskHighColor
import com.digitalbalance.app.ui.theme.RiskModerateColor
import com.digitalbalance.app.ui.theme.StitchBorderColor
import com.digitalbalance.app.ui.theme.StitchCardSurface
import com.digitalbalance.app.ui.theme.StitchCyanTeal
import com.digitalbalance.app.ui.theme.StitchDarkBackground
import com.digitalbalance.app.ui.theme.StitchInnerSurface
import com.digitalbalance.app.ui.theme.StitchPrimaryIndigo
import com.digitalbalance.app.ui.theme.TextMutedSecondary
import com.digitalbalance.app.ui.theme.TextWhitePrimary

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChildModeScreen(
    navController: NavController,
    viewModel: ChildModeViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshRuntimeStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var newPinText by remember { mutableStateOf("") }

    val allCount = state.installedApps.size
    val protectedCount = state.installedApps.count { it.isProtected }
    val unprotectedCount = allCount - protectedCount

    val filteredList = remember(state.installedApps, state.searchQuery, state.selectedFilter) {
        state.installedApps.filter { app ->
            val matchesQuery = app.appName.contains(state.searchQuery, ignoreCase = true) ||
                app.packageName.contains(state.searchQuery, ignoreCase = true)
            val matchesTab = when (state.selectedFilter) {
                "PROTECTED" -> app.isProtected
                "UNPROTECTED" -> !app.isProtected
                else -> true
            }
            matchesQuery && matchesTab
        }
    }

    Scaffold(
        bottomBar = { BottomNavBar(navController = navController) },
        containerColor = StitchDarkBackground
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .imePadding(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "header") {
                DigitalBalanceTopBar(
                    title = "Child Mode",
                    subtitle = "App Protection & Safety",
                    showLogoBadge = true,
                    unreadNotificationsCount = state.unreadNotificationsCount,
                    onNotificationsClick = { navController.navigateSingleTop(Screen.Notifications.route) },
                    onProfileClick = { navController.navigateSingleTop(Screen.Profile.route) },
                    isSignedIn = state.isSignedIn
                )
            }

            // Protection Status Card
            item(key = "protection_status") {
                val isFullyEnforcing = state.isChildModeEnabled && state.isAccessibilityEnabled
                val (statusTitle, statusTag, statusAccent) = when {
                    !state.isChildModeEnabled -> Triple("Protection Off", "PAUSED", TextMutedSecondary)
                    !state.isAccessibilityEnabled -> Triple("Accessibility Needed", "SETUP REQUIRED", RiskHighColor)
                    !state.isAccessibilityServiceConnected -> Triple("Activating Service...", "STARTING", RiskModerateColor)
                    else -> Triple("Protection Active", "ACTIVE", StitchCyanTeal)
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (state.isChildModeEnabled && !state.isAccessibilityEnabled) {
                            RiskHighColor.copy(alpha = 0.6f)
                        } else StitchBorderColor
                    )
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(42.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(statusAccent.copy(alpha = 0.15f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Shield,
                                        contentDescription = null,
                                        tint = statusAccent,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = statusTitle,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = TextWhitePrimary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "$statusTag • $protectedCount protected apps",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = statusAccent
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            StitchSwitch(
                                checked = state.isChildModeEnabled,
                                onCheckedChange = { viewModel.toggleChildMode(it) }
                            )
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            RuntimeReadinessPill(
                                label = if (state.isAccessibilityEnabled) "Accessibility: On" else "Accessibility: Off",
                                isReady = state.isAccessibilityEnabled
                            )
                            RuntimeReadinessPill(
                                label = if (state.hasCameraPermission) "Camera: Allowed" else "Camera: Denied",
                                isReady = state.hasCameraPermission
                            )
                            RuntimeReadinessPill(
                                label = if (state.guardianPinSet) "PIN: Configured" else "PIN: Not Set",
                                isReady = state.guardianPinSet
                            )
                            val verificationReady = state.hasCameraPermission || state.guardianPinSet
                            RuntimeReadinessPill(
                                label = if (verificationReady) "Verification: Ready" else "Verification: Incomplete",
                                isReady = verificationReady
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        Text(
                            text = when {
                                !state.isAccessibilityEnabled ->
                                    "Turn on DigitalBalance in Android Accessibility Settings to protect selected apps."
                                isFullyEnforcing ->
                                    "Protected apps are actively guarded when Child Mode is on."
                                !state.isChildModeEnabled ->
                                    "Switch Child Mode on above to start protecting your selected apps."
                                else ->
                                    "Waiting for Android protection service to connect."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMutedSecondary
                        )

                        if (!state.isAccessibilityEnabled) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Button(
                                onClick = {
                                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = StitchPrimaryIndigo),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Open Accessibility Settings", fontWeight = FontWeight.Bold)
                            }
                        }

                        if (!state.hasCameraPermission) {
                            Spacer(modifier = Modifier.height(8.dp))
                            OutlinedButton(
                                onClick = {
                                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                        data = android.net.Uri.fromParts("package", context.packageName, null)
                                    }
                                    context.startActivity(intent)
                                },
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Grant Camera Permission", color = StitchCyanTeal, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }

            // Verification & Guardian PIN Card (clean user-facing wording)
            item(key = "verification_setup") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                    border = BorderStroke(1.dp, StitchBorderColor)
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            text = "Verification & Guardian PIN",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = TextWhitePrimary
                        )
                        Spacer(modifier = Modifier.height(12.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(StitchInnerSurface)
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(
                                    imageVector = Icons.Default.Face,
                                    contentDescription = null,
                                    tint = StitchCyanTeal,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = "On-Device Face Verification",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = TextWhitePrimary
                                    )
                                    Text(
                                        text = "Checks presence quickly without saving photos",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextMutedSecondary
                                    )
                                }
                            }
                            Icon(
                                imageVector = Icons.Default.CheckCircle,
                                contentDescription = null,
                                tint = if (state.hasCameraPermission) StitchCyanTeal else RiskModerateColor,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(StitchInnerSurface)
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(
                                    imageVector = Icons.Default.Pin,
                                    contentDescription = null,
                                    tint = StitchPrimaryIndigo,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = if (state.guardianPinSet) "Guardian PIN Backup (Active)" else "Guardian PIN Backup (Not Set)",
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = TextWhitePrimary
                                    )
                                    Text(
                                        text = "Used when lighting or camera checks are uncertain",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextMutedSecondary
                                    )
                                }
                            }
                            Icon(
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                tint = if (state.guardianPinSet) StitchPrimaryIndigo else RiskModerateColor,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = newPinText,
                                onValueChange = { input ->
                                    if (input.length <= 6 && input.all { it.isDigit() }) {
                                        newPinText = input
                                        if (state.pinFeedback != null) viewModel.clearPinFeedback()
                                    }
                                },
                                label = { Text("Guardian PIN (4–6 digits)") },
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                modifier = Modifier.weight(1f),
                                shape = RoundedCornerShape(12.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = StitchCyanTeal,
                                    unfocusedBorderColor = StitchBorderColor
                                )
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Button(
                                onClick = {
                                    viewModel.setGuardianPin(newPinText)
                                    if (newPinText.length >= 4) newPinText = ""
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = StitchCyanTeal,
                                    contentColor = StitchDarkBackground
                                ),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.height(54.dp)
                            ) {
                                Text("Save PIN", fontWeight = FontWeight.Bold)
                            }
                        }

                        state.pinFeedback?.let { feedback ->
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = feedback,
                                style = MaterialTheme.typography.bodySmall,
                                color = StitchCyanTeal
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(context, RestrictionOverlayActivity::class.java).apply {
                                    putExtra("BLOCKED_PACKAGE_NAME", "com.google.android.youtube")
                                }
                                context.startActivity(intent)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("Preview Lock Screen", color = TextWhitePrimary, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // Search & Filter Section
            item(key = "apps_search_filter") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Protected Applications (${filteredList.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = TextWhitePrimary
                    )

                    OutlinedTextField(
                        value = state.searchQuery,
                        onValueChange = { viewModel.updateSearchQuery(it) },
                        placeholder = { Text("Search installed apps...", color = TextMutedSecondary) },
                        leadingIcon = {
                            Icon(imageVector = Icons.Default.Search, contentDescription = null, tint = TextMutedSecondary)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        shape = RoundedCornerShape(14.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = StitchCyanTeal,
                            unfocusedBorderColor = StitchBorderColor,
                            focusedContainerColor = StitchCardSurface,
                            unfocusedContainerColor = StitchCardSurface
                        )
                    )

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        FilterChipItem(
                            label = "All",
                            count = allCount,
                            isSelected = state.selectedFilter == "ALL",
                            onClick = { viewModel.setFilter("ALL") }
                        )
                        FilterChipItem(
                            label = "Protected",
                            count = protectedCount,
                            isSelected = state.selectedFilter == "PROTECTED",
                            hasDot = true,
                            onClick = { viewModel.setFilter("PROTECTED") }
                        )
                        FilterChipItem(
                            label = "Unprotected",
                            count = unprotectedCount,
                            isSelected = state.selectedFilter == "UNPROTECTED",
                            onClick = { viewModel.setFilter("UNPROTECTED") }
                        )
                    }
                }
            }

            if (state.isLoadingApps) {
                item(key = "apps_loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = StitchCyanTeal)
                    }
                }
            } else if (filteredList.isEmpty()) {
                item(key = "apps_empty") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = StitchCardSurface)
                    ) {
                        Box(modifier = Modifier.padding(24.dp), contentAlignment = Alignment.Center) {
                            Text(
                                text = "No applications match the selected filter.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = TextMutedSecondary
                            )
                        }
                    }
                }
            } else {
                items(
                    items = filteredList,
                    key = { it.packageName },
                    contentType = { "installed_app_row" }
                ) { app ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                        border = BorderStroke(1.dp, StitchBorderColor)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                AsyncAppIcon(
                                    packageName = app.packageName,
                                    appName = app.appName,
                                    modifier = Modifier
                                        .size(44.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = app.appName,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = TextWhitePrimary,
                                            modifier = Modifier.weight(1f, fill = false),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (app.isProtected) {
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(StitchCyanTeal.copy(alpha = 0.18f))
                                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = "LOCKED",
                                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                    fontWeight = FontWeight.Bold,
                                                    color = StitchCyanTeal
                                                )
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = app.category,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TextMutedSecondary,
                                        maxLines = 1
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            StitchSwitch(
                                checked = app.isProtected,
                                onCheckedChange = { protect ->
                                    viewModel.toggleAppProtection(app.packageName, app.appName, protect)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun StitchSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val trackColor = if (checked) StitchCyanTeal else MaterialTheme.colorScheme.surfaceVariant
    val thumbOffset by animateDpAsState(targetValue = if (checked) 22.dp else 2.dp, label = "stitch_switch")

    Box(
        modifier = modifier
            .width(52.dp)
            .height(30.dp)
            .clip(CircleShape)
            .background(trackColor)
            .clickable { onCheckedChange(!checked) }
            .padding(2.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Box(
            modifier = Modifier
                .padding(start = thumbOffset)
                .size(26.dp)
                .clip(CircleShape)
                .background(if (checked) Color(0xFF0F172A) else Color(0xFF64748B)),
            contentAlignment = Alignment.Center
        ) {
            if (checked) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "Active",
                    tint = StitchCyanTeal,
                    modifier = Modifier.size(16.dp)
                )
            } else {
                Box(
                    modifier = Modifier
                        .width(8.dp)
                        .height(2.dp)
                        .background(Color(0xFF1E293B))
                )
            }
        }
    }
}

@Composable
fun FilterChipItem(
    label: String,
    count: Int,
    isSelected: Boolean,
    hasDot: Boolean = false,
    onClick: () -> Unit
) {
    val bg = if (isSelected) StitchCyanTeal else DarkNavySurface
    val textColor = if (isSelected) Color(0xFF0F172A) else TextWhitePrimary

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (hasDot) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (isSelected) Color(0xFF0F172A) else StitchCyanTeal)
                )
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold,
                color = textColor,
                maxLines = 1
            )
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(
                        if (isSelected) Color(0xFF0F172A).copy(alpha = 0.2f)
                        else Color.White.copy(alpha = 0.15f)
                    )
                    .padding(horizontal = 6.dp, vertical = 2.dp)
            ) {
                Text(
                    text = count.toString(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = textColor,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun RuntimeReadinessPill(
    label: String,
    isReady: Boolean
) {
    val bg = if (isReady) StitchCyanTeal.copy(alpha = 0.14f) else RiskModerateColor.copy(alpha = 0.16f)
    val fg = if (isReady) StitchCyanTeal else RiskModerateColor
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .padding(horizontal = 9.dp, vertical = 4.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            maxLines = 1
        )
    }
}
