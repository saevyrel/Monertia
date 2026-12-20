package com.monertia.app.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.monertia.app.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed class DatabaseGuardResult {
    /** 可继续：v6、全新安装、或 v2/v3/v4/v5 已创建安全副本后进入迁移。 */
    data class Proceed(val safetyCopyDir: File? = null) : DatabaseGuardResult()
    /** 阻止打开 Room；原库与安全副本保留。 */
    data class Blocked(
        val reason: BlockReason,
        val oldVersion: Int,
        val message: String,
        val safetyCopyDir: File? = null,
        val manifestFile: File? = null
    ) : DatabaseGuardResult()
    data object Failed : DatabaseGuardResult()
}

enum class BlockReason { V1_UNSUPPORTED, NEWER_VERSION, SAFETY_COPY_FAILED, UNREADABLE_DATABASE }

/**
 * 在打开 Room 之前执行：
 * - 读取 user_version（只读）；
 * - v1：先安全副本，再阻止（BLOCKED 的实际执行边界），不执行迁移链；
 * - v2/v3/v4/v5：先安全副本，再允许 Room 迁移；
 * - >当前 Schema：阻止降级；全新安装：继续。
 */
object DatabaseSafetyGuard {
    const val DB_NAME = "monertia.db"
    const val MIN_SUPPORTED_MIGRATION_VERSION = 2
    /** 与 Room 当前 Schema 保持一致；M6 升到 v7 后必须同步，否则升级后第二次启动会被误判为降级。 */
    const val TARGET_VERSION = MonertiaDatabase.SCHEMA_VERSION
    private const val SAFETY_DIR = "safety"
    private const val KEEP_COPIES = 2

    fun prepare(context: Context, dbName: String = DB_NAME): DatabaseGuardResult {
        val dbFile = context.getDatabasePath(dbName)
        // 启动恢复尝试后仍有旧库，不能按全新安装打开或让 Room 创建空库。
        if (File(dbFile.path + com.monertia.app.data.backup.BackupManager.PRE_RESTORE_SUFFIX).exists()) {
            return DatabaseGuardResult.Blocked(
                BlockReason.UNREADABLE_DATABASE, -1,
                "上次恢复尚未完成，已停止打开账本。请保留应用数据，检查可用空间后重新启动。"
            )
        }
        if (!dbFile.exists()) return DatabaseGuardResult.Proceed()
        if (dbFile.length() == 0L) return DatabaseGuardResult.Proceed()

        val version = readUserVersion(dbFile)
        if (version == null) {
            val copy = runCatching { createSafetyCopy(context, dbFile, -1) }.getOrNull()
            return DatabaseGuardResult.Blocked(
                reason = BlockReason.UNREADABLE_DATABASE,
                oldVersion = -1,
                message = "无法读取数据库版本；为避免损坏数据，已停止打开，请保留原数据并联系支持。",
                safetyCopyDir = copy?.first, manifestFile = copy?.second
            )
        }
        if (version == TARGET_VERSION) return DatabaseGuardResult.Proceed()
        if (version > TARGET_VERSION) {
            val copy = runCatching { createSafetyCopy(context, dbFile, version) }.getOrNull()
            return DatabaseGuardResult.Blocked(
                reason = BlockReason.NEWER_VERSION,
                oldVersion = version,
                message = "数据版本较新（v$version），当前应用不支持降级打开；请使用更新版本，或保留数据并退出。",
                safetyCopyDir = copy?.first, manifestFile = copy?.second
            )
        }
        // version in 0..5；0 且无表按空库处理；v1..v5 均先安全副本
        val oldVersion = if (version <= 0) 0 else version
        val copyResult = runCatching { createSafetyCopy(context, dbFile, oldVersion) }
        val copy = copyResult.getOrNull()
        if (copy == null) {
            val error = copyResult.exceptionOrNull()?.message ?: "未知错误"
            return DatabaseGuardResult.Blocked(
                reason = BlockReason.SAFETY_COPY_FAILED,
                oldVersion = oldVersion,
                message = "无法创建升级前安全副本（$error）；已停止迁移并保留原数据。",
                safetyCopyDir = null, manifestFile = null
            )
        }
        if (oldVersion == 1) {
            return DatabaseGuardResult.Blocked(
                reason = BlockReason.V1_UNSUPPORTED,
                oldVersion = 1,
                message = "旧版数据格式暂不支持直接升级；数据与升级前副本已保留，请保留数据并退出。",
                safetyCopyDir = copy.first, manifestFile = copy.second
            )
        }
        return DatabaseGuardResult.Proceed(safetyCopyDir = copy.first)
    }

