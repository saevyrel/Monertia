package com.monertia.app.service

import android.content.Context
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedMessage
import com.monertia.core.notification.CapturedNotification
import com.monertia.core.notification.NotificationIdentity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 通知采集本地持久化预写（Write-Ahead）补处理队列（零网络、零备份、仅限应用私有目录）。
 *
 * 通知在交给处理 worker 前先落盘，仅在 MonertiaRepository.recordCapturedNotification 成功
 * （或来源已关闭）后才移除；结合 deliveryKey 幂等实现 at-least-once 投递，闭合进程被杀时的
 * in-flight 丢失窗口。
 *
 * 安全策略：
 * - 队列达到上限时不静默删除旧条目，而是保留既有未处理条目、拒绝新入队并记录持久化溢出计数与告警；
 * - 队列 JSON 损坏时绝不静默按空队列覆盖，先将原文件完整隔离为 `<name>.corrupt.<timestamp>`，
 *   保留证据并暴露故障状态；若无法隔离则拒绝覆盖原文件。
 */
internal class NotificationInboxQueue(
    private val file: File,
    private val maxItems: Int = MAX_ITEMS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val lock = Any()
    private val metaFile = File(file.parentFile, file.name + ".meta.json")

    data class Entry(val deliveryKey: String, val captured: CapturedNotification)

    data class FaultState(
        val pendingCount: Int,
        val overflowCount: Int,
        val corruptFiles: List<String>,
        val lastError: String?
    ) {
        val hasFault: Boolean get() = overflowCount > 0 || corruptFiles.isNotEmpty() || lastError != null
    }

    sealed class EnqueueResult {
        data class Enqueued(val pendingCount: Int) : EnqueueResult()
        data class Duplicate(val pendingCount: Int) : EnqueueResult()
        data class OverflowRejected(val pendingCount: Int, val overflowCount: Int) : EnqueueResult()
        data class StorageFailed(val reason: String, val pendingCount: Int) : EnqueueResult()
    }

    @Volatile private var lastError: String? = null
    @Volatile private var cachedOverflowCount: Int = 0
    @Volatile private var metaLoaded: Boolean = false

    fun enqueue(captured: CapturedNotification): EnqueueResult = synchronized(lock) {
        loadMetaIfNeededLocked()
        val key = NotificationIdentity.deliveryKey(captured)
        val read = readLocked()
        if (read.unquarantinedError != null) {
            lastError = read.unquarantinedError
            return@synchronized EnqueueResult.StorageFailed(read.unquarantinedError, 0)
        }
        val entries = read.entries.toMutableList()
        if (entries.any { it.deliveryKey == key }) {
            return@synchronized EnqueueResult.Duplicate(entries.size)
        }
        if (entries.size >= maxItems) {
            cachedOverflowCount += 1
            val msg = "补处理队列已满（$maxItems 条），已保留既有待处理通知，累计溢出 $cachedOverflowCount 条"
            lastError = msg
            saveMetaLocked()
            return@synchronized EnqueueResult.OverflowRejected(entries.size, cachedOverflowCount)
        }
        entries.add(Entry(key, captured))
        val writeError = writeLocked(entries)
        if (writeError != null) {
            lastError = writeError
            return@synchronized EnqueueResult.StorageFailed(writeError, read.entries.size)
        }
        EnqueueResult.Enqueued(entries.size)
    }

    fun peekAll(): List<Entry> = synchronized(lock) {
        loadMetaIfNeededLocked()
        val read = readLocked()
        if (read.unquarantinedError != null) lastError = read.unquarantinedError
        read.entries
    }

    fun remove(deliveryKey: String): Boolean = synchronized(lock) {
        val read = readLocked()
        if (read.unquarantinedError != null) {
            lastError = read.unquarantinedError
            return@synchronized false
        }
        val filtered = read.entries.filterNot { it.deliveryKey == deliveryKey }
        if (filtered.size == read.entries.size) return@synchronized false
        val writeError = writeLocked(filtered)
        if (writeError != null) {
            lastError = writeError
            return@synchronized false
        }
        true
    }

    fun size(): Int = synchronized(lock) { readLocked().entries.size }

    fun faultState(): FaultState = synchronized(lock) {
        loadMetaIfNeededLocked()
        val read = readLocked()
        if (read.unquarantinedError != null) lastError = read.unquarantinedError
        FaultState(
            pendingCount = read.entries.size,
            overflowCount = cachedOverflowCount,
            corruptFiles = listCorruptFilesLocked().map { it.name },
            lastError = lastError
        )
    }

    fun clear() = synchronized(lock) {
        runCatching { file.delete() }
        runCatching { File(file.parentFile, file.name + ".tmp").delete() }
        runCatching { metaFile.delete() }
        cachedOverflowCount = 0
        lastError = null
        metaLoaded = true
    }

    private data class ReadResult(
        val entries: List<Entry>,
        val unquarantinedError: String? = null
    )

    private fun listCorruptFilesLocked(): List<File> {
        val parent = file.parentFile ?: return emptyList()
        val prefix = "${file.name}.corrupt."
        return parent.listFiles { f -> f.isFile && f.name.startsWith(prefix) }
            ?.sortedBy { it.name }
            .orEmpty()
    }

    private fun quarantineLocked(reason: String): String? {
        val parent = file.parentFile ?: return "队列目录不可用，$reason，已阻止覆盖原文件"
        val stamp = clock()
        var target = File(parent, "${file.name}.corrupt.$stamp")
        var suffix = 1
        while (target.exists()) {
            target = File(parent, "${file.name}.corrupt.$stamp.$suffix")
            suffix++
        }
        val moved = runCatching { file.renameTo(target) }.getOrDefault(false)
        if (!moved) {
            val copied = runCatching {
                file.copyTo(target, overwrite = false)
                file.delete()
            }.isSuccess
            if (!copied) {
                return "补处理队列文件损坏且无法隔离保留（$reason），已阻止覆盖原文件"
            }
        }
        lastError = "检测到补处理队列损坏（$reason），原文件已隔离保留为 ${target.name}"
        return null
    }

    private fun readLocked(): ReadResult {
        if (!file.isFile) return ReadResult(emptyList())
        val raw = try {
            file.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            val blocked = quarantineLocked("读取失败：${e.javaClass.simpleName}")
            return ReadResult(emptyList(), unquarantinedError = blocked)
        }
        if (raw.isBlank()) {
            val blocked = quarantineLocked("内容为空")
            return ReadResult(emptyList(), unquarantinedError = blocked)
        }
        return try {
            val arr = JSONArray(raw)
            val entries = ArrayList<Entry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i)
                    ?: throw IllegalArgumentException("队列第 $i 项不是有效对象")
                val key = obj.optString("deliveryKey")
                val capObj = obj.optJSONObject("captured")
                    ?: throw IllegalArgumentException("队列第 $i 项缺少 captured 对象")
                if (key.isBlank()) throw IllegalArgumentException("队列第 $i 项缺少 deliveryKey")
                entries.add(Entry(key, decodeCaptured(capObj)))
            }
            ReadResult(entries)
        } catch (e: Exception) {
            val blocked = quarantineLocked("格式无效：${e.javaClass.simpleName}")
            ReadResult(emptyList(), unquarantinedError = blocked)
        }
    }

    private fun writeLocked(entries: List<Entry>): String? {
        val parent = file.parentFile ?: return "队列目录不可用"
        if (!parent.exists() && !parent.mkdirs()) return "无法创建队列目录"
        if (entries.isEmpty()) {
            if (file.exists() && !file.delete()) return "无法清理已完成队列文件"
            return null
        }
        val arr = JSONArray()
        for (entry in entries) {
            arr.put(
                JSONObject()
                    .put("deliveryKey", entry.deliveryKey)
                    .put("captured", encodeCaptured(entry.captured))
            )
        }
        val tmp = File(parent, file.name + ".tmp")
        return try {
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(arr.toString(), Charsets.UTF_8)
                runCatching { tmp.delete() }
            }
            null
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            "队列写入失败（${e.javaClass.simpleName}）"
        }
    }

    private fun loadMetaIfNeededLocked() {
        if (metaLoaded) return
        metaLoaded = true
        if (!metaFile.isFile) return
        runCatching {
            val obj = JSONObject(metaFile.readText(Charsets.UTF_8))
            cachedOverflowCount = obj.optInt("overflowCount", 0).coerceAtLeast(0)
        }
    }

    private fun saveMetaLocked() {
        val parent = file.parentFile ?: return
        if (!parent.exists()) parent.mkdirs()
        runCatching {
            val tmp = File(parent, metaFile.name + ".tmp")
            val json = JSONObject().put("overflowCount", cachedOverflowCount).toString()
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(metaFile)) {
                metaFile.writeText(json, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    private fun encodeCaptured(c: CapturedNotification): JSONObject {
        val lines = JSONArray()
        c.textLines.forEach { lines.put(it) }
        val msgs = JSONArray()
        c.messages.forEach { m ->
            msgs.put(
                JSONObject()
                    .put("sender", m.sender ?: JSONObject.NULL)
                    .put("text", m.text)
                    .put("time", m.time ?: JSONObject.NULL)
            )
        }
        return JSONObject()
            .put("packageName", c.packageName)
            .put("notificationKey", c.notificationKey ?: JSONObject.NULL)
            .put("postTime", c.postTime)
            .put("receivedAt", c.receivedAt)
            .put("title", c.title)
            .put("text", c.text)
            .put("subText", c.subText ?: JSONObject.NULL)
            .put("channelHint", c.channelHint ?: JSONObject.NULL)
            .put("source", c.source.name)
            .put("titleBig", c.titleBig ?: JSONObject.NULL)
            .put("bigText", c.bigText ?: JSONObject.NULL)
            .put("summaryText", c.summaryText ?: JSONObject.NULL)
            .put("textLines", lines)
            .put("messages", msgs)
    }

    private fun JSONObject.optNonNullString(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }

    private fun decodeCaptured(o: JSONObject): CapturedNotification {
        val linesArr = o.optJSONArray("textLines")
        val lines = if (linesArr == null) emptyList() else buildList {
            for (i in 0 until linesArr.length()) {
                val s = linesArr.optString(i)
                if (s.isNotEmpty()) add(s)
            }
        }
        val msgsArr = o.optJSONArray("messages")
        val msgs = if (msgsArr == null) emptyList() else buildList {
            for (i in 0 until msgsArr.length()) {
                val m = msgsArr.optJSONObject(i) ?: continue
                val text = m.optString("text")
                if (text.isEmpty()) continue
                add(
                    CapturedMessage(
                        sender = m.optNonNullString("sender"),
                        text = text,
                        time = if (m.isNull("time")) null else m.optLong("time")
                    )
                )
            }
        }
        val srcName = o.optString("source", CaptureSource.NOTIFICATION.name)
        val source = CaptureSource.entries.firstOrNull { it.name == srcName } ?: CaptureSource.NOTIFICATION
        return CapturedNotification(
            packageName = o.optString("packageName"),
            notificationKey = o.optNonNullString("notificationKey"),
            postTime = o.optLong("postTime"),
            receivedAt = o.optLong("receivedAt"),
            title = o.optString("title"),
            text = o.optString("text"),
            subText = o.optNonNullString("subText"),
            channelHint = o.optNonNullString("channelHint"),
            source = source,
            titleBig = o.optNonNullString("titleBig"),
            bigText = o.optNonNullString("bigText"),
            summaryText = o.optNonNullString("summaryText"),
            textLines = lines,
            messages = msgs
        )
    }

    companion object {
        const val MAX_ITEMS = 500
        @Volatile private var instance: NotificationInboxQueue? = null

        fun get(context: Context): NotificationInboxQueue {
            instance?.let { return it }
            return synchronized(this) {
                instance ?: NotificationInboxQueue(
                    File(File(context.applicationContext.filesDir, "capture_queue"), "pending.json")
                ).also { instance = it }
            }
        }
    }
}
