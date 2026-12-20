package com.monertia.app.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.monertia.app.AppGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.ZoneId
import java.time.ZonedDateTime

/** 每天 00:01 触发一次日切刷新（不依赖 WorkManager，减少 M1 依赖）。 */
class RolloverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        AppGraph.init(context)
        val repo = AppGraph.repoOrNull()
        if (repo == null) {
            RolloverScheduler.schedule(context)
            return
        }
        StatusService.start(context)
        TodayWidgetProvider.refresh(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                repo.refresh()
            } finally {
                pending.finish()
            }
        }
        RolloverScheduler.schedule(context)
    }
}

object RolloverScheduler {
    private const val REQUEST = 7101

    fun schedule(context: Context) {
        val alarmManager = context.getSystemService(AlarmManager::class.java) ?: return
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        var next = now.toLocalDate().plusDays(1).atTime(0, 1).atZone(zone)
        if (next.toInstant().toEpochMilli() <= System.currentTimeMillis()) {
            next = next.plusDays(1)
        }
        val delay = next.toInstant().toEpochMilli() - System.currentTimeMillis()
        val pi = PendingIntent.getBroadcast(
            context, REQUEST, Intent(context, RolloverReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + delay,
                pi
            )
        }
    }
}
