package com.monertia.app.data.backup

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** 备份错误：message 面向用户，说明失败原因与当前账本是否受影响。 */
/**
 * dbClosed=true 仅用于“已关闭当前库后替换失败并已回滚”的情况：调用方必须重新初始化 AppGraph；
 * 其余失败（口令/完整性/staging/恢复前快照失败）当前库完全未触碰，调用方可原地展示错误继续使用。
 */
class BackupException(message: String, cause: Throwable? = null, val dbClosed: Boolean = false) : Exception(message, cause)

data class BackupMeta(
    val formatVersion: Int = 1,
    val appVersion: String,
    val schemaVersion: Int,
    val exportedAt: Long,
    val dbSha256: String,
    val tableCounts: Map<String, Long> = emptyMap()
)

data class BackupPayload(
    val meta: BackupMeta,
    val dbBytes: ByteArray
)

/**
 * Monertia 加密备份容器（跨设备可恢复；不依赖设备独有密钥）。
 *
 * 外层（明文头，参与 GCM AAD 防篡改）：
 *   magic "MONERTBK"(8) | version int | kdfIterations int | saltLen byte | salt | ivLen byte | iv | cipherLen int | ciphertext+tag
 * 口令派生：PBKDF2-HMAC-SHA256（随机 16B salt，默认 210,000 次）→ AES-256-GCM（随机 12B IV，128-bit tag）。
 * 内层明文：gzip( "MNTDB1"(8) | metaLen int | metaJson(UTF-8) | sqliteDbBytes )。
 * meta 含应用版本、Schema 版本、导出时间、数据库 SHA-256、各表行数；恢复时逐层校验。
 *
 * 说明：这是“用户主动导出的加密备份”；设备内自动安全快照是 app 私有目录的 SQLite 快照（不导出、
 * 不跨设备、无口令），两者用途/保护边界不同。
 */
object BackupCrypto {
    const val MAGIC = "MONERTBK"
    const val INNER_MAGIC = "MNTDB1"
    const val FORMAT_VERSION = 1
    const val DEFAULT_ITERATIONS = 210_000
    const val MIN_ITERATIONS = 10_000
    const val MAX_ITERATIONS = 2_000_000
    const val SALT_BYTES = 16
    const val IV_BYTES = 12
    const val MIN_PASSPHRASE = 8
    const val MAX_DB_BYTES = 256 * 1024 * 1024
    const val MAX_META_BYTES = 1024 * 1024
    private const val AAD_PREFIX = "MonertiaBackupV1"

    fun isBackupFile(bytes: ByteArray): Boolean =
        bytes.size >= MAGIC.length + 4 && String(bytes, 0, MAGIC.length, Charsets.US_ASCII) == MAGIC

