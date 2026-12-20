package com.digitalbalance.app.ui.screens.reports

import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.FileDownload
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import com.digitalbalance.app.domain.model.RiskLevel
import com.digitalbalance.app.ui.components.AsyncAppIcon
import com.digitalbalance.app.ui.components.BottomNavBar
import com.digitalbalance.app.ui.components.DigitalBalanceTopBar
import com.digitalbalance.app.ui.components.RiskBadge
import com.digitalbalance.app.ui.components.formatDurationHuman
import com.digitalbalance.app.ui.navigation.Screen
import com.digitalbalance.app.ui.navigation.navigateSingleTop
import com.digitalbalance.app.ui.theme.RiskHighColor
import com.digitalbalance.app.ui.theme.StitchAccentEmerald
import com.digitalbalance.app.ui.theme.StitchBorderColor
import com.digitalbalance.app.ui.theme.StitchCardSurface
import com.digitalbalance.app.ui.theme.StitchCyanTeal
import com.digitalbalance.app.ui.theme.StitchDarkBackground
import com.digitalbalance.app.ui.theme.StitchInnerSurface
import com.digitalbalance.app.ui.theme.StitchPrimaryIndigo
import com.digitalbalance.app.ui.theme.TextMutedSecondary
import com.digitalbalance.app.ui.theme.TextWhitePrimary

