package com.digitalbalance.app.ui.screens.insights

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.navigation.NavController
import com.digitalbalance.app.data.local.entity.AppUsageEntity
import com.digitalbalance.app.ui.components.AsyncAppIcon
import com.digitalbalance.app.ui.components.BottomNavBar
import com.digitalbalance.app.ui.components.DigitalBalanceTopBar
import com.digitalbalance.app.ui.components.RiskBadge
import com.digitalbalance.app.ui.components.formatDurationHuman
import com.digitalbalance.app.ui.navigation.Screen
import com.digitalbalance.app.ui.navigation.navigateSingleTop
import com.digitalbalance.app.ui.theme.RiskHighColor
import com.digitalbalance.app.ui.theme.RiskLowColor
import com.digitalbalance.app.ui.theme.RiskModerateColor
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
fun InsightsScreen(
    navController: NavController,
    viewModel: InsightsViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsState()
    var showScoreDetails by remember { mutableStateOf(false) }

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
                    title = "Insights",
                    subtitle = "Patterns & Recommendations",
                    unreadNotificationsCount = state.unreadNotificationsCount,
                    isRefreshing = state.isRefreshing,
                    onRefreshClick = { viewModel.refreshInsights() },
                    onNotificationsClick = { navController.navigateSingleTop(Screen.Notifications.route) },
                    onProfileClick = { navController.navigateSingleTop(Screen.Profile.route) },
                    isSignedIn = state.isSignedIn
                )
            }

            state.errorMessage?.let { errorMsg ->
                item(key = "error") {
                    Text(
                        text = errorMsg,
                        style = MaterialTheme.typography.bodySmall,
                        color = RiskHighColor
                    )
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
                val risk = state.riskResult
                if (risk != null) {
                    item(key = "wellbeing_factors") {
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
                                        text = "Overall Wellbeing",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = TextWhitePrimary,
                                        modifier = Modifier.weight(1f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    RiskBadge(riskLevel = risk.riskLevel, score = risk.score)
                                }

                                Spacer(modifier = Modifier.height(16.dp))

                                BehavioralFactorRow(
                                    title = "High daily screen time",
                                    healthyTitle = "Balanced daily screen time",
                                    valueText = formatDurationHuman(risk.totalScreenTimeMs),
                                    ratio = risk.screenTimePenalty.toFloat() / 40f,
                                    isElevated = risk.screenTimePenalty > 0
                                )

                                Spacer(modifier = Modifier.height(12.dp))

                                BehavioralFactorRow(
                                    title = "Heavy social & video usage",
                                    healthyTitle = "Balanced app mix",
                                    valueText = "${risk.highRiskPercentage.toInt()}% of time",
                                    ratio = risk.categorySharePenalty.toFloat() / 30f,
                                    isElevated = risk.categorySharePenalty > 0
                                )

                                Spacer(modifier = Modifier.height(12.dp))

                                BehavioralFactorRow(
                                    title = "Frequent app pickups",
                                    healthyTitle = "Steady session pacing",
                                    valueText = "${risk.totalSessions} opens today",
                                    ratio = risk.frequencyPenalty.toFloat() / 30f,
                                    isElevated = risk.frequencyPenalty > 0
                                )

                                Spacer(modifier = Modifier.height(12.dp))
                                HorizontalDivider(color = StitchBorderColor)

                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { showScoreDetails = !showScoreDetails }
                                        .padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "Score breakdown details",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = StitchCyanTeal
                                    )
                                    Icon(
                                        imageVector = if (showScoreDetails) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                        contentDescription = "Toggle details",
                                        tint = StitchCyanTeal,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }

                                AnimatedVisibility(visible = showScoreDetails) {
                                    Column(modifier = Modifier.padding(top = 10.dp)) {
                                        Text(
                                            text = "• Screen time factor: -${risk.screenTimePenalty} / -40 pts",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TextMutedSecondary
                                        )
                                        Text(
                                            text = "• Social/video/gaming share factor: -${risk.categorySharePenalty} / -30 pts",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TextMutedSecondary
                                        )
                                        Text(
                                            text = "• App open frequency factor: -${risk.frequencyPenalty} / -30 pts",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TextMutedSecondary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (state.weeklyTrend.isNotEmpty()) {
                    item(key = "weekly_trend") {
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
                                        text = "7-Day Usage Trend",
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
                                        val frac = day.totalScreenTimeMs.toFloat() / maxMs.toFloat()
                                        Box(
                                            modifier = Modifier
                                                .weight(1f)
                                                .height((frac * 56f).coerceAtLeast(6f).dp)
                                                .clip(RoundedCornerShape(4.dp))
                                                .background(if (day.isToday) StitchCyanTeal else StitchPrimaryIndigo.copy(alpha = 0.6f))
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    state.weeklyTrend.forEach { day ->
                                        Text(
                                            text = day.dayLabel,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (day.isToday) StitchCyanTeal else TextMutedSecondary,
                                            fontWeight = if (day.isToday) FontWeight.Bold else FontWeight.Normal,
                                            textAlign = TextAlign.Center,
                                            modifier = Modifier.weight(1f)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "category_distribution") {
                    CategoryDistributionCard(usageList = state.usageList)
                }

                item(key = "recommendations") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
                        border = BorderStroke(1.dp, StitchBorderColor)
                    ) {
                        Column(modifier = Modifier.padding(18.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Default.Lightbulb,
                                    contentDescription = null,
                                    tint = StitchCyanTeal,
                                    modifier = Modifier.size(20.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Prioritized Recommendations",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = TextWhitePrimary
                                )
                            }
                            Spacer(modifier = Modifier.height(12.dp))

                            if (state.recommendations.isEmpty()) {
                                Text(
                                    text = "Recommendations will appear once daily usage data is recorded.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextMutedSecondary
                                )
                            } else {
                                state.recommendations.take(5).forEachIndexed { idx, rec ->
                                    val priorityColor = when (rec.priority) {
                                        "HIGH" -> RiskHighColor
                                        "MEDIUM" -> RiskModerateColor
                                        else -> StitchAccentEmerald
                                    }
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(StitchInnerSurface)
                                            .clickable { viewModel.onRecommendationExpanded(rec.category) }
                                            .padding(12.dp)
                                    ) {
                                        Column {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = rec.title,
                                                    style = MaterialTheme.typography.titleSmall,
                                                    fontWeight = FontWeight.Bold,
                                                    color = TextWhitePrimary,
                                                    modifier = Modifier.weight(1f)
                                                )
                                                Spacer(modifier = Modifier.width(8.dp))
                                                Box(
                                                    modifier = Modifier
                                                        .clip(RoundedCornerShape(6.dp))
                                                        .background(priorityColor.copy(alpha = 0.16f))
                                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                                ) {
                                                    Text(
                                                        text = rec.priority,
                                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                                        fontWeight = FontWeight.Bold,
                                                        color = priorityColor
                                                    )
                                                }
                                            }
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Text(
                                                text = rec.explanation,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = TextWhitePrimary.copy(alpha = 0.9f)
                                            )
                                            Spacer(modifier = Modifier.height(6.dp))
                                            Text(
                                                text = rec.suggestedAction,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = StitchCyanTeal
                                            )
                                        }
                                    }
                                    if (idx < minOf(state.recommendations.size, 5) - 1) {
                                        Spacer(modifier = Modifier.height(10.dp))
                                    }
                                }
                            }
                        }
                    }
                }

                item(key = "app_breakdown_header") {
                    Text(
                        text = "Today's App Breakdown (${state.usageList.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = TextWhitePrimary,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                if (state.usageList.isEmpty()) {
                    item(key = "app_breakdown_empty") {
                        Text(
                            text = "No application usage tracked for today yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextMutedSecondary
                        )
                    }
                } else {
                    items(
                        items = state.usageList,
                        key = { it.packageName },
                        contentType = { "tracked_app_row" }
                    ) { usage ->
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
                                            text = "${usage.category.lowercase().replaceFirstChar { it.uppercase() }} • ${usage.sessionCount} opens",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextMutedSecondary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = formatDurationHuman(usage.foregroundTimeMs),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = StitchCyanTeal,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BehavioralFactorRow(
    title: String,
    healthyTitle: String,
    valueText: String,
    ratio: Float,
    isElevated: Boolean
) {
    val barColor = when {
        ratio >= 0.6f -> RiskHighColor
        ratio >= 0.25f -> RiskModerateColor
        else -> RiskLowColor
    }
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = if (isElevated) title else healthyTitle,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = TextWhitePrimary,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = valueText,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Bold,
                color = barColor,
                maxLines = 1
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        LinearProgressIndicator(
            progress = { ratio.coerceIn(0.06f, 1f) },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
            color = barColor,
            trackColor = StitchInnerSurface,
            strokeCap = StrokeCap.Round
        )
    }
}

@Composable
private fun CategoryDistributionCard(usageList: List<AppUsageEntity>) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = StitchCardSurface),
        border = BorderStroke(1.dp, StitchBorderColor)
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Category,
                    contentDescription = null,
                    tint = StitchCyanTeal,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Usage by Category",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = TextWhitePrimary
                )
            }
            Spacer(modifier = Modifier.height(12.dp))

            val totalMs = usageList.sumOf { it.foregroundTimeMs }
            if (totalMs <= 0L) {
                Text(
                    text = "No category usage available for today.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMutedSecondary
                )
            } else {
                val shares = usageList
                    .groupBy { it.category }
                    .mapValues { (_, apps) -> apps.sumOf { it.foregroundTimeMs }.toFloat() / totalMs.toFloat() }
                    .toList()
                    .sortedByDescending { it.second }

                shares.forEach { (catName, fraction) ->
                    val pct = (fraction * 100f).toInt()
                    val catColor = when (catName) {
                        "SOCIAL" -> RiskHighColor
                        "VIDEO" -> StitchCyanTeal
                        "GAMING" -> StitchPrimaryIndigo
                        else -> StitchAccentEmerald
                    }
                    Column(modifier = Modifier.padding(vertical = 5.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = catName.lowercase().replaceFirstChar { it.uppercase() },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = TextWhitePrimary
                            )
                            Text(
                                text = "$pct%",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                color = catColor
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        LinearProgressIndicator(
                            progress = { fraction.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(7.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = catColor,
                            trackColor = StitchInnerSurface,
                            strokeCap = StrokeCap.Round
                        )
                    }
                }
            }
        }
    }
}
