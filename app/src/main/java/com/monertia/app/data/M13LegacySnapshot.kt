package com.monertia.app.data

import android.content.Context
import android.database.Cursor
import androidx.room.withTransaction
import com.monertia.app.data.backup.BackupManager
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.model.TimeX
import kotlinx.coroutines.CancellationException
import java.io.File
import java.nio.ByteBuffer
import java.security.MessageDigest

/** Short-lived permission to use the validated local backup for this ledger and review day. */
internal class LegacySnapshotProof(
    val info: LegacyReviewBackup,
    private val content: String,
    private val ledger: ByteArray,
    private val day: Long,
    private val verifiedPath: File
) {
    // Run on the Room transaction executor. Neither modification time nor file size establishes identity.
    fun fileMatches(): Boolean = try {
        val file = File(info.path)
        file.name == info.fileName && file.isFile && file.length() == info.sizeBytes &&
            file.canonicalFile == verifiedPath && file.inputStream().buffered().use { source ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = source.read(buffer)
                    if (count < 0) break
                    digest.update(buffer,0,count)
                }
                digest.digest().joinToString("") { "%02x".format(it) } == content
            }
    } catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { false }

    fun mismatch(repo: MonertiaRepository, now: Long): String? = when {
        TimeX.epochDay(now,repo.zone) != day -> "日期已变化，请重建快照"
        !fileMatches() -> "快照文件不可用，请重建快照"
        !MessageDigest.isEqual(ledger,legacyLedgerDigest(repo.db)) -> "账本已变化，请重建快照"
        else -> null
    }

    fun matches(repo: MonertiaRepository, now: Long) = mismatch(repo,now) == null
}

/**
 * Ordered rows, SQLite field type, length and value. A same-count edit or a replacement with equal
 * totals must invalidate the receipt too. Omit volatile calculation caches, raw notifications, logs
 * and the independent per-item KEEP flags. The selected finding is checked again in the transaction.
 */
private fun legacyLedgerDigest(db: MonertiaDatabase): ByteArray {
    check(db.inTransaction())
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
    val ignored = setOf("day_plans","day_plan_history","audit_events","notification_records")
    for (table in BackupManager.REQUIRED_TABLES) {
        if (table in ignored) continue
        val where = if (table == "app_meta")
            " WHERE key NOT GLOB '${M6_LEGACY_KEEP_PREFIX}*' AND key != '$META_BUDGET_TRACE'" else ""
        appendBytes(table.toByteArray())
        db.openHelper.readableDatabase.query("SELECT * FROM $table$where ORDER BY rowid").use { rows ->
            appendLong(rows.columnCount.toLong())
            while (rows.moveToNext()) {
                digest.update(1.toByte())
                for (i in 0 until rows.columnCount) {
                    val type = rows.getType(i)
                    digest.update(type.toByte())
                    when (type) {
                        Cursor.FIELD_TYPE_INTEGER -> appendLong(rows.getLong(i))
                        Cursor.FIELD_TYPE_FLOAT -> appendLong(rows.getDouble(i).toBits())
                        Cursor.FIELD_TYPE_STRING -> appendBytes(rows.getString(i).toByteArray())
                        Cursor.FIELD_TYPE_BLOB -> appendBytes(rows.getBlob(i))
                        Cursor.FIELD_TYPE_NULL -> Unit
                        else -> error("无法核对本地快照")
                    }
                }
            }
            digest.update(0.toByte())
        }
    }
    return digest.digest()
}

internal suspend fun MonertiaRepository.inspectLegacyBackup(
    context: Context, snapshot: BackupManager.LocalSnapshotInfo, now: Long
): LegacySnapshotProof {
    lateinit var ledger: ByteArray
    val content = BackupManager.inspectLocal(context,db,snapshot) { copy ->
        ledger = copy.withTransaction { legacyLedgerDigest(copy) }
    }
    val info = LegacyReviewBackup(snapshot.fileName,snapshot.path,snapshot.createdAt,snapshot.reason,snapshot.sizeBytes)
    val verifiedPath = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        File(File(context.filesDir,BackupManager.LOCAL_DIR_NAME).canonicalFile,info.fileName)
    }
    return LegacySnapshotProof(info,content,ledger,TimeX.epochDay(now,zone),verifiedPath)
}

internal suspend fun MonertiaRepository.legacyBackupIsCurrent(backup: LegacyReviewBackup?,now: Long): Boolean {
    val proof = legacySnapshotProof ?: return false
    return backup != null && proof.info == backup && db.withTransaction { proof.matches(this@legacyBackupIsCurrent,now) }
}
