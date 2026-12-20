package com.monertia.app.data.backup

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.os.storage.StorageManager
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.monertia.app.BuildConfig
import com.monertia.core.ledger.LedgerEngine
import kotlinx.coroutines.NonCancellable
import com.monertia.app.data.db.DatabaseSafetyGuard
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.readRules
import com.monertia.app.data.readBudgetPreferences
import com.monertia.app.data.cleanupExpiredRawNotifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * M4 备份/恢复管理：
 * - 用户导出：完整 SQLite 快照（VACUUM INTO 一致性拷贝）→ 外层 AES-256-GCM/PBKDF2 加密 → .mnbackup 文件。
 *   覆盖全部表（含 Schema v7 的修订历史、导入批次、信用、固定、应急、锚点、来源、配置），不是只导余额/交易列表。
 * - 本地安全快照：app 私有 files/local_snapshots 下的 SQLite 快照（每日自动 + 手动 + 恢复前 + 可保留最近 5 份/14 天）。
 *   保护边界：依赖系统应用沙箱，不跨设备、无口令；恢复前自动再存一份 "pre-restore"。
 * - 恢复：先解密+解压+校验（SHA-256/完整性/所需表）→ 在独立 staging 库用 Room 迁移/校验（v1 阻止；v2..v6 迁移到 v7）
 *   → 当前库未被触碰；然后保存安全快照 → 关闭当前库 → 原子替换（旧库 .pre-restore、新库 .restore-new 重命名）
 *   → 完整性复检；任一步失败回滚旧库。调用方在恢复尝试后通过 AppGraph 重新初始化。
 * - 中断恢复：AppGraph 启动时调用 recoverInterruptedRestore：live 缺失而 .pre-restore 存在则回滚；live 有效则清理残留。
 */
object BackupManager {
    const val LOCAL_DIR_NAME = "local_snapshots"
    const val KEEP_SNAPSHOTS = 5
    const val MAX_SNAPSHOT_AGE_DAYS = 14L
    const val PRE_RESTORE_SUFFIX = ".pre-restore"
    const val RESTORE_NEW_SUFFIX = ".restore-new"
    const val REQUIRED_SCHEMA = 7
    private const val MIN_FREE_MARGIN = 2L * 1024 * 1024

    val REQUIRED_TABLES = listOf(
        "accounts", "balance_snapshots", "transactions", "postings", "allocations", "fixed_costs",
        "budget_cycles", "day_plans", "emergency_fund", "emergency_events", "notification_records",
        "tx_sources", "pending_events", "amount_evidence", "external_refs", "audit_events",
        "import_batches", "app_meta", "credit_profiles", "credit_bills", "credit_installment_plans",
        "credit_installment_periods", "credit_repayment_allocations", "credit_bill_items",
        "credit_plan_fee_links", "credit_obligation_adjustments", "day_plan_history",
        "transaction_revisions"
    )

    data class ExportResult(
        val fileName: String,
        val bytes: ByteArray,
        val meta: BackupMeta
    )

    data class LocalSnapshotInfo(
        val fileName: String,
        val path: String,
        val createdAt: Long,
        val reason: String,
        val sizeBytes: Long,
        val schemaVersion: Int,
        val tableCounts: Map<String, Long> = emptyMap()
    )

    data class RestoreResult(
        val meta: BackupMeta?,
        val schemaVersion: Int,
        val tableCounts: Map<String, Long>,
        val safetySnapshot: LocalSnapshotInfo?,
        val fromLocalSnapshot: Boolean,
        val message: String
    )

    data class StagedValidation(
        val stagingName: String,
        val stagingFile: File,
        val originalVersion: Int,
        val schemaVersion: Int,
        val tableCounts: Map<String, Long>
    )

    data class RestoreTotals(
        val cashCents: Long?,
        val transactions: Int,
        val accounts: Int,
        val revisions: Long,
        val imports: Long,
        /** Content identity used to invalidate a stale confirmation, even when totals match. */
        val ledgerDigest: String = ""
    )

    data class RestorePreview(
        val current: RestoreTotals,
        val replacement: RestoreTotals,
        val originalVersion: Int,
        val exportedAt: Long,
        val appVersion: String?,
        internal val sourceHash: String
    )

    private suspend fun totals(db: MonertiaDatabase, at: Long) = db.withTransaction {
        val data = MonertiaRepository(db).loadAll()
        fun count(sql: String) = db.openHelper.readableDatabase.query(sql).use { row ->
            check(row.moveToFirst())
            row.getLong(0)
        }
        RestoreTotals(
            cashCents = try {
                LedgerEngine.cashCents(data.accounts, data.snapshots, data.transactions, at)
            } catch (_: ArithmeticException) { null },
            transactions = data.transactions.size,
            accounts = data.accounts.size,
            revisions = count("SELECT COUNT(*) FROM transaction_revisions"),
            imports = count("SELECT COUNT(*) FROM import_batches"),
            ledgerDigest = ledgerDigest(db.openHelper.readableDatabase)
        )
    }

