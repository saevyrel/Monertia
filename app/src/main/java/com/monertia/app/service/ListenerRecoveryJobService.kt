package com.monertia.app.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.monertia.app.AppGraph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 低频后台监听健康守护（仅在用户开启自动记账且拥有通知使用权时运行）。
 * 15 分钟周期触发一次，配合前台 StatusService 的 60 秒守护，避免高频 requestRebind 循环。
 */
class ListenerRecoveryJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = applicationContext
        job?.cancel()
        job = scope.launch {
            try {
                AppGraph.init(app)
                CaptureHealth.ledgerReady.value = AppGraph.isReady()
                val shouldRun = ListenerStatus.isEnabled(app) && CaptureListenerService.autoCaptureEnabled(app)
                if (!shouldRun) {
                    CaptureListenerService.stopRecovery()
                    cancel(app)
                } else {
                    CaptureListenerService.verifyAndRecover(app)
                    if (AppGraph.isReady()) {
                        CaptureListenerService.flushPendingQueue(app)
                    }
                }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        job?.cancel()
        job = null
        return false
    }

    companion object {
        const val JOB_ID = 5201
        private const val PERIOD_MS = 15L * 60_000L

        fun sync(context: Context) {
            val app = context.applicationContext
            if (ListenerStatus.isEnabled(app) && CaptureListenerService.autoCaptureEnabled(app)) {
                schedule(app)
            } else {
                cancel(app)
            }
        }

        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            val component = ComponentName(context, ListenerRecoveryJobService::class.java)
            if (scheduler.allPendingJobs.any { it.id == JOB_ID }) return
            val info = JobInfo.Builder(JOB_ID, component)
                .setPeriodic(PERIOD_MS)
                .setPersisted(false)
                .build()
            runCatching { scheduler.schedule(info) }
        }

        fun cancel(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            runCatching { scheduler.cancel(JOB_ID) }
        }
    }
}
