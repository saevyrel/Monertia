package com.monertia.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.monertia.app.AppGraph

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
        ) return
        AppGraph.init(context)
        com.monertia.app.service.CaptureHealth.ledgerReady.value = AppGraph.isReady()
        StatusService.start(context)
        ListenerRecoveryJobService.sync(context)
        CaptureListenerService.reconnectIfGranted(context)
        CaptureListenerService.flushPendingQueue(context)
        TodayWidgetProvider.refresh(context)
        RolloverScheduler.schedule(context)
    }
}
