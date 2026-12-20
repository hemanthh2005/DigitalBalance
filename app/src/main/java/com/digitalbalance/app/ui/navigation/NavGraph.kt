package com.digitalbalance.app.ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.navigation.NavController
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import com.digitalbalance.app.services.analytics.AppAnalyticsTracker
import com.digitalbalance.app.ui.screens.auth.LoginScreen
import com.digitalbalance.app.ui.screens.auth.SignUpScreen
import com.digitalbalance.app.ui.screens.childmode.ChildModeScreen
import com.digitalbalance.app.ui.screens.home.HomeScreen
import com.digitalbalance.app.ui.screens.insights.InsightsScreen
import com.digitalbalance.app.ui.screens.notifications.NotificationsScreen
import com.digitalbalance.app.ui.screens.profile.ProfileScreen
import com.digitalbalance.app.ui.screens.reports.ReportsScreen
import com.digitalbalance.app.ui.screens.settings.SettingsScreen
import com.digitalbalance.app.ui.screens.verification.AdultVerificationScreen

@Composable
fun DigitalBalanceNavGraph(
    navController: NavHostController,
    startDestination: String = Screen.Home.route,
    analyticsTracker: AppAnalyticsTracker? = null
) {
    DisposableEffect(navController, analyticsTracker) {
        val listener = NavController.OnDestinationChangedListener { _, destination, _ ->
            destination.route?.let { route ->
                analyticsTracker?.logScreenView(route)
            }
        }
        navController.addOnDestinationChangedListener(listener)
        onDispose {
            navController.removeOnDestinationChangedListener(listener)
        }
    }

    NavHost(
        navController = navController,
        startDestination = startDestination
    ) {
        composable(Screen.Login.route) {
            LoginScreen(navController = navController)
        }
        composable(Screen.SignUp.route) {
            SignUpScreen(navController = navController)
        }
        composable(Screen.Profile.route) {
            ProfileScreen(navController = navController)
        }
        composable(Screen.Home.route) {
            HomeScreen(navController = navController)
        }
        composable(Screen.Insights.route) {
            InsightsScreen(navController = navController)
        }
        composable(Screen.ChildMode.route) {
            ChildModeScreen(navController = navController)
        }
        composable(Screen.Reports.route) {
            ReportsScreen(navController = navController)
        }
        composable(Screen.Settings.route) {
            SettingsScreen(navController = navController)
        }
        composable(Screen.AdultVerification.route) {
            AdultVerificationScreen(navController = navController)
        }
        composable(Screen.Notifications.route) {
            NotificationsScreen(navController = navController)
        }
    }
}
