package com.monertia.app.data.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppSigningInfoTest {

    @Test
    fun formatsAndMatchesOfficialSha256Fingerprint() {
        val sample = byteArrayOf(0x4F, 0x56, 0xD5.toByte(), 0x0A)
        assertEquals("4F:56:D5:0A", AppSigningInfo.formatSha256(sample))

        assertTrue(AppSigningInfo.matchesOfficialFingerprint(AppSigningInfo.OFFICIAL_CERT_SHA256))
        assertTrue(
            AppSigningInfo.matchesOfficialFingerprint(
                AppSigningInfo.OFFICIAL_CERT_SHA256.replace(":", "").lowercase()
            )
        )
        assertFalse(AppSigningInfo.matchesOfficialFingerprint("00:11:22:33"))
        assertFalse(AppSigningInfo.matchesOfficialFingerprint(null))
        assertFalse(AppSigningInfo.matchesOfficialFingerprint(""))

        val lines = AppSigningInfo.formatFingerprintLines(AppSigningInfo.OFFICIAL_CERT_SHA256).lines()
        assertEquals(4, lines.size)
        assertTrue(lines.all { line -> line.split(':').size == 8 && line.split(':').all { it.length == 2 } })
        assertEquals(AppSigningInfo.OFFICIAL_CERT_SHA256, lines.joinToString(":"))
    }

    @Test
    fun offlineLegalAssetsExistAndMatchGplAndThirdPartyLicenseCount() {
        val candidates = listOf(File("src/main/assets/legal"), File("app/src/main/assets/legal"))
        val dir = candidates.firstOrNull { it.isDirectory } ?: error("找不到 assets/legal 目录")

        val gpl = File(dir, "LICENSE-GPL-3.0.txt").readText(Charsets.UTF_8)
        assertTrue(gpl.contains("GNU GENERAL PUBLIC LICENSE"))
        assertTrue(gpl.contains("Version 3, 29 June 2007"))

        val notice = File(dir, "NOTICE.txt").readText(Charsets.UTF_8)
        assertTrue(notice.contains("Saevyrel"))
        assertTrue(notice.contains("GPL-3.0-only"))
        assertTrue(notice.contains("PP-OCRv5"))
        assertTrue(notice.contains("ONNX Runtime"))

        val privacy = File(dir, "PRIVACY.md").readText(Charsets.UTF_8)
        assertTrue(privacy.contains("Saevyrel"))
        assertTrue(privacy.contains("https://github.com/saevyrel/Monertia"))
        assertTrue(privacy.contains("PP-OCRv5"))

        val third = File(dir, "THIRD_PARTY_LICENSES.md").readText(Charsets.UTF_8)
        assertTrue(third.contains("89"))
        assertTrue(third.contains("onnxruntime-android"))
        val tableSection = third.substringAfter("## 运行时依赖", "")
        assertTrue(tableSection.isNotBlank())
        assertFalse(tableSection.contains("com.google.mlkit"))
        assertFalse(tableSection.contains("play-services"))
    }
}