    fun encrypt(
        dbBytes: ByteArray,
        passphrase: String,
        meta: BackupMeta,
        iterations: Int = DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom()
    ): ByteArray {
        if (passphrase.length < MIN_PASSPHRASE) throw BackupException("备份口令至少 ${MIN_PASSPHRASE} 个字符")
        if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) throw BackupException("不支持的密钥派生参数")
        if (dbBytes.isEmpty() || dbBytes.size > MAX_DB_BYTES) throw BackupException("数据库内容为空或过大，无法备份")
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val metaJson = JSONObject()
            .put("formatVersion", meta.formatVersion)
            .put("appVersion", meta.appVersion)
            .put("schemaVersion", meta.schemaVersion)
            .put("exportedAt", meta.exportedAt)
            .put("dbSha256", meta.dbSha256.ifBlank { sha256Hex(dbBytes) })
            .put("tableCounts", JSONObject(meta.tableCounts.mapValues { it.value }))
            .toString().toByteArray(Charsets.UTF_8)
        if (metaJson.size > MAX_META_BYTES) throw BackupException("备份元数据过大")
        val inner = ByteArrayOutputStream()
        DataOutputStream(inner).use { out ->
            out.write(INNER_MAGIC.toByteArray(Charsets.US_ASCII))
            out.writeInt(metaJson.size)
            out.write(metaJson)
            out.write(dbBytes)
        }
        val gz = ByteArrayOutputStream()
        GZIPOutputStream(gz).use { it.write(inner.toByteArray()) }
        val plain = gz.toByteArray()
        val aad = buildAad(iterations, salt, iv)
        val key = deriveKey(passphrase, salt, iterations)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
        cipher.updateAAD(aad)
        val cipherBytes = cipher.doFinal(plain)
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.write(MAGIC.toByteArray(Charsets.US_ASCII))
            d.writeInt(FORMAT_VERSION)
            d.writeInt(iterations)
            d.writeByte(salt.size)
            d.write(salt)
            d.writeByte(iv.size)
            d.write(iv)
            d.writeInt(cipherBytes.size)
            d.write(cipherBytes)
        }
        return out.toByteArray()
    }

    fun decrypt(fileBytes: ByteArray, passphrase: String): BackupPayload {
        if (!isBackupFile(fileBytes)) {
            throw BackupException("这不是 Monertia 的加密备份文件（文件头不匹配）；请选择 .mnbackup 备份文件")
        }
        try {
            val input = DataInputStream(ByteArrayInputStream(fileBytes))
            val magic = ByteArray(MAGIC.length).also { input.readFully(it) }
            if (String(magic, Charsets.US_ASCII) != MAGIC) throw BackupException("备份文件头损坏")
            val version = input.readInt()
            if (version <= 0) throw BackupException("备份文件版本无效，文件可能已损坏")
            if (version > FORMAT_VERSION) {
                throw BackupException("这个备份由更新版本的 Monertia 创建（备份格式 v$version），当前版本暂不支持恢复")
            }
            val iterations = input.readInt()
            if (iterations !in MIN_ITERATIONS..MAX_ITERATIONS) throw BackupException("备份文件头损坏（密钥派生参数异常）")
            val saltLen = input.readUnsignedByte()
            if (saltLen != SALT_BYTES) throw BackupException("备份文件头损坏（salt 长度异常）")
            val salt = ByteArray(saltLen).also { input.readFully(it) }
            val ivLen = input.readUnsignedByte()
            if (ivLen != IV_BYTES) throw BackupException("备份文件头损坏（IV 长度异常）")
            val iv = ByteArray(ivLen).also { input.readFully(it) }
            val cipherLen = input.readInt()
            if (cipherLen <= 0 || cipherLen > MAX_DB_BYTES + MAX_META_BYTES + 4096) {
                throw BackupException("备份文件头损坏（密文长度异常）")
            }
            if (cipherLen > input.available()) throw BackupException("备份文件不完整（内容被截断），无法恢复")
            val cipherBytes = ByteArray(cipherLen).also { input.readFully(it) }
            val key = deriveKey(passphrase, salt, iterations)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(buildAad(iterations, salt, iv))
            val plain = try {
                cipher.doFinal(cipherBytes)
            } catch (e: AEADBadTagException) {
                throw BackupException("口令不正确，或备份文件已损坏/被修改；当前账本未受影响", e)
            } catch (e: javax.crypto.BadPaddingException) {
                throw BackupException("口令不正确，或备份文件已损坏/被修改；当前账本未受影响", e)
            }
            val innerBytes = try {
                GZIPInputStream(ByteArrayInputStream(plain)).use { gz ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(64 * 1024)
                    var total = 0
                    while (true) {
                        val n = gz.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_DB_BYTES + MAX_META_BYTES + 4096) throw BackupException("备份内容异常过大")
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } catch (e: BackupException) {
                throw e
            } catch (e: Exception) {
                throw BackupException("备份内容解压失败，文件可能已损坏；当前账本未受影响", e)
            }
            DataInputStream(ByteArrayInputStream(innerBytes)).use { d ->
                val innerMagic = ByteArray(INNER_MAGIC.length).also { d.readFully(it) }
                if (String(innerMagic, Charsets.US_ASCII) != INNER_MAGIC) throw BackupException("备份内容格式不正确，文件可能已损坏")
                val metaLen = d.readInt()
                if (metaLen <= 0 || metaLen > MAX_META_BYTES || metaLen > d.available()) throw BackupException("备份元数据损坏")
                val metaBytes = ByteArray(metaLen).also { d.readFully(it) }
                val dbBytes = ByteArray(d.available()).also { d.readFully(it) }
                if (dbBytes.isEmpty()) throw BackupException("备份中没有数据库内容")
                val metaJson = try {
                    JSONObject(String(metaBytes, Charsets.UTF_8))
                } catch (e: Exception) {
                    throw BackupException("备份元数据损坏", e)
                }
                val countsObj = metaJson.optJSONObject("tableCounts")
                val counts = mutableMapOf<String, Long>()
                if (countsObj != null) {
                    for (k in countsObj.keys()) counts[k] = countsObj.optLong(k, 0L)
                }
                val meta = BackupMeta(
                    formatVersion = metaJson.optInt("formatVersion", 1),
                    appVersion = metaJson.optString("appVersion", "未知"),
                    schemaVersion = metaJson.optInt("schemaVersion", 0),
                    exportedAt = metaJson.optLong("exportedAt", 0L),
                    dbSha256 = metaJson.optString("dbSha256", ""),
                    tableCounts = counts
                )
                if (meta.formatVersion != 1) throw BackupException("备份内部格式版本不受支持（v${meta.formatVersion}）")
                val actualHash = sha256Hex(dbBytes)
                if (meta.dbSha256.isNotBlank() && meta.dbSha256 != actualHash) {
                    throw BackupException("备份内数据库校验失败（SHA-256 不匹配），文件可能已损坏")
                }
                if (dbBytes.size < 16 || String(dbBytes, 0, 15, Charsets.US_ASCII) != "SQLite format 3") {
                    throw BackupException("备份内不是有效的 SQLite 数据库，文件可能已损坏")
                }
                return BackupPayload(meta, dbBytes)
            }
        } catch (e: BackupException) {
            throw e
        } catch (e: java.io.EOFException) {
            throw BackupException("备份文件不完整（内容被截断），无法恢复；当前账本未受影响", e)
        } catch (e: Exception) {
            throw BackupException("无法读取备份文件：${e.message ?: "文件格式异常"}；当前账本未受影响", e)
        }
    }

    private fun buildAad(iterations: Int, salt: ByteArray, iv: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            d.write(AAD_PREFIX.toByteArray(Charsets.US_ASCII))
            d.writeInt(FORMAT_VERSION)
            d.writeInt(iterations)
            d.writeByte(salt.size)
            d.write(salt)
            d.writeByte(iv.size)
            d.write(iv)
        }
        return out.toByteArray()
    }

    private fun deriveKey(passphrase: String, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, iterations, 256)
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    }

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun suggestedFileName(now: Long): String {
        val t = java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneId.systemDefault())
        return "Monertia-备份-%04d%02d%02d-%02d%02d.mnbackup".format(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute)
    }
}