@Composable
fun ReportsScreen(
    navController: NavController,
    viewModel: ReportsViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(state.statusMessage) {
        state.statusMessage?.let { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            viewModel.clearStatusMessage()
        }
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
                    title = "Reports",
                    subtitle = "Daily & Weekly Summary",
                    unreadNotificationsCount = state.unreadNotificationsCount,
                    onNotificationsClick = { navController.navigateSingleTop(Screen.Notifications.route) },
                    onProfileClick = { navController.navigateSingleTop(Screen.Profile.route) },
                    isSignedIn = state.isSignedIn
                )
            }

            // Period Mode Segmented Toggle (Daily / Weekly)
            item(key = "period_toggle") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(StitchCardSurface)
                        .padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    ReportPeriodMode.entries.forEach { mode ->
                        val selected = state.periodMode == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selected) StitchCyanTeal else Color.Transparent)
                                .clickable { viewModel.selectPeriodMode(mode) }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (mode == ReportPeriodMode.DAILY) "Daily Report" else "Weekly Report",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) StitchDarkBackground else TextMutedSecondary
                            )
                        }
                    }
                }
            }

            // Date Picker Chips in Daily Mode
            if (state.periodMode == ReportPeriodMode.DAILY && state.availableDates.isNotEmpty()) {
                item(key = "date_selector") {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(state.availableDates, key = { it.dateStr }) { option ->
                            val selected = option.dateStr == state.selectedDateStr
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(if (selected) StitchPrimaryIndigo else StitchCardSurface)
                                    .clickable { viewModel.selectDate(option.dateStr) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp)
                            ) {
                                Text(
                                    text = option.label,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (selected) Color.White else TextMutedSecondary
                                )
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
                val isWeekly = state.periodMode == ReportPeriodMode.WEEKLY
                val activeReport = if (isWeekly) state.weeklyReport else state.activeReport
                val activeUsage = if (isWeekly) state.weeklyAggregatedUsage else state.activeUsageList

                if (activeReport != null) {
                    // Summary Card
                    item(key = "summary_card") {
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
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = if (isWeekly) "7-Day Summary" else "Daily Summary",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = TextWhitePrimary
                                        )
                                        Text(
                                            text = activeReport.reportDate,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextMutedSecondary
                                        )
                                    }
                                    val level = try {
                                        RiskLevel.valueOf(activeReport.riskLevel)
                                    } catch (_: Exception) {
                                        RiskLevel.LOW
                                    }
                                    RiskBadge(riskLevel = level, score = activeReport.riskScore)
                                }

                                Spacer(modifier = Modifier.height(14.dp))

                                ReportMetricRow("Total Screen Time", formatDurationHuman(activeReport.totalScreenTimeMs))
                                ReportMetricRow("Social & Video Time", formatDurationHuman(activeReport.socialMediaTimeMs))
                                ReportMetricRow("App Launches", "${activeReport.totalSessions} opens")
                                if (!isWeekly && state.trendComparisonText.isNotBlank()) {
                                    ReportMetricRow("Trend", state.trendComparisonText)
                                } else if (isWeekly) {
                                    ReportMetricRow(
                                        "Daily Average",
                                        formatDurationHuman(activeReport.totalScreenTimeMs / 7L)
                                    )
                                }

                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "Summary Highlights",
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = TextWhitePrimary
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = activeReport.riskReasons,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextMutedSecondary
                                )

                                Spacer(modifier = Modifier.height(16.dp))
                                Button(
                                    onClick = { viewModel.downloadAndOpenPdfReport(context) },
                                    enabled = !state.isExportingPdf,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp),
                                    shape = RoundedCornerShape(12.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = StitchCyanTeal,
                                        contentColor = StitchDarkBackground
                                    )
                                ) {
                                    if (state.isExportingPdf) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            color = StitchDarkBackground,
                                            strokeWidth = 2.dp
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("Generating PDF...", fontWeight = FontWeight.Bold)
                                    } else {
                                        Icon(
                                            imageVector = Icons.Default.FileDownload,
                                            contentDescription = null,
                                            modifier = Modifier.size(19.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text("Export PDF Report", fontWeight = FontWeight.Bold)
                                    }
                                }
                            }
                        }
                    }

                    // 7-Day Bar Chart
                    if (state.weeklyTrend.isNotEmpty()) {
                        item(key = "usage_chart") {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(20.dp),
                                colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                                border = BorderStroke(1.dp, StitchBorderColor)
                            ) {
                                Column(modifier = Modifier.padding(18.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            imageVector = Icons.Default.BarChart,
                                            contentDescription = null,
                                            tint = StitchCyanTeal,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = "Past 7 Days Screen Time",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = TextWhitePrimary
                                        )
                                    }
                                    Spacer(modifier = Modifier.height(14.dp))
                                    val maxMs = (state.weeklyTrend.maxOfOrNull { it.totalScreenTimeMs } ?: 1L).coerceAtLeast(1L)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(64.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.Bottom
                                    ) {
                                        state.weeklyTrend.forEach { day ->
                                            val isSelected = isWeekly || day.dateStr == state.selectedDateStr
                                            val frac = day.totalScreenTimeMs.toFloat() / maxMs.toFloat()
                                            Box(
                                                modifier = Modifier
                                                    .weight(1f)
                                                    .height((frac * 56f).coerceAtLeast(6f).dp)
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(if (isSelected) StitchCyanTeal else StitchInnerSurface)
                                                    .clickable {
                                                        viewModel.selectPeriodMode(ReportPeriodMode.DAILY)
                                                        viewModel.selectDate(day.dateStr)
                                                    }
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        state.weeklyTrend.forEach { day ->
                                            val highlight = isWeekly && day.isToday || (!isWeekly && day.dateStr == state.selectedDateStr)
                                            Text(
                                                text = day.dayLabel,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = if (highlight) StitchCyanTeal else TextMutedSecondary,
                                                fontWeight = if (highlight) FontWeight.Bold else FontWeight.Normal,
                                                textAlign = TextAlign.Center,
                                                modifier = Modifier.weight(1f)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Category Breakdown
                    if (activeUsage.isNotEmpty()) {
                        item(key = "category_breakdown") {
                            val totalMs = activeUsage.sumOf { it.foregroundTimeMs }.coerceAtLeast(1L)
                            val catShares = activeUsage
                                .groupBy { it.category }
                                .mapValues { (_, list) -> list.sumOf { it.foregroundTimeMs }.toFloat() / totalMs.toFloat() }
                                .toList()
                                .sortedByDescending { it.second }

                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(20.dp),
                                colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                                border = BorderStroke(1.dp, StitchBorderColor)
                            ) {
                                Column(modifier = Modifier.padding(18.dp)) {
                                    Text(
                                        text = "Category Breakdown",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = TextWhitePrimary
                                    )
                                    Spacer(modifier = Modifier.height(10.dp))
                                    catShares.forEach { (cat, frac) ->
                                        val col = when (cat) {
                                            "SOCIAL" -> RiskHighColor
                                            "VIDEO" -> StitchCyanTeal
                                            "GAMING" -> StitchPrimaryIndigo
                                            else -> StitchAccentEmerald
                                        }
                                        Column(modifier = Modifier.padding(vertical = 4.dp)) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween
                                            ) {
                                                Text(
                                                    text = cat.lowercase().replaceFirstChar { it.uppercase() },
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = TextWhitePrimary
                                                )
                                                Text(
                                                    text = "${(frac * 100f).toInt()}%",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = FontWeight.Bold,
                                                    color = col
                                                )
                                            }
                                            Spacer(modifier = Modifier.height(4.dp))
                                            LinearProgressIndicator(
                                                progress = { frac.coerceIn(0f, 1f) },
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .height(6.dp)
                                                    .clip(RoundedCornerShape(3.dp)),
                                                color = col,
                                                trackColor = StitchInnerSurface,
                                                strokeCap = StrokeCap.Round
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Application Breakdown Header & Lazy Items
                    item(key = "app_list_header") {
                        Text(
                            text = if (isWeekly) "Top Apps This Week" else "Application Breakdown",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = TextWhitePrimary
                        )
                    }

                    items(
                        items = activeUsage.take(15),
                        key = { "${activeReport.reportDate}_${it.packageName}" }
                    ) { app ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(14.dp),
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
                                            .size(36.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = app.appName,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            color = TextWhitePrimary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = "${app.sessionCount} opens",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextMutedSecondary
                                        )
                                    }
                                }
                                Text(
                                    text = formatDurationHuman(app.foregroundTimeMs),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = StitchCyanTeal
                                )
                            }
                        }
                    }

                    item(key = "disclaimer_footer") {
                        Text(
                            text = "DigitalBalance summarizes local device usage habits for personal awareness and does not provide medical assessment.",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextMutedSecondary.copy(alpha = 0.75f),
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp)
                        )
                    }
                } else {
                    item(key = "no_report") {
                        Text(
                            text = "No usage report available yet for this date.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = TextMutedSecondary
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun ReportMetricRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = TextMutedSecondary,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = TextWhitePrimary,
            maxLines = 1
        )
    }
}
