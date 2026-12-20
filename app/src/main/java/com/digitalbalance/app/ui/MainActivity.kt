package com.digitalbalance.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.navigation.compose.rememberNavController
import com.digitalbalance.app.services.analytics.AppAnalyticsTracker
import com.digitalbalance.app.services.notifications.NotificationHelper
import com.digitalbalance.app.ui.navigation.DigitalBalanceNavGraph
import com.digitalbalance.app.ui.navigation.Screen
import com.digitalbalance.app.ui.theme.DigitalBalanceTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var analyticsTracker: AppAnalyticsTracker

    private val requestNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            // App functions cleanly even if POST_NOTIFICATIONS is denied (in-app alert history persists).
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val openNotifications = intent?.getBooleanExtra(NotificationHelper.EXTRA_OPEN_NOTIFICATIONS, false) == true
        val startDest = if (openNotifications) Screen.Notifications.route else Screen.Home.route

        setContent {
            DigitalBalanceTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    val navController = rememberNavController()
                    DigitalBalanceNavGraph(
                        navController = navController,
                        startDestination = startDest,
                        analyticsTracker = analyticsTracker
                    )
                }
            }
        }
    }
}