    /**
     * Stable content identity for restore confirmation. Row counts and cash can stay
     * unchanged while a merchant, account name, plan, or pending record changes.
     * The digest is only an in-process guard and is never exported as user data.
     */
    private fun ledgerDigest(db: SupportSQLiteDatabase): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val number = ByteBuffer.allocate(8)
        fun appendLong(value: Long) {
            number.clear()
            number.putLong(value)
            digest.update(number.array())
        }
        fun appendBytes(bytes: ByteArray) {
            appendLong(bytes.size.toLong())
            digest.update(bytes)
        }
        for (table in REQUIRED_TABLES) {
            appendBytes(table.toByteArray(Charsets.UTF_8))
            db.query("SELECT * FROM \"${table.replace("\"", "\"\"")}\" ORDER BY rowid").use { rows ->
                appendLong(rows.columnCount.toLong())
                while (rows.moveToNext()) {
                    digest.update(1.toByte())
                    for (i in 0 until rows.columnCount) {
                        val type = rows.getType(i)
                        digest.update(type.toByte())
                        when (type) {
                            Cursor.FIELD_TYPE_INTEGER -> appendLong(rows.getLong(i))
                            Cursor.FIELD_TYPE_FLOAT -> appendLong(rows.getDouble(i).toBits())
                            Cursor.FIELD_TYPE_STRING -> appendBytes(rows.getString(i).toByteArray(Charsets.UTF_8))
                            Cursor.FIELD_TYPE_BLOB -> appendBytes(rows.getBlob(i))
                            Cursor.FIELD_TYPE_NULL -> Unit
                            else -> error("无法核对账本内容")
                        }
                    }
                }
                digest.update(0.toByte())
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Both paths use the same migrations and integrity checks as restore. No writes to the live ledger. */
    private suspend fun preview(
        context: Context, current: MonertiaDatabase, bytes: ByteArray, exportedAt: Long, version: String?,
        inspect: suspend (MonertiaDatabase) -> Unit = {}
    ): RestorePreview = withContext(Dispatchers.IO) {
        // Cancellation at the end of a dispatcher switch must never orphan a plain-text staging file.
        val staged = withContext(NonCancellable) { stageAndValidate(context, bytes) }
        try {
            val at = System.currentTimeMillis()
            val room = Room.databaseBuilder(context.applicationContext, MonertiaDatabase::class.java, staged.stagingName).build()
            val incoming = try {
                inspect(room)
                totals(room, at)
            } finally { room.close() }
            RestorePreview(totals(current, at), incoming, staged.originalVersion, exportedAt, version,
                BackupCrypto.sha256Hex(bytes))
        } finally {
            cleanupStaging(context, staged)
        }
    }

    private fun localBytes(snapshot: LocalSnapshotInfo): ByteArray {
        val file = File(snapshot.path)
        if (!file.isFile) throw BackupException("这份本地快照已不存在")
        if (file.length() == 0L || file.length() != snapshot.sizeBytes) throw BackupException("快照文件已变化，请重新选择")
        return file.readBytes()
    }

    suspend fun previewLocal(
        context: Context, current: MonertiaDatabase, snapshot: LocalSnapshotInfo
    ): RestorePreview = withContext(Dispatchers.IO) {
        preview(context, current, localBytes(snapshot), snapshot.createdAt, null)
    }

    /** Read from the exact bytes that passed the same schema and integrity checks as a real restore. */
    internal suspend fun inspectLocal(
        context: Context, current: MonertiaDatabase, snapshot: LocalSnapshotInfo,
        inspect: suspend (MonertiaDatabase) -> Unit
    ): String = withContext(Dispatchers.IO) {
        val file = File(snapshot.path)
        require(file.canonicalFile == File(snapshotDir(context).canonicalFile,snapshot.fileName) &&
            snapshot.fileName == file.name) { "请重新生成本地快照" }
        preview(context,current,localBytes(snapshot),snapshot.createdAt,null,inspect).sourceHash
    }

    suspend fun previewEncrypted(
        context: Context, current: MonertiaDatabase, bytes: ByteArray, passphrase: String
    ): RestorePreview = withContext(Dispatchers.IO) {
        val payload = BackupCrypto.decrypt(bytes, passphrase)
        preview(context, current, payload.dbBytes, payload.meta.exportedAt, payload.meta.appVersion)
    }

    // ------------------------------------------------------------------ 导出

    /** 生成加密备份字节（不写外部文件；调用方通过 SAF CreateDocument 写出）。 */
    suspend fun exportEncrypted(
        context: Context,
        db: MonertiaDatabase,
        passphrase: String,
        now: Long = System.currentTimeMillis()
    ): ExportResult = withContext(Dispatchers.IO) {
        if (passphrase.length < BackupCrypto.MIN_PASSPHRASE) {
            throw BackupException("备份口令至少 ${BackupCrypto.MIN_PASSPHRASE} 个字符；口令不会保存在应用里，丢失后无法解密")
        }
        val temp = File(context.cacheDir, "m4-export-${now}.db")
        temp.delete()
        try {
            snapshotToFile(db, temp)
            if (!temp.exists() || temp.length() <= 0L) throw BackupException("生成数据库快照失败，请重试")
            // 导出备份默认不携带可清理的原始通知正文：在快照副本中清空原文（结构化来源/去重/交易/修订/导入/锚点全保留）。
            // 本地安全快照不经过这里，用于同设备回滚，仍保留完整数据。
            scrubRawTextForExport(temp)
            val counts = countTablesFromFile(temp)
            val bytes = temp.readBytes()
            val meta = BackupMeta(
                formatVersion = BackupCrypto.FORMAT_VERSION,
                appVersion = BuildConfig.VERSION_NAME,
                schemaVersion = REQUIRED_SCHEMA,
                exportedAt = now,
                dbSha256 = BackupCrypto.sha256Hex(bytes),
                tableCounts = counts
            )
            val encrypted = BackupCrypto.encrypt(bytes, passphrase, meta)
            ExportResult(
                fileName = BackupCrypto.suggestedFileName(now),
                bytes = encrypted,
                meta = meta
            )
        } finally {
            deleteStagingFiles(temp)
        }
    }

    // ------------------------------------------------------------------ 本地安全快照

    private fun snapshotDir(context: Context): File =
        File(context.filesDir, LOCAL_DIR_NAME).also { it.mkdirs() }

    private fun sanitizeReason(reason: String): String {
        val r = reason.lowercase().filter { it.isLetterOrDigit() || it == '-' }.take(24)
        return r.ifBlank { "manual" }
    }

    /** 创建一份本地安全快照（app 私有目录、非加密导出格式；用于同设备误操作/恢复回滚）。 */
    suspend fun createLocalSnapshot(
        context: Context,
        db: MonertiaDatabase,
        reason: String,
        now: Long = System.currentTimeMillis()
    ): LocalSnapshotInfo = withContext(Dispatchers.IO) {
        val dir = snapshotDir(context)
        val safe = sanitizeReason(reason)
        var stamp = now
        var target = File(dir, "snapshot-$stamp-$safe.db")
        while (target.exists()) {
            stamp += 1
            target = File(dir, "snapshot-$stamp-$safe.db")
        }
        val temp = File(dir, ".tmp-$stamp.db")
        temp.delete()
        try {
            snapshotToFile(db, temp)
            if (!temp.exists() || temp.length() <= 0L) throw BackupException("创建本地快照失败，请重试")
            val counts = countTablesFromFile(temp)
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            val info = LocalSnapshotInfo(
                fileName = target.name, path = target.absolutePath, createdAt = now, reason = reason,
                sizeBytes = target.length(), schemaVersion = REQUIRED_SCHEMA, tableCounts = counts
            )
            writeSnapshotMeta(context, info)
            pruneLocalSnapshots(context, now)
            info
        } finally {
            deleteStagingFiles(temp)
        }
    }

    private fun writeSnapshotMeta(context: Context, info: LocalSnapshotInfo) {
        val meta = JSONObject()
            .put("fileName", info.fileName)
            .put("createdAt", info.createdAt)
            .put("reason", info.reason)
            .put("sizeBytes", info.sizeBytes)
            .put("schemaVersion", info.schemaVersion)
            .put("tableCounts", JSONObject(info.tableCounts.mapValues { it.value }))
        File(snapshotDir(context), info.fileName.removeSuffix(".db") + ".json").writeText(meta.toString(), Charsets.UTF_8)
    }

    /** 每日自动快照：当天已有快照则不重复创建；失败返回 null（不阻断 App 使用）。 */
    suspend fun ensureDailySnapshot(
        context: Context,
        db: MonertiaDatabase,
        now: Long = System.currentTimeMillis()
    ): LocalSnapshotInfo? = withContext(Dispatchers.IO) {
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val existing = listLocalSnapshots(context).firstOrNull {
            Instant.ofEpochMilli(it.createdAt).atZone(zone).toLocalDate() == today
        }
        if (existing != null) return@withContext null
        runCatching { createLocalSnapshot(context, db, "daily", now) }.getOrNull()
    }

    fun listLocalSnapshots(context: Context): List<LocalSnapshotInfo> {
        val dir = snapshotDir(context)
        val metas = dir.listFiles { f -> f.isFile && f.name.startsWith("snapshot-") && f.name.endsWith(".json") } ?: return emptyList()
        val out = mutableListOf<LocalSnapshotInfo>()
        for (m in metas) {
            runCatching {
                val o = JSONObject(m.readText(Charsets.UTF_8))
                val name = o.optString("fileName")
                val db = File(dir, name)
                if (!db.exists()) return@runCatching
                val countsObj = o.optJSONObject("tableCounts")
                val counts = mutableMapOf<String, Long>()
                if (countsObj != null) for (k in countsObj.keys()) counts[k] = countsObj.optLong(k, 0L)
                out += LocalSnapshotInfo(
                    fileName = name, path = db.absolutePath,
                    createdAt = o.optLong("createdAt", db.lastModified()),
                    reason = o.optString("reason", "manual"),
                    sizeBytes = db.length(), schemaVersion = o.optInt("schemaVersion", REQUIRED_SCHEMA),
                    tableCounts = counts
                )
            }
        }
        return out.sortedByDescending { it.createdAt }
    }

    /** 保留最近 KEEP_SNAPSHOTS 份，并清理超过 MAX_SNAPSHOT_AGE_DAYS 天的旧快照（永远保留最新一份）。 */
    fun pruneLocalSnapshots(context: Context, now: Long = System.currentTimeMillis()) {
        val dir = snapshotDir(context)
        val all = listLocalSnapshots(context)
        if (all.isEmpty()) return
        val cutoff = now - MAX_SNAPSHOT_AGE_DAYS * 24L * 3600_000L
        val keep = all.take(KEEP_SNAPSHOTS).toMutableSet()
        if (keep.isEmpty()) keep += all.first()
        for (info in all) {
            val expired = info.createdAt < cutoff && info.fileName != all.first().fileName
            if (info !in keep || expired) {
                runCatching { File(info.path).delete() }
                runCatching { File(dir, info.fileName.removeSuffix(".db") + ".json").delete() }
            }
        }
    }

    // ------------------------------------------------------------------ 恢复入口

    /** 从加密备份文件恢复；失败不破坏当前库。调用方随后必须重新初始化 AppGraph。 */
    suspend fun restoreFromEncrypted(
        context: Context,
        currentDb: MonertiaDatabase,
        dbFile: File,
        encryptedFile: ByteArray,
        passphrase: String,
        now: Long = System.currentTimeMillis(),
        reviewed: RestorePreview? = null
    ): RestoreResult = withContext(Dispatchers.IO) {
        val payload = BackupCrypto.decrypt(encryptedFile, passphrase)
        restoreDbBytes(
            context = context, currentDb = currentDb, dbFile = dbFile,
            dbBytes = payload.dbBytes, meta = payload.meta, fromLocal = false, now = now, reviewed = reviewed
        )
    }

    /** 从本地安全快照恢复（同设备回滚；无口令，依赖应用沙箱）。 */
    suspend fun restoreFromLocalSnapshot(
        context: Context,
        currentDb: MonertiaDatabase,
        dbFile: File,
        snapshot: LocalSnapshotInfo,
        now: Long = System.currentTimeMillis(),
        reviewed: RestorePreview? = null
    ): RestoreResult = withContext(Dispatchers.IO) {
        val bytes = localBytes(snapshot)
        restoreDbBytes(
            context = context, currentDb = currentDb, dbFile = dbFile,
            dbBytes = bytes, meta = null, fromLocal = true, now = now, reviewed = reviewed
        )
    }

    /**
     * 恢复核心。任何失败都会尽量保留/回滚原库；staging/解密/校验失败时当前库完全未触碰。
     * 调用方在成功或失败后都应重新初始化 AppGraph（若当前库已关闭）。
     */
    private suspend fun restoreDbBytes(
        context: Context,
        currentDb: MonertiaDatabase,
        dbFile: File,
        dbBytes: ByteArray,
        meta: BackupMeta?,
        fromLocal: Boolean,
        now: Long,
        reviewed: RestorePreview?
    ): RestoreResult {
        if (reviewed != null && reviewed.sourceHash != BackupCrypto.sha256Hex(dbBytes))
            throw BackupException("备份文件已变化，请重新校验")
        // 1) 独立 staging 校验（不触碰当前库）
        val staged = stageAndValidate(context, dbBytes)
        // 2) 恢复前安全快照（当前库仍打开）
        if (reviewed != null) {
            try {
                if (totals(currentDb, System.currentTimeMillis()) != reviewed.current)
                    throw BackupException("当前账本已变化，请重新查看差异")
            } catch (e: Exception) {
                cleanupStaging(context, staged)
                throw e
            }
        }
        val safety = try {
            // 同一应用私有分区需同时容纳安全快照和迁移后的新库，不能只看导入包大小。
            checkRestoreSpace(context, dbFile, staged.stagingFile.length(), dbFile.length(), File(dbFile.path + "-wal").length())
            createLocalSnapshot(context, currentDb, "pre-restore", now)
        } catch (e: Exception) {
            cleanupStaging(context, staged)
            throw BackupException("恢复前无法创建安全快照（${e.message ?: "写入失败"}）；当前账本未改动，请检查存储空间后重试")
        }
        // 3) 关闭当前库，先严格合并 WAL 再原子替换（任何关闭或 checkpoint 失败均不删 WAL、不动原库）
        val live = dbFile
        val pre = File(live.path + PRE_RESTORE_SUFFIX)
        val newFile = File(live.path + RESTORE_NEW_SUFFIX)
        try {
            checkRestoreSpace(context, live, staged.stagingFile.length())
        } catch (e: Exception) {
            cleanupStaging(context, staged)
            throw e
        }
        try {
            currentDb.close()
        } catch (e: Exception) {
            cleanupStaging(context, staged)
            throw BackupException(
                "恢复前无法关闭当前数据库连接（${e.message ?: "关闭失败"}）；原账本与恢复前快照未改动，请重启应用后重试",
                e,
                dbClosed = false
            )
        }
        var liveTouched = false
        try {
            live.parentFile?.mkdirs()
            // 先确保 staging 已完整合并 WAL 并制作新库文件（尚未触碰 live）
            checkpointFile(staged.stagingFile)
            if (newFile.exists()) newFile.delete()
            staged.stagingFile.copyTo(newFile, overwrite = true)
            if (!quickOk(newFile)) error("新备份库完整性检查失败")
            // 在触碰或删除 live 的 WAL 之前，严格合并 live 的 WAL；若被其他连接阻塞则中止恢复且保留原 WAL
            if (live.exists()) {
                checkpointFile(live)
            }
            if (pre.exists()) pre.delete()
            liveTouched = true
            if (live.exists() && !live.renameTo(pre)) error("无法替换当前数据库（旧库重命名失败）")
            if (!newFile.renameTo(live)) {
                runCatching { if (pre.exists()) { if (live.exists()) live.delete(); pre.renameTo(live) } }
                error("无法替换当前数据库（新库重命名失败）")
            }
            if (!quickOk(live)) error("替换后的数据库完整性检查失败")
            // 成功：清理旧库残留与 staging
            runCatching { pre.delete() }
            cleanupStaging(context, staged)
            return RestoreResult(
                meta = meta, schemaVersion = staged.schemaVersion, tableCounts = staged.tableCounts,
                safetySnapshot = safety, fromLocalSnapshot = fromLocal,
                message = if (fromLocal) "已从本地安全快照恢复；原账本已保存为恢复前快照（可再次回滚）。"
                else if (staged.originalVersion == staged.schemaVersion) "已从加密备份恢复（备份数据格式 v${staged.schemaVersion}）；原账本已保存为恢复前快照，可再次回滚。"
                else "已从加密备份恢复（备份数据格式 v${staged.originalVersion}，已升级到当前 v${staged.schemaVersion}）；原账本已保存为恢复前快照，可再次回滚。"
            )
        } catch (e: Exception) {
            // 回滚：仅在已进入替换阶段（liveTouched=true）后才恢复 pre/safety；此前中止（如 WAL 忙）绝不触碰 live 或删除其 -wal
            if (liveTouched) {
                runCatching {
                    if (pre.exists()) {
                        runCatching { if (live.exists()) live.delete() }
                        runCatching { File(live.path + "-wal").delete() }
                        runCatching { File(live.path + "-shm").delete() }
                        if (!pre.renameTo(live)) throw IllegalStateException("pre-restore 重命名失败")
                    } else if (live.exists() && !quickOk(live)) {
                        File(safety.path).copyTo(live, overwrite = true)
                        File(live.path + "-wal").delete()
                        File(live.path + "-shm").delete()
                    }
                }
            }
            deleteStagingFiles(newFile)
            cleanupStaging(context, staged)
            throw BackupException(
                "恢复失败：${e.message ?: "写入数据库失败"}。原账本与恢复前快照已保留，请重新打开并核对账本。",
                e,
                dbClosed = true
            )
        }
    }

    // ------------------------------------------------------------------ staging / 校验

    internal fun requireRestoreSpace(available: Long, vararg sizes: Long) {
        val margin = 8L * 1024 * 1024
        var remaining = available
        for (size in sizes) {
            if (size < 0 || remaining < size) throw BackupException("存储空间不足，当前账本未改动")
            remaining -= size
        }
        if (remaining < margin) throw BackupException("存储空间不足，无法安全恢复；当前账本未改动")
    }

    private fun checkRestoreSpace(context: Context, file: File, vararg sizes: Long) {
        // 同时考虑文件系统可用空间和系统可分配空间，取更保守值。
        // getAllocatableBytes 可能因为厂商实现或测试环境不可用，因此保留 usableSpace 回退。
        val available = try {
            val usable = requireNotNull(file.parentFile).usableSpace
            val allocatable = runCatching {
                context.getSystemService(StorageManager::class.java)
                    ?.getAllocatableBytes(StorageManager.UUID_DEFAULT)
            }.getOrNull()
            effectiveRestoreSpace(allocatable, usable)
        } catch (e: RuntimeException) {
            throw BackupException("无法核实恢复空间，当前账本未改动", e)
        }
        requireRestoreSpace(available, *sizes)
    }

    /**
     * Returns the amount that is safe to rely on when staging a restore.
     * A null/negative allocatable value means that the platform could not
     * provide the optional signal, so the file-system value remains the
     * compatibility fallback.
     */
    internal fun effectiveRestoreSpace(allocatable: Long?, usable: Long): Long = when {
        usable < 0L && allocatable != null && allocatable >= 0L -> allocatable
        allocatable == null || allocatable < 0L || (allocatable == 0L && usable > 0L) -> usable
        usable < 0L -> allocatable
        else -> minOf(allocatable, usable)
    }

    suspend fun stageAndValidate(context: Context, dbBytes: ByteArray): StagedValidation =
        stageAndValidate(context, dbBytes) { file, bytes -> file.writeBytes(bytes) }

    internal suspend fun stageAndValidate(
        context: Context, dbBytes: ByteArray, writeStaging: (File, ByteArray) -> Unit
    ): StagedValidation = withContext(Dispatchers.IO) {
        val stagingName = "m4_restore_staging_${System.nanoTime()}.db"
        val stagingFile = context.getDatabasePath(stagingName)
        stagingFile.parentFile?.mkdirs()
        deleteStagingFiles(stagingFile)
        // 空间检查：staging + 迁移 + 新库文件需要约 2 倍备份大小 + 余量
        checkRestoreSpace(context, stagingFile, dbBytes.size.toLong(), dbBytes.size.toLong())
        var version = 0
        try {
            writeStaging(stagingFile, dbBytes)
            val raw = SQLiteDatabase.openDatabase(
                stagingFile.path, null, SQLiteDatabase.OPEN_READONLY,
                android.database.DatabaseErrorHandler { /* 不自动删文件，由后续逻辑拒绝并清理 staging */ }
            )
            try {
                version = raw.version
                val ok = raw.rawQuery("PRAGMA integrity_check", null).use { c -> if (c.moveToFirst()) c.getString(0) else "unknown" }
                if (ok.lowercase() != "ok") {
                    throw BackupException("备份数据库完整性检查失败（结果：${ok.take(40)}），文件可能已损坏；当前账本未受影响")
                }
            } finally {
                raw.close()
            }
            if (version == 1) {
                throw BackupException("备份来自 v1 数据；v1 迁移尚未验证，按安全策略暂不支持恢复。当前账本未受影响")
            }
            if (version < 2 || version > REQUIRED_SCHEMA) {
                throw BackupException("备份数据库版本 v$version 不受支持（仅支持 v2–v$REQUIRED_SCHEMA）；当前账本未受影响")
            }
            // 在独立 staging 库上用真实 Room 迁移/校验（v2..v6 迁移到 v7；v7 做 schema 校验）
            val room = Room.databaseBuilder(context.applicationContext, MonertiaDatabase::class.java, stagingName)
                .addMigrations(
                    MonertiaDatabase.MIGRATION_2_3, MonertiaDatabase.MIGRATION_3_4,
                    MonertiaDatabase.MIGRATION_4_5, MonertiaDatabase.MIGRATION_5_6,
                    MonertiaDatabase.MIGRATION_6_7
                )
                .build()
            try {
                val support = room.openHelper.writableDatabase
                val book = MonertiaRepository(room).readRules()
                if (MonertiaRepository(room).readBudgetPreferences().damaged) {
                    throw BackupException("预算设置损坏，已停止恢复")
                }
                if (book.damaged) {
                    throw BackupException("周期计划损坏或重复认领流水，已停止恢复")
                }
                if (support.version != REQUIRED_SCHEMA) {
                    throw BackupException("备份迁移后版本异常（v${support.version}），当前账本未受影响")
                }
            } catch (e: BackupException) {
                throw e
            } catch (e: Exception) {
                throw BackupException("备份来自旧版本 v$version，但迁移/校验失败（${e.message ?: "数据库结构不兼容"}）；当前账本未受影响", e)
            } finally {
                runCatching { room.close() }
            }
            checkpointFile(stagingFile)
            val finalCounts = countTablesFromFile(stagingFile)
            val missing = REQUIRED_TABLES.filter { it !in finalCounts.keys }
            if (missing.isNotEmpty()) {
                throw BackupException("备份缺少必要数据表（${missing.take(3).joinToString("、")}…），不是完整的 Monertia 备份；当前账本未受影响")
            }
            return@withContext StagedValidation(
                stagingName = stagingName, stagingFile = stagingFile,
                originalVersion = version, schemaVersion = REQUIRED_SCHEMA, tableCounts = finalCounts
            )
        } catch (e: Exception) {
            cleanupStagingFiles(stagingFile)
            if (e is BackupException) throw e
            throw BackupException("备份校验失败（${e.message ?: "未知错误"}）；当前账本未受影响", e)
        }
    }

    private fun cleanupStaging(context: Context, staged: StagedValidation) {
        cleanupStagingFiles(staged.stagingFile)
    }

    private fun deleteStagingFiles(stagingFile: File) {
        runCatching { stagingFile.delete() }
        runCatching { File(stagingFile.path + "-wal").delete() }
        runCatching { File(stagingFile.path + "-shm").delete() }
        runCatching { File(stagingFile.path + "-journal").delete() }
    }

    private fun cleanupStagingFiles(stagingFile: File) = deleteStagingFiles(stagingFile)

    // ------------------------------------------------------------------ 启动中断恢复

    /**
     * 启动时恢复中断的替换：live 缺失而 .pre-restore 存在 → 回滚；live 有效 → 清理残留；
     * live 无效而 .pre-restore 存在 → 回滚。返回是否发生过回滚（仅用于诊断）。
     */
    fun recoverInterruptedRestore(
        context: Context,
        dbFile: File = context.getDatabasePath(DatabaseSafetyGuard.DB_NAME)
    ): Boolean {
        val pre = File(dbFile.path + PRE_RESTORE_SUFFIX)
        val newFile = File(dbFile.path + RESTORE_NEW_SUFFIX)
        var rolledBack = false
        runCatching {
            if (newFile.exists()) newFile.delete()
            if (pre.exists()) {
                val liveOk = dbFile.exists() && quickOk(dbFile)
                if (!liveOk) {
                    if (!quickOk(pre)) return@runCatching
                    runCatching { if (dbFile.exists()) dbFile.delete() }
                    runCatching { File(dbFile.path + "-wal").delete() }
                    runCatching { File(dbFile.path + "-shm").delete() }
                    if (pre.renameTo(dbFile)) rolledBack = true
                } else {
                    pre.delete()
                }
            }
        }
        return rolledBack
    }

    // ------------------------------------------------------------------ 工具

    /** 校验 PRAGMA wal_checkpoint(TRUNCATE) 返回三元组 (busy, log, checkpointed)。 */
    internal fun verifyWalCheckpointTuple(busy: Int, log: Int, checkpointed: Int, label: String) {
        if (busy != 0 || (log >= 0 && checkpointed < log)) {
            throw BackupException(
                "$label：WAL 尚未完整合并（busy=$busy, log=$log, checkpointed=$checkpointed），" +
                    "可能存在活跃读取连接，已中止操作以防丢失已提交交易"
            )
        }
    }

    /** 严格核验 SQLite WAL checkpoint(TRUNCATE) 返回值 (busy, log, checkpointed)；未完整合并时必须中止。 */
    private fun verifyWalCheckpoint(
        support: androidx.sqlite.db.SupportSQLiteDatabase,
        label: String
    ) {
        val triple = try {
            support.query("PRAGMA wal_checkpoint(TRUNCATE)").use { c ->
                if (c.moveToFirst()) Triple(c.getInt(0), c.getInt(1), c.getInt(2)) else null
            }
        } catch (e: Exception) {
            throw BackupException("$label：WAL 合并执行失败（${e.message ?: "数据库忙"}）", e)
        } ?: throw BackupException("$label：WAL 合并未返回有效状态")
        verifyWalCheckpointTuple(triple.first, triple.second, triple.third, label)
    }

    private fun verifyWalCheckpoint(raw: SQLiteDatabase, label: String) {
        val triple = try {
            raw.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                if (c.moveToFirst()) Triple(c.getInt(0), c.getInt(1), c.getInt(2)) else null
            }
        } catch (e: Exception) {
            throw BackupException("$label：WAL 合并执行失败（${e.message ?: "数据库忙"}）", e)
        } ?: throw BackupException("$label：WAL 合并未返回有效状态")
        verifyWalCheckpointTuple(triple.first, triple.second, triple.third, label)
    }

    /** 生成一致性数据库快照：优先 SQLite VACUUM INTO；失败时仅在严格确认 WAL 完整合并后才允许复制主库。 */
    fun snapshotToFile(db: MonertiaDatabase, target: File) {
        snapshotToFileInternal(db, target, allowVacuumInto = true)
    }

    internal fun snapshotToFileInternal(db: MonertiaDatabase, target: File, allowVacuumInto: Boolean) {
        target.parentFile?.mkdirs()
        deleteStagingFiles(target)
        val support = db.openHelper.writableDatabase
        if (allowVacuumInto) {
            val path = target.absolutePath.replace("'", "''")
            val vacuumOk = runCatching {
                support.execSQL("VACUUM INTO '$path'")
                target.exists() && target.length() > 0L
            }.getOrDefault(false)
            if (vacuumOk) return
            deleteStagingFiles(target)
        }
        // VACUUM INTO 不可用或失败：严禁在无写入互斥保护下直接复制主文件！
        // 先严格合并并截断 WAL，随后立即持 BEGIN EXCLUSIVE 阻塞并发写入与自动 checkpoint，并在锁内复核 -wal 为空后再拷贝。
        val srcPath = support.path ?: throw BackupException("无法定位当前数据库路径，请重试")
        val src = File(srcPath)
        if (!src.exists() || src.length() <= 0L) throw BackupException("无法读取当前数据库文件，请重试")
        val walFile = File(srcPath + "-wal")
        var copiedConsistent = false
        var lastBusy: BackupException? = null
        for (attempt in 1..3) {
            verifyWalCheckpoint(support, "生成数据库快照")
            val walLenBefore = if (walFile.exists()) walFile.length() else 0L
            val walModBefore = if (walFile.exists()) walFile.lastModified() else 0L
            var locked = false
            try {
                // 使用 Android SQLiteDatabase.beginTransaction() 获取原生 EXCLUSIVE 锁，阻塞复制期间并发写与自动 checkpoint
                support.beginTransaction()
                locked = true
                val walLenNow = if (walFile.exists()) walFile.length() else 0L
                val walModNow = if (walFile.exists()) walFile.lastModified() else 0L
                if (walLenNow != walLenBefore || walModNow != walModBefore) {
                    lastBusy = BackupException("生成数据库快照：WAL 合并后检测到并发写入，无法保证复制一致性")
                    continue
                }
                src.copyTo(target, overwrite = true)
                copiedConsistent = true
                break
            } catch (e: BackupException) {
                lastBusy = e
                break
            } catch (e: Exception) {
                deleteStagingFiles(target)
                throw BackupException("生成数据库快照失败：无法获取一致性独占锁或写入失败（${e.message ?: "数据库忙"}）", e)
            } finally {
                if (locked) {
                    runCatching { support.endTransaction() }
                }
            }
        }
        if (!copiedConsistent) {
            deleteStagingFiles(target)
            throw lastBusy ?: BackupException("生成数据库快照失败：并发写入持续存在，已中止以避免产生不一致快照")
        }
        if (!target.exists() || target.length() <= 0L || !quickOk(target)) {
            deleteStagingFiles(target)
            throw BackupException("生成数据库快照完整性校验失败，请重试")
        }
    }

    /** 严格将 SQLite 文件的 WAL 合并进主文件，仅在确认 busy=0 且 checkpointed>=log 后清理 sidecar。 */
    fun checkpointFile(file: File) {
        if (!file.exists()) throw BackupException("目标数据库文件不存在，无法合并 WAL")
        val raw = try {
            SQLiteDatabase.openDatabase(
                file.path, null, SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING,
                android.database.DatabaseErrorHandler { /* 不自动删文件 */ }
            )
        } catch (e: Exception) {
            throw BackupException("无法打开数据库进行 WAL 合并（${e.message ?: "打开失败"}）", e)
        }
        try {
            verifyWalCheckpoint(raw, "合并数据库 WAL")
        } finally {
            runCatching { raw.close() }
        }
        // 仅在 verifyWalCheckpoint 严格通过后才允许删除 sidecar 文件
        runCatching { File(file.path + "-wal").delete() }
        runCatching { File(file.path + "-shm").delete() }
        runCatching { File(file.path + "-journal").delete() }
    }

    /** 读取一个 SQLite 文件的各表行数（用于备份/恢复等价性校验与诊断，不依赖 Room 打开）。 */
    fun countTablesFromFile(file: File): Map<String, Long> {
        val raw = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY) {
                // 默认损坏处理器可能删除文件。只读核验失败时必须保留原文件。
            }
        try {
            return rawTableCounts(raw)
        } finally {
            raw.close()
        }
    }

    fun rawTableCounts(raw: SQLiteDatabase): Map<String, Long> {
        val tables = mutableListOf<String>()
        raw.rawQuery("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'android_%'", null).use { c ->
            while (c.moveToNext()) tables += c.getString(0)
        }
        return tables.sorted().associateWith { t ->
            raw.rawQuery("SELECT COUNT(*) FROM \"${t.replace("\"", "\"\"")}\"", null).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        }
    }

    private fun quickOk(file: File): Boolean = runCatching {
        if (!file.exists() || file.length() < 512L) return false
        val raw = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY) {
                // 默认损坏处理器可能删除文件。只读核验失败时必须保留原文件。
            }
        try {
            if (raw.version != REQUIRED_SCHEMA) return false
            val ok = raw.rawQuery("PRAGMA integrity_check", null).use { c -> if (c.moveToFirst()) c.getString(0) else "unknown" }
            ok.lowercase() == "ok"
        } finally {
            raw.close()
        }
    }.getOrDefault(false)

    /**
     * 仅作用于即将加密导出的快照副本：严格清空原始通知正文、校验清零并 VACUUM 回收空闲页，不触碰当前数据库。
     * 任何一步失败（打开 / UPDATE / 残余校验 / WAL 合并 / VACUUM）必须抛出明确分阶段的 BackupException 中止导出，绝不静默放行未脱敏副本。
     */
    internal fun scrubRawTextForExport(
        file: File,
        vacuumRunner: (SQLiteDatabase) -> Unit = { it.execSQL("VACUUM") }
    ) {
        val raw = try {
            SQLiteDatabase.openDatabase(
                file.path, null, SQLiteDatabase.OPEN_READWRITE,
                android.database.DatabaseErrorHandler { /* 不自动删文件 */ }
            )
        } catch (e: Exception) {
            throw BackupException("导出脱敏失败：无法打开临时副本（${e.message ?: "打开失败"}）", e)
        }
        try {
            try {
                raw.execSQL("UPDATE notification_records SET title='', text='', parseReasons=''")
                raw.execSQL(
                    "UPDATE pending_events SET title = CASE WHEN status IN ('CONFIRMED','DISMISSED','EXPIRED') " +
                        "THEN '已处理（原文已清理）' ELSE '待处理记录（原文已清理）' END, text=''"
                )
            } catch (e: Exception) {
                throw BackupException("导出脱敏失败：原文清理 UPDATE 执行失败，已中止导出（${e.message ?: "写入失败"}）", e)
            }
            val leftNotif = raw.rawQuery(
                "SELECT COUNT(*) FROM notification_records WHERE title != '' OR text != '' OR parseReasons != ''",
                null
            ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
            val leftPending = raw.rawQuery(
                "SELECT COUNT(*) FROM pending_events WHERE text != '' OR title NOT IN ('已处理（原文已清理）', '待处理记录（原文已清理）')",
                null
            ).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
            if (leftNotif != 0L || leftPending != 0L) {
                throw BackupException("导出脱敏校验未通过（残留通知=$leftNotif，残留待办=$leftPending），已中止导出以保护隐私")
            }
            verifyWalCheckpoint(raw, "导出脱敏前 WAL 合并")
            // 必须 VACUUM 重建页面，彻底清除 SQLite freelist 空闲页中残留的旧通知原文字节。
            try {
                vacuumRunner(raw)
            } catch (e: BackupException) {
                throw e
            } catch (e: Exception) {
                throw BackupException("导出脱敏失败：VACUUM 回收空闲页执行失败，已中止导出（${e.message ?: "VACUUM 失败"}）", e)
            }
            verifyWalCheckpoint(raw, "导出脱敏后 WAL 合并")
        } catch (e: BackupException) {
            throw e
        } catch (e: Exception) {
            throw BackupException("导出隐私脱敏清理失败，已中止导出以避免泄露原始通知正文（${e.message ?: "写入失败"}）", e)
        } finally {
            runCatching { raw.close() }
        }
        runCatching { File(file.path + "-wal").delete() }
        runCatching { File(file.path + "-shm").delete() }
        runCatching { File(file.path + "-journal").delete() }
    }

    fun isLocalSnapshotFile(bytes: ByteArray): Boolean =
        bytes.size >= 16 && String(bytes, 0, 15, Charsets.US_ASCII) == "SQLite format 3"
}

