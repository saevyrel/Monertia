package com.monertia.app.data.update

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * 读取并校验当前安装包的签名证书 SHA-256 指纹（兼容 minSdk 26 / API 28+）。
 * 仅读取公开证书摘要，不接触任何私钥或凭据。
 */
internal object AppSigningInfo {
    const val DEVELOPER_NAME = "Saevyrel"
    const val DEVELOPER_URL = "https://github.com/saevyrel"
    const val OFFICIAL_CERT_SHA256 =
        "4F:56:D5:C5:3B:C6:56:EF:73:F3:B8:81:09:64:BC:40:12:77:5C:D6:24:4D:09:20:A3:22:53:EC:E7:DE:CA:00"

    fun formatSha256(digestBytes: ByteArray): String =
        digestBytes.joinToString(":") { "%02X".format(it) }

    /** 将冒号分隔的指纹按完整字节分组换行（默认每行 8 字节），避免窄屏在字节中间断行。 */
    fun formatFingerprintLines(raw: String, bytesPerLine: Int = 8): String {
        val bytes = raw.trim().split(':').filter { it.isNotBlank() }
        if (bytes.size <= bytesPerLine) return raw.trim()
        return bytes.chunked(bytesPerLine).joinToString("\n") { it.joinToString(":") }
    }

    /** 优先读取当前 APK 实际打包的原生库 ABI（避免把设备支持架构误标为安装包架构）。 */
    fun readArchLabelAndValue(context: Context): Pair<String, String> {
        val apkAbis = runCatching {
            val sourceDir = context.applicationInfo.sourceDir ?: return@runCatching emptyList()
            ZipFile(sourceDir).use { zip ->
                val found = sortedSetOf<String>()
                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name
                    if (name.startsWith("lib/")) {
                        val abi = name.removePrefix("lib/").substringBefore('/')
                        if (abi.isNotBlank() && abi != name.removePrefix("lib/")) found += abi
                    }
                }
                found.toList()
            }
        }.getOrDefault(emptyList())
        return if (apkAbis.isNotEmpty()) {
            "安装包架构" to apkAbis.joinToString(", ")
        } else {
            "设备架构" to Build.SUPPORTED_ABIS.joinToString(", ").ifBlank { "未知" }
        }
    }

    fun normalizeFingerprint(raw: String?): String =
        raw.orEmpty().uppercase().filter { it in '0'..'9' || it in 'A'..'F' }

    fun matchesOfficialFingerprint(actual: String?): Boolean {
        val norm = normalizeFingerprint(actual)
        return norm.isNotEmpty() && norm == normalizeFingerprint(OFFICIAL_CERT_SHA256)
    }

    fun readSigningCertSha256(context: Context): String? = runCatching {
        val pm = context.packageManager
        val pkgName = context.packageName
        val certBytes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(pkgName, PackageManager.GET_SIGNING_CERTIFICATES)
            val signing = info.signingInfo ?: return@runCatching null
            val sig = if (signing.hasMultipleSigners()) {
                signing.apkContentsSigners?.firstOrNull()
            } else {
                signing.signingCertificateHistory?.firstOrNull() ?: signing.apkContentsSigners?.firstOrNull()
            }
            sig?.toByteArray()
        } else {
            @Suppress("DEPRECATION")
            val info = pm.getPackageInfo(pkgName, PackageManager.GET_SIGNATURES)
            @Suppress("DEPRECATION")
            info.signatures?.firstOrNull()?.toByteArray()
        } ?: return@runCatching null
        val digest = MessageDigest.getInstance("SHA-256").digest(certBytes)
        formatSha256(digest)
    }.getOrNull()
}
