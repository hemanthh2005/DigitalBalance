package com.digitalbalance.app.ui.screens.home

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation.NavController
import com.digitalbalance.app.data.remote.CloudSyncStatus
import com.digitalbalance.app.domain.model.RiskLevel
import com.digitalbalance.app.ui.components.AsyncAppIcon
import com.digitalbalance.app.ui.components.BottomNavBar
import com.digitalbalance.app.ui.components.DigitalBalanceTopBar
import com.digitalbalance.app.ui.components.PermissionBanner
import com.digitalbalance.app.ui.components.RiskBadge
import com.digitalbalance.app.ui.components.formatDurationHuman
import com.digitalbalance.app.ui.navigation.Screen
import com.digitalbalance.app.ui.navigation.navigateSingleTop
import com.digitalbalance.app.ui.theme.RiskHighColor
import com.digitalbalance.app.ui.theme.RiskLowColor
import com.digitalbalance.app.ui.theme.RiskModerateColor
import com.digitalbalance.app.ui.theme.StitchBorderColor
import com.digitalbalance.app.ui.theme.StitchCardSurface
import com.digitalbalance.app.ui.theme.StitchCyanTeal
import com.digitalbalance.app.ui.theme.StitchDarkBackground
import com.digitalbalance.app.ui.theme.StitchInnerSurface
import com.digitalbalance.app.ui.theme.StitchPillBg
import com.digitalbalance.app.ui.theme.TextMutedSecondary
import com.digitalbalance.app.ui.theme.TextWhitePrimary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun HomeScreen(
    navController: NavController,
    viewModel: HomeViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onScreenResumed()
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
                    title = "DigitalBalance",
                    subtitle = "Home",
                    showLogoBadge = true,
                    unreadNotificationsCount = state.unreadNotificationsCount,
                    isRefreshing = state.isRefreshing,
                    onRefreshClick = { viewModel.manualRefresh() },
                    onNotificationsClick = { navController.navigateSingleTop(Screen.Notifications.route) },
                    onProfileClick = { navController.navigateSingleTop(Screen.Profile.route) },
                    isSignedIn = state.isSignedIn
                )
            }

            if (!state.hasUsagePermission) {
                item(key = "permission_banner") {
                    PermissionBanner(
                        title = "Usage Access Needed",
                        description = "Allow usage access so DigitalBalance can summarize screen time and insights.",
                        buttonText = "Allow Access",
                        onGrantClick = {
                            context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                        }
                    )
                }
            }

            state.errorMessage?.let { errorMsg ->
                item(key = "error_banner") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = RiskHighColor.copy(alpha = 0.14f))
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = errorMsg,
                                style = MaterialTheme.typography.bodySmall,
                                color = RiskHighColor,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = { viewModel.manualRefresh() }) {
                                Text("Retry", color = StitchCyanTeal, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            if (state.isLoading) {
                item(key = "loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = StitchCyanTeal)
                    }
                }
            } else {
                // 1. Today's Wellbeing Score Card
                item(key = "wellbeing_score") {
                    val riskLevel = state.riskResult?.riskLevel ?: RiskLevel.LOW
                    val score = state.riskResult?.score ?: 100
                    val (accentColor, summaryText) = when (riskLevel) {
                        RiskLevel.LOW -> RiskLowColor to "Your daily screen habits are well balanced."
                        RiskLevel.MODERATE -> RiskModerateColor to "Moderate social or pickup activity today."
                        RiskLevel.HIGH -> RiskHighColor to "Heavy screen time or frequent pickups today."
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                        border = BorderStroke(1.dp, StitchBorderColor)
                    ) {
                        Column(modifier = Modifier.padding(18.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Today's Wellbeing",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = TextWhitePrimary
                                )
                                RiskBadge(riskLevel = riskLevel, score = score)
                            }

                            Spacer(modifier = Modifier.height(16.dp))

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Box(
                                    modifier = Modifier.size(84.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Canvas(modifier = Modifier.fillMaxSize()) {
                                        drawArc(
                                            color = StitchInnerSurface,
                                            startAngle = 0f,
                                            sweepAngle = 360f,
                                            useCenter = false,
                                            style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round)
                                        )
                                        drawArc(
                                            color = accentColor,
                                            startAngle = -90f,
                                            sweepAngle = (score.toFloat() / 100f) * 360f,
                                            useCenter = false,
                                            style = Stroke(width = 8.dp.toPx(), cap = StrokeCap.Round)
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            text = "$score",
                                            style = MaterialTheme.typography.headlineMedium.copy(fontSize = 26.sp),
                                            fontWeight = FontWeight.Bold,
                                            color = TextWhitePrimary
                                        )
                                        Text(
                                            text = "/100",
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                            color = TextMutedSecondary
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.width(16.dp))

                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = summaryText,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TextWhitePrimary
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = "Based on daily duration, app mix, and pickups",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TextMutedSecondary
                                    )
                                }
                            }
                        }
                    }
                }

                // 2. Screen Time + Pickups Row with 7-day chart
                item(key = "screen_time_and_sessions") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Card(
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                            border = BorderStroke(1.dp, StitchBorderColor)
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Default.Schedule,
                                        contentDescription = null,
                                        tint = StitchCyanTeal,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = "SCREEN TIME",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = StitchCyanTeal
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = formatDurationHuman(state.displayedScreenTimeMs),
                                    style = MaterialTheme.typography.headlineMedium.copy(fontSize = 24.sp),
                                    fontWeight = FontWeight.Bold,
                                    color = TextWhitePrimary,
                                    maxLines = 1
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = state.vsYesterdayText,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                    color = StitchCyanTeal,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Spacer(modifier = Modifier.height(10.dp))

                                val maxMs = (state.weeklySummaries.maxOfOrNull { it.totalScreenTimeMs } ?: 1L).coerceAtLeast(1L)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(28.dp),
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                    verticalAlignment = Alignment.Bottom
                                ) {
                                    state.weeklySummaries.forEach { summary ->
                                        val isSelected = summary.dateStr == state.selectedDateStr
                                        val frac = summary.totalScreenTimeMs.toFloat() / maxMs.toFloat()
                                        val barH = (frac * 26f).coerceAtLeast(4f).dp
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height(barH)
                                                .clip(RoundedCornerShape(3.dp))
                                                .background(if (isSelected) StitchCyanTeal else StitchInnerSurface)
                                                .border(
                                                    width = if (isSelected) 1.dp else 0.dp,
                                                    color = if (isSelected) Color.White.copy(alpha = 0.7f) else Color.Transparent,
                                                    shape = RoundedCornerShape(3.dp)
                                                )
                                                .clickable { viewModel.selectDate(summary.dateStr) }
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    state.weeklySummaries.forEach { summary ->
                                        val isSelected = summary.dateStr == state.selectedDateStr
                                        Text(
                                            text = if (summary.isToday) "Tod" else summary.dayLabel.take(3),
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontSize = 8.5.sp,
                                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                            ),
                                            color = if (isSelected) StitchCyanTeal else TextMutedSecondary,
                                            textAlign = TextAlign.Center,
                                            maxLines = 1,
                                            modifier = Modifier
                                                .weight(1f)
                                                .clickable { viewModel.selectDate(summary.dateStr) }
                                        )
                                    }
                                }
                            }
                        }

                        Card(
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                            border = BorderStroke(1.dp, StitchBorderColor)
                        ) {
                            Column(modifier = Modifier.padding(14.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        imageVector = Icons.Default.Sync,
                                        contentDescription = null,
                                        tint = StitchCyanTeal,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = "APP OPENS",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = StitchCyanTeal
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    text = "${state.totalSessionsCount}",
                                    style = MaterialTheme.typography.headlineMedium.copy(fontSize = 24.sp),
                                    fontWeight = FontWeight.Bold,
                                    color = TextWhitePrimary,
                                    maxLines = 1
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = "Pickups recorded",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                    color = TextMutedSecondary,
                                    maxLines = 1
                                )
                                Spacer(modifier = Modifier.height(10.dp))
                                val avgMins = state.avgPickupDurationMs / 60_000L
                                val avgSecs = (state.avgPickupDurationMs / 1000L) % 60L
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(StitchInnerSurface)
                                        .padding(horizontal = 10.dp, vertical = 8.dp)
                                ) {
                                    Column {
                                        Text(
                                            text = "Avg. per session",
                                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                            color = TextMutedSecondary
                                        )
                                        Text(
                                            text = "${avgMins}m ${avgSecs}s",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = TextWhitePrimary,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. Top 3 Most-Used Applications Card
                item(key = "top_apps") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                        border = BorderStroke(1.dp, StitchBorderColor)
                    ) {
                        Column(modifier = Modifier.padding(18.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Top 3 Applications",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = TextWhitePrimary
                                )
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { navController.navigateSingleTop(Screen.Insights.route) }
                                        .padding(horizontal = 6.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "See all",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = StitchCyanTeal
                                    )
                                    Spacer(modifier = Modifier.width(3.dp))
                                    Icon(
                                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                        contentDescription = "View insights",
                                        tint = StitchCyanTeal,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))

                            val top3 = state.displayedUsage.take(3)
                            if (top3.isEmpty()) {
                                Text(
                                    text = "No usage activity recorded for this day.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextMutedSecondary
                                )
                            } else {
                                val totalBasisMs = state.displayedScreenTimeMs.coerceAtLeast(1L)
                                top3.forEach { usage ->
                                    val sharePct = ((usage.foregroundTimeMs.toFloat() / totalBasisMs.toFloat()) * 100f).roundToInt()
                                    val fraction = (usage.foregroundTimeMs.toFloat() / totalBasisMs.toFloat()).coerceIn(0f, 1f)

                                    Column(modifier = Modifier.padding(vertical = 7.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                AsyncAppIcon(
                                                    packageName = usage.packageName,
                                                    appName = usage.appName,
                                                    modifier = Modifier
                                                        .size(38.dp)
                                                        .clip(RoundedCornerShape(10.dp))
                                                )
                                                Spacer(modifier = Modifier.width(12.dp))
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = usage.appName,
                                                        style = MaterialTheme.typography.bodyLarge,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = TextWhitePrimary,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    Text(
                                                        text = usage.category.lowercase().replaceFirstChar { it.uppercase() },
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = TextMutedSecondary,
                                                        maxLines = 1
                                                    )
                                                }
                                            }
                                            Spacer(modifier = Modifier.width(8.dp))
                                            Column(horizontalAlignment = Alignment.End) {
                                                Text(
                                                    text = formatDurationHuman(usage.foregroundTimeMs),
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    fontWeight = FontWeight.Bold,
                                                    color = TextWhitePrimary
                                                )
                                                Text(
                                                    text = "$sharePct% of total",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = StitchCyanTeal
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(6.dp))
                                        LinearProgressIndicator(
                                            progress = { fraction },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(6.dp)
                                                .clip(RoundedCornerShape(3.dp)),
                                            color = StitchCyanTeal,
                                            trackColor = StitchInnerSurface,
                                            strokeCap = StrokeCap.Round
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 4. Child Safety Mode Card
                item(key = "child_safety") {
                    val (csLabel, csBg, csFg) = when {
                        !state.isChildModeActive -> Triple("Paused", StitchInnerSurface, TextMutedSecondary)
                        !state.isAccessibilityEnabled -> Triple(
                            "Setup Needed",
                            RiskModerateColor.copy(alpha = 0.2f),
                            RiskModerateColor
                        )
                        else -> Triple("Active", StitchPillBg, StitchCyanTeal)
                    }

                    val csSubtitle = when {
                        !state.isChildModeActive -> "${state.protectedAppsCount} protected apps (Child Mode off)"
                        !state.isAccessibilityEnabled -> "Enable Accessibility Service to lock protected apps"
                        state.protectedAppsCount == 0 -> "Select apps to protect in Child Mode"
                        state.protectedAppNamesSummary.isNotBlank() ->
                            "${state.protectedAppsCount} protected (${state.protectedAppNamesSummary})"
                        else -> "${state.protectedAppsCount} protected apps"
                    }

                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                        border = BorderStroke(1.dp, StitchBorderColor)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(38.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color(0xFF162E35)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Security,
                                        contentDescription = null,
                                        tint = StitchCyanTeal,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = "Child Safety Mode",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = TextWhitePrimary
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(csBg)
                                                .padding(horizontal = 7.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                text = csLabel,
                                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                fontWeight = FontWeight.Bold,
                                                color = csFg
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = csSubtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextMutedSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Button(
                                onClick = { navController.navigateSingleTop(Screen.ChildMode.route) },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = StitchCyanTeal,
                                    contentColor = StitchDarkBackground
                                ),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                modifier = Modifier.height(36.dp)
                            ) {
                                Text("Manage", fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            }
                        }
                    }
                }

                // 5. Actionable Recommendations (1-2 items)
                val homeRecs = state.recommendations.take(2)
                if (homeRecs.isNotEmpty()) {
                    item(key = "recommendations") {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp),
                            colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                            border = BorderStroke(1.dp, StitchBorderColor)
                        ) {
                            Column(modifier = Modifier.padding(18.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            imageVector = Icons.Default.Lightbulb,
                                            contentDescription = null,
                                            tint = StitchCyanTeal,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = "Recommended Actions",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = TextWhitePrimary
                                        )
                                    }
                                    Text(
                                        text = "Insights",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = StitchCyanTeal,
                                        fontWeight = FontWeight.SemiBold,
                                        modifier = Modifier.clickable {
                                            navController.navigateSingleTop(Screen.Insights.route)
                                        }
                                    )
                                }
                                Spacer(modifier = Modifier.height(10.dp))
                                homeRecs.forEachIndexed { idx, rec ->
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(StitchInnerSurface)
                                            .padding(12.dp)
                                    ) {
                                        Column {
                                            Text(
                                                text = rec.title,
                                                style = MaterialTheme.typography.titleSmall,
                                                fontWeight = FontWeight.Bold,
                                                color = TextWhitePrimary
                                            )
                                            Spacer(modifier = Modifier.height(3.dp))
                                            Text(
                                                text = rec.suggestedAction,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = TextMutedSecondary
                                            )
                                        }
                                    }
                                    if (idx < homeRecs.lastIndex) {
                                        Spacer(modifier = Modifier.height(8.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                // 6. Real Profile / Cloud Sync Status Strip
                item(key = "cloud_sync_strip") {
                    val sync = state.syncSummary
                    val syncLine = when {
                        !state.isSignedIn -> "Local profile — Sign in to enable cloud sync"
                        sync.status == CloudSyncStatus.SYNCED && sync.lastSyncTimestampMs > 0L -> {
                            val t = SimpleDateFormat("hh:mm a", Locale.US).format(Date(sync.lastSyncTimestampMs))
                            "Cloud synced at $t"
                        }
                        sync.status == CloudSyncStatus.SYNCING -> "Syncing account data..."
                        sync.status == CloudSyncStatus.OFFLINE_QUEUED -> "Offline — ${sync.pendingCount} pending sync"
                        sync.status == CloudSyncStatus.CONFIG_REQUIRED -> "Cloud sync needs Firebase Console setup"
                        sync.status == CloudSyncStatus.ERROR -> "Cloud sync error — Tap to review"
                        else -> "Account connected — Tap to manage sync"
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { navController.navigateSingleTop(Screen.Profile.route) }
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(
                                imageVector = if (state.isSignedIn && sync.status == CloudSyncStatus.SYNCED) {
                                    Icons.Default.CloudDone
                                } else {
                                    Icons.Default.CloudOff
                                },
                                contentDescription = null,
                                tint = if (state.isSignedIn) StitchCyanTeal else TextMutedSecondary,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = syncLine,
                                style = MaterialTheme.typography.labelSmall,
                                color = TextMutedSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = if (state.isSignedIn) "Account" else "Sign in",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = StitchCyanTeal
                        )
                    }
                }
            }
        }
    }
}
