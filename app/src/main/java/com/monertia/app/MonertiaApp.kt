package com.monertia.app

import android.app.Application
import com.monertia.app.ui.m5.theme.M5Prefs
import com.monertia.app.service.NotificationCenter
import com.monertia.app.service.RolloverScheduler
import com.monertia.app.service.StatusService

class MonertiaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        M5Prefs.init(this)
        M5Prefs.syncLaunchMode(this)
        AppGraph.init(this)
        NotificationCenter.ensureChannels(this)
        RolloverScheduler.schedule(this)
        com.monertia.app.service.BudgetUpdates(this).start()
        StatusService.start(this)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        runCatching { NotificationCenter.refreshAll(this) }
    }
}