    private fun readUserVersion(dbFile: File): Int? {
        return runCatching {
            val db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY) {
                // 默认损坏处理器可能删除文件。只读核验失败时必须保留原文件。
            }
            try {
                db.rawQuery("PRAGMA user_version", null).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else null
                }
            } finally {
                db.close()
            }
        }.getOrNull()
    }

    private fun createSafetyCopy(context: Context, dbFile: File, oldVersion: Int): Pair<File, File> {
        val root = File(context.filesDir, SAFETY_DIR)
        if (!root.exists() && !root.mkdirs()) error("无法创建安全副本目录")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        var dir = File(root, "pre-v$oldVersion-$stamp")
        var suffix = 1
        while (dir.exists()) {
            dir = File(root, "pre-v$oldVersion-$stamp-$suffix")
            suffix++
        }
        if (!dir.mkdirs()) error("无法创建安全副本目录")
        val files = listOf(dbFile, File(dbFile.path + "-wal"), File(dbFile.path + "-shm"))
            .filter { it.exists() }
        val meta = JSONArray()
        var total = 0L
        for (src in files) {
            val dst = File(dir, src.name)
            src.copyTo(dst, overwrite = true)
            total += dst.length()
            meta.put(
                JSONObject().put("name", src.name).put("size", dst.length()).put("sha256", sha256(dst))
            )
        }
        val manifest = File(dir, "manifest.json")
        val json = JSONObject()
            .put("oldVersion", oldVersion)
            .put("targetVersion", TARGET_VERSION)
            .put("appVersion", BuildConfig.VERSION_NAME)
            .put("createdAt", System.currentTimeMillis())
            .put("dbName", dbFile.name)
            .put("totalBytes", total)
            .put("files", meta)
        manifest.writeText(json.toString(2), Charsets.UTF_8)
        pruneOldCopies(root)
        return dir to manifest
    }

    private fun pruneOldCopies(root: File) {
        val copies = root.listFiles { f -> f.isDirectory && f.name.startsWith("pre-v") }
            ?.sortedByDescending { it.name } ?: return
        copies.drop(KEEP_COPIES).forEach { runCatching { it.deleteRecursively() } }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun latestSafetyCopy(context: Context): File? =
        File(context.filesDir, SAFETY_DIR)
            .listFiles { f -> f.isDirectory && f.name.startsWith("pre-v") }
            ?.sortedByDescending { it.name }
            ?.firstOrNull()

    /** 恢复最近一次安全副本；仅用于迁移失败后的显式恢复。 */
    fun restoreLatestSafetyCopy(context: Context, dbName: String = DB_NAME): Boolean {
        val dir = latestSafetyCopy(context) ?: return false
        val dbFile = context.getDatabasePath(dbName)
        val dbCopy = File(dir, dbFile.name)
        if (!dbCopy.exists()) return false
        dbFile.parentFile?.mkdirs()
        runCatching {
            dbFile.delete()
            File(dbFile.path + "-wal").delete()
            File(dbFile.path + "-shm").delete()
            dbCopy.copyTo(dbFile, overwrite = true)
            listOf("-wal", "-shm").forEach { suffix ->
                val src = File(dir, dbFile.name + suffix)
                if (src.exists()) src.copyTo(File(dbFile.path + suffix), overwrite = true)
            }
        }.onFailure { return false }
        return true
    }
}