// ---- 生产环境（固定数据库名 monertia.db）的便捷入口；单测可直接调用 BackupManager + 临时库文件。

suspend fun MonertiaRepository.exportEncryptedBackup(
    context: Context,
    passphrase: String,
    now: Long = System.currentTimeMillis()
): BackupManager.ExportResult {
    // 导出前先按保留策略清理已过期原文（不影响未过期数据与任何财务数据）。
    runCatching { cleanupExpiredRawNotifications(now) }
    return BackupManager.exportEncrypted(context, db, passphrase, now)
}

suspend fun MonertiaRepository.restoreEncryptedBackup(
    context: Context,
    encryptedFile: ByteArray,
    passphrase: String,
    now: Long = System.currentTimeMillis(),
    reviewed: BackupManager.RestorePreview? = null
): BackupManager.RestoreResult = BackupManager.restoreFromEncrypted(
    context, db, context.getDatabasePath(DatabaseSafetyGuard.DB_NAME), encryptedFile, passphrase, now, reviewed
)

suspend fun MonertiaRepository.restoreLocalSnapshotBackup(
    context: Context,
    snapshot: BackupManager.LocalSnapshotInfo,
    now: Long = System.currentTimeMillis(),
    reviewed: BackupManager.RestorePreview? = null
): BackupManager.RestoreResult = BackupManager.restoreFromLocalSnapshot(
    context, db, context.getDatabasePath(DatabaseSafetyGuard.DB_NAME), snapshot, now, reviewed
)

suspend fun MonertiaRepository.ensureDailyLocalSnapshot(
    context: Context,
    now: Long = System.currentTimeMillis()
): BackupManager.LocalSnapshotInfo? {
    runCatching { cleanupExpiredRawNotifications(now) }
    return BackupManager.ensureDailySnapshot(context, db, now)
}

suspend fun MonertiaRepository.createLocalSnapshotNow(
    context: Context,
    reason: String = "manual",
    now: Long = System.currentTimeMillis()
): BackupManager.LocalSnapshotInfo {
    runCatching { cleanupExpiredRawNotifications(now) }
    return BackupManager.createLocalSnapshot(context, db, reason, now)
}
