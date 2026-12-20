package com.monertia.app.ui.m5.screens

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LegalMarkdownTest {

    @Test
    fun parsesPrivacyAndThirdPartyMarkdownWithoutRawMarkers() {
        val candidates = listOf(File("src/main/assets/legal"), File("app/src/main/assets/legal"))
        val dir = candidates.firstOrNull { it.isDirectory } ?: error("找不到 assets/legal 目录")

        val privacyRaw = File(dir, "PRIVACY.md").readText(Charsets.UTF_8)
        val privacyBlocks = parseLegalMarkdown(privacyRaw)
        assertTrue(privacyBlocks.any { it is LegalBlock.Heading && it.level == 1 && it.text == "Monertia 隐私政策" })
        assertTrue(privacyBlocks.any { it is LegalBlock.Heading && it.level == 2 })
        assertTrue(privacyBlocks.any { it is LegalBlock.Bullet })
        privacyBlocks.forEach { block ->
            val texts = when (block) {
                is LegalBlock.Heading -> listOf(block.text)
                is LegalBlock.Paragraph -> listOf(block.text)
                is LegalBlock.Bullet -> listOf(block.text)
                is LegalBlock.Table -> block.headers + block.rows.flatten()
                LegalBlock.Divider -> emptyList()
            }
            texts.forEach { raw ->
                val rendered = formatInlineMarkdown(raw, Color.Black, Color.Black, Color.Transparent).text
                assertFalse("不应残留 **: $rendered", rendered.contains("**"))
                assertFalse("不应残留 `: $rendered", rendered.contains("`"))
            }
        }
        val nested = formatInlineMarkdown("**加密备份（`.mnbackup`）**：仅导出时生成", Color.Black, Color.Black, Color.Transparent).text
        assertEquals("加密备份（.mnbackup）：仅导出时生成", nested)
        assertTrue(privacyRaw.contains("IP 地址"))
        assertTrue(privacyRaw.contains("7 天"))
        assertFalse(privacyRaw.contains("allowBackup="))

        val thirdRaw = File(dir, "THIRD_PARTY_LICENSES.md").readText(Charsets.UTF_8)
        val thirdBlocks = parseLegalMarkdown(thirdRaw)
        val tables = thirdBlocks.filterIsInstance<LegalBlock.Table>()
        assertEquals("应包含资源与运行时依赖两张表", 2, tables.size)
        val depTable = tables.last()
        assertEquals(3, depTable.headers.size)
        assertEquals(89, depTable.rows.size)
        assertFalse(thirdRaw.contains("com.google.mlkit"))
        assertFalse(thirdRaw.contains("play-services"))
        assertFalse(thirdRaw.contains("IzzyOnDroid"))
        assertFalse(thirdRaw.contains("F-Droid"))
    }
}
