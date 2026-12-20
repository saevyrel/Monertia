package com.monertia.app

import android.content.Context
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.db.BlockReason
import com.monertia.app.data.db.DatabaseGuardResult
import com.monertia.app.data.db.DatabaseSafetyGuard
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.backup.BackupManager
import com.monertia.app.service.StatusService
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface AppStartup {
    data object Loading : AppStartup
    data class Ready(val repository: MonertiaRepository) : AppStartup
    data class Blocked(val result: DatabaseGuardResult.Blocked) : AppStartup
    data class Error(val message: String) : AppStartup
}

object AppGraph {
    @Volatile
    private var repository: MonertiaRepository? = null
    @Volatile
    private var blocked: DatabaseGuardResult.Blocked? = null
    @Volatile
    private var initError: String? = null
    private val _state = MutableStateFlow<AppStartup>(AppStartup.Loading)
    val state: StateFlow<AppStartup> = _state.asStateFlow()

    private val replacing = MutableStateFlow(false)
    val restoring = replacing.asStateFlow()

    /** A confirmed database replacement must finish and rebind Room even across Activity recreation. */
    internal suspend fun replaceLedger(
        context: Context, expected: MonertiaRepository, operation: suspend () -> BackupManager.RestoreResult
    ): BackupManager.RestoreResult = withContext(NonCancellable) {
        check(replacing.compareAndSet(false, true)) { "另一份备份正在恢复" }
        try {
            check(repository === expected) { "账本已经重新加载，请重新查看差异" }
            val result = try {
                operation()
            } catch (e: com.monertia.app.data.backup.BackupException) {
                if (e.dbClosed) reinitAfterRestore(context.applicationContext)
                throw e
            }
            reinitAfterRestore(context.applicationContext)
            result
        } finally {
            replacing.value = false
        }
    }

    fun init(context: Context) {
        if (_state.value !is AppStartup.Loading) return
        synchronized(this) {
            if (_state.value !is AppStartup.Loading) return
            // M4：若上次恢复在“旧库已重命名、新库尚未替换”的瞬间被进程中断，启动时先回滚到 .pre-restore。
            runCatching { BackupManager.recoverInterruptedRestore(context.applicationContext) }
            when (val guard = DatabaseSafetyGuard.prepare(context.applicationContext)) {
                is DatabaseGuardResult.Proceed -> {
                    var openedDb: MonertiaDatabase? = null
                    runCatching {
                        val built = MonertiaDatabase.build(context.applicationContext)
                        openedDb = built
                        // Room 的 build() 不会立即打开数据库/执行迁移；必须在这里强制打开，
                        // 否则迁移失败会先进入 Ready（显示空账本/QuickStart），而不是恢复页。
                        built.openHelper.writableDatabase
                        built
                    }
                        .onSuccess { db ->
                            val repo = MonertiaRepository(db)
                            repository = repo
                            _state.value = AppStartup.Ready(repo)
                            com.monertia.app.service.CaptureHealth.ledgerReady.value = true
                            com.monertia.app.service.CaptureListenerService.flushPendingQueue(context.applicationContext)
                        }
                        .onFailure { t ->
                            runCatching { openedDb?.close() }
                            initError = t.message ?: "数据库打开失败"
                            _state.value = AppStartup.Error(initError!!)
                            com.monertia.app.service.CaptureHealth.ledgerReady.value = false
                        }
                }
                is DatabaseGuardResult.Blocked -> {
                    blocked = guard
                    _state.value = AppStartup.Blocked(guard)
                    com.monertia.app.service.CaptureHealth.ledgerReady.value = false
                }
                DatabaseGuardResult.Failed -> {
                    initError = "数据库初始化失败"
                    _state.value = AppStartup.Error(initError!!)
                    com.monertia.app.service.CaptureHealth.ledgerReady.value = false
                }
            }
        }
    }

    fun repo(): MonertiaRepository = repository ?: error("AppGraph 未就绪")

    fun repoOrNull(): MonertiaRepository? = repository

    fun isReady(): Boolean = repository != null

    fun blockedResult(): DatabaseGuardResult.Blocked? = blocked

    fun initErrorMessage(): String? = initError

    /** 迁移失败后的显式恢复：从最近安全副本恢复并重试（v1 阻止路径不调用此方法）。 */
    fun restoreAndRetry(context: Context): Boolean {
        if (blocked?.reason == BlockReason.V1_UNSUPPORTED) return false
        val ok = DatabaseSafetyGuard.restoreLatestSafetyCopy(context.applicationContext)
        if (!ok) return false
        repository = null
        blocked = null
        initError = null
        _state.value = AppStartup.Loading
        init(context.applicationContext)
        return _state.value is AppStartup.Ready
    }

    /**
     * M4：备份恢复/本地快照恢复尝试后重新初始化（旧 DB 已由 BackupManager 关闭/替换）。
     * 无论成功失败都由 UI 调用；失败时 BackupManager 已回滚旧库，这里重新打开回滚后的账本。
     */
    fun reinitAfterRestore(context: Context) {
        val old = repository
        synchronized(this) {
            repository = null
            blocked = null
            initError = null
            _state.value = AppStartup.Loading
            com.monertia.app.service.CaptureHealth.ledgerReady.value = false
        }
        // 若恢复在关闭旧库前已失败（口令/校验失败），旧库仍打开；这里幂等关闭，避免连接泄漏后再打开同一文件。
        runCatching { old?.db?.close() }
        init(context.applicationContext)
        // 恢复后 Repository 已更换：让常驻状态通知/组件重新绑定新账本（App、通知、组件同源）。
        if (_state.value is AppStartup.Ready) {
            runCatching { StatusService.start(context.applicationContext) }
        }
    }
}
