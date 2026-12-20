package com.digitalbalance.app

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.digitalbalance.app.services.analytics.AppAnalyticsTracker
import com.digitalbalance.app.services.notifications.AlertScheduler
import com.digitalbalance.app.services.notifications.NotificationHelper
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class DigitalBalanceApp : Application(), Configuration.Provider {

    @Inject
    lateinit var workerFactory: HiltWorkerFactory

    @Inject
    lateinit var notificationHelper: NotificationHelper

    @Inject
    lateinit var analyticsTracker: AppAnalyticsTracker

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    override fun onCreate() {
        super.onCreate()
        notificationHelper.ensureChannelsCreated()
        AlertScheduler.scheduleAllWindows(this)
        analyticsTracker.logAppOpen()
    }
}
