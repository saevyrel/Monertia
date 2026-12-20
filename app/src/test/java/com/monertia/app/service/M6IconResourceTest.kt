package com.monertia.app.service

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M6 icon / theme / widget resource contract (pure JVM; parses the checked-in res XML, no Android runtime).
 *
 * Locks the icon-BC implementation into the repo so a later edit cannot silently regress to the old green
 * background + black M or to a mismatched notification icon:
 * - adaptive background: full-bleed #edff9d -> #cefa73 -> #72e2cc gradient (no rounded corners, no disc);
 * - adaptive foreground: folded-wallet M #1e3268 + fold flap #526FB0, safe-zone corrected for 108dp;
 * - monochrome layer: same silhouette, merged flap; both mipmap entries reference all three layers;
 * - ic_stat: the same folded-wallet silhouette in white, 24dp viewport;
 * - ic_m5_mark: new brand glyph (in-app wordmark + widget defaults);
 * - legacy drawable/ic_launcher.xml: new full-colour tile, no #C6F24E / black M;
 * - manifest + values/themes + values-v31/themes reference the new adaptive icon (launcher + splash);
 * - widget_today: real TextViews + only the tiny brand mark + bar ImageViews, navy card background.
 *
 * Note: these are resource-level assertions only. Whether the launcher / system notification shade actually
 * picks these assets up must be verified on a device/emulator (see deliverables/m6/notes/surfaces.md).
 */
class M6IconResourceTest {

    private val resDir: File by lazy {
        listOf("src/main/res", "app/src/main/res", "../app/src/main/res")
            .map { File(it) }
            .firstOrNull { it.isDirectory }
            ?: error("res directory not found from ${File(".").absolutePath}")
    }

    private fun res(relative: String): String {
        val f = File(resDir, relative)
        assertTrue("missing resource ${f.path}", f.isFile)
        return f.readText()
    }

    private fun manifest(): String = listOf("src/main/AndroidManifest.xml", "app/src/main/AndroidManifest.xml", "../app/src/main/AndroidManifest.xml")
        .map { File(it) }
        .firstOrNull { it.isFile }
        ?.readText()
        ?: error("AndroidManifest.xml not found")

    private val NEW_MAIN_PATH = "M6 86V26Q6 14 18 14H29L52 38 40 56 27 43V75Z M32 86 68 21Q72 14 80 14H94V74Q94 77 91 79L73 89V46L51 86Z"
    private val NEW_FLAP_PATH = "M32 86 54 46 66 59 51 86Z"
    private val OLD_MARK_PATH = "M8 89V26Q8 13 20 13H31L55 39 41 57 29 44V78Z"

    // ---------------------------------------------------------------- adaptive icon (icon-BC)

    @Test fun launcherBackgroundIsFullBleedLimeToMintGradientWithNoDisc() {
        val bg = res("drawable/ic_launcher_background.xml")
        // Full-bleed 108dp canvas: no rounded corners and no translucent disc overlay.
        assertTrue("background must fill 108x108 edge to edge", bg.contains("M0,0h108v108h-108z"))
        assertTrue(bg.contains("android:width=\"108dp\""))
        // icon-BC gradient stops (#edff9d -> #cefa73 -> #72e2cc).
        assertTrue(bg.contains("#FFEDFF9D"))
        assertTrue(bg.contains("#FFC9FA83"))
        assertTrue(bg.contains("#FF61DDC8"))
        assertTrue("diagonal linear gradient", bg.contains("android:startX=\"0\"") && bg.contains("android:endX=\"108\""))
        // Old M5 base (dark navy + translucent disc) is retired.
        for (old in listOf("34478A", "253369", "17234A", "14CDEE73", "m-44", "a44,44")) {
            assertFalse("old background artefact '$old' must be gone", bg.contains(old, ignoreCase = true))
        }
        assertFalse(bg.contains("C6F24E", ignoreCase = true))
    }

    @Test fun launcherForegroundUsesFoldedWalletMWithSafeZoneTransform() {
        val fg = res("drawable/ic_launcher_foreground.xml")
        assertTrue("folded-wallet M main path (icon-BC)", fg.contains(NEW_MAIN_PATH))
        assertTrue("fold flap path (#526FB0)", fg.contains(NEW_FLAP_PATH))
        assertTrue("main fill #1e3268", fg.contains("#FF1E3268"))
        assertTrue("flap fill #526FB0", fg.contains("#FF526FB0"))
        // M7 optical inset: glyph bounds x=33.32..74.68, y=36.38..71.63 on the 108dp adaptive canvas.
        assertTrue("safe-zone translateX 30.5", fg.contains("android:translateX=\"30.5\""))
        assertTrue("safe-zone translateY 29.8", fg.contains("android:translateY=\"29.8\""))
        assertTrue("safe-zone scale 0.47", fg.contains("android:scaleX=\"0.47\"") && fg.contains("android:scaleY=\"0.47\""))
        assertTrue("108dp adaptive canvas", fg.contains("android:width=\"108dp\"") && fg.contains("android:viewportWidth=\"108\""))
        assertFalse("old B mark path must not be used by the launcher foreground", fg.contains(OLD_MARK_PATH))
        assertFalse(fg.contains("C6F24E", ignoreCase = true))
    }

    @Test fun monochromeLayerMergesFlapAndBothMipmapsReferenceAllLayers() {
        val mono = res("drawable/ic_launcher_monochrome.xml")
        assertTrue(mono.contains(NEW_MAIN_PATH))
        assertTrue(mono.contains(NEW_FLAP_PATH))
        assertTrue("monochrome layer is a single tintable colour", mono.contains("#FFFFFFFF"))
        assertFalse("monochrome must not keep the two-tone fold colours", mono.contains("#FF1E3268") || mono.contains("#FF526FB0"))
        assertTrue(mono.contains("android:translateX=\"30.5\"") && mono.contains("android:scaleX=\"0.47\""))

        for (mip in listOf("mipmap-anydpi-v26/monertia_fold.xml", "mipmap-anydpi-v26/ic_launcher.xml", "mipmap-anydpi-v26/ic_launcher_round.xml")) {
            val x = res(mip)
            assertTrue("$mip background", x.contains("<background android:drawable=\"@drawable/ic_launcher_background\""))
            assertTrue("$mip foreground", x.contains("<foreground android:drawable=\"@drawable/ic_launcher_foreground\""))
            assertTrue("$mip monochrome", x.contains("<monochrome android:drawable=\"@drawable/ic_launcher_monochrome\""))
            assertFalse("$mip must not point monochrome at the two-tone foreground", x.contains("<monochrome android:drawable=\"@drawable/ic_launcher_foreground\""))
        }
    }

    // ---------------------------------------------------------------- notification small icon + in-app mark

    @Test fun smallIconIsTheSameFoldedWalletSilhouetteInWhite() {
        val stat = res("drawable/ic_stat_fold.xml")
        assertTrue(stat.contains(NEW_MAIN_PATH))
        assertTrue(stat.contains(NEW_FLAP_PATH))
        assertTrue("white silhouette for status bar tinting", stat.contains("#FFFFFFFF"))
        assertTrue("24dp small icon", stat.contains("android:width=\"24dp\"") && stat.contains("android:viewportWidth=\"24\""))
        assertFalse("old B mark path must not be used by ic_stat", stat.contains(OLD_MARK_PATH))
        // ic_stat draws exactly the foreground path + merged flap, so the shapes cannot drift apart.
        val fg = res("drawable/ic_launcher_foreground.xml")
        assertTrue("foreground carries the same main path", fg.contains(NEW_MAIN_PATH))
        assertTrue("foreground carries the same flap path", fg.contains(NEW_FLAP_PATH))
        assertTrue("small icon has a centring group", stat.contains("android:translateX=") && stat.contains("android:scaleX="))
    }

    @Test fun inAppMarkAndLegacyLauncherVectorUseTheNewBrandGlyph() {
        val mark = res("drawable/ic_m5_mark.xml")
        assertTrue(mark.contains(NEW_MAIN_PATH))
        assertTrue(mark.contains(NEW_FLAP_PATH))
        assertFalse("old B mark path must not remain in ic_m5_mark", mark.contains(OLD_MARK_PATH))

        // Legacy non-adaptive drawable/ic_launcher.xml: new full-colour tile, old green/black M fully retired.
        val legacy = res("drawable/ic_launcher.xml")
        assertTrue(legacy.contains(NEW_MAIN_PATH))
        assertTrue(legacy.contains("#FFEDFF9D") && legacy.contains("#FFC9FA83") && legacy.contains("#FF61DDC8"))
        assertTrue(legacy.contains("#FF1E3268") && legacy.contains("#FF526FB0"))
        assertFalse("old green background #C6F24E must be gone", legacy.contains("C6F24E", ignoreCase = true))
        assertFalse("old black M fill must be gone", legacy.contains("#08080C", ignoreCase = true) || legacy.contains("#FF08080C", ignoreCase = true))
        assertFalse("old black M path must be gone", legacy.contains(OLD_MARK_PATH))
    }

    // ---------------------------------------------------------------- manifest / themes / splash

    @Test fun manifestAndThemesReferenceTheNewAdaptiveIcon() {
        val m = manifest()
        assertTrue(m.contains("android:icon=\"@mipmap/monertia_fold\""))
        assertTrue(m.contains("android:roundIcon=\"@mipmap/monertia_fold\""))
        assertFalse(m.contains("C6F24E", ignoreCase = true))

        val base = res("values/themes.xml")
        assertTrue("base theme kept behind a reusable base style", base.contains("""name="MonertiaBase" parent="@android:style/Theme.Material.NoActionBar""""))
        assertTrue(base.contains("""name="Theme.Monertia" parent="@style/MonertiaBase""""))

        val v31 = res("values-v31/themes.xml")
        assertTrue(v31.contains("""name="Theme.Monertia" parent="@style/MonertiaBase""""))
        assertTrue("Android 12+ splash background", v31.contains("android:windowSplashScreenBackground"))
        assertTrue("dedicated splash glyph", v31.contains("android:windowSplashScreenAnimatedIcon\">@drawable/m71_splash<"))
        assertFalse("no old icon in splash", v31.contains("@drawable/ic_launcher<"))
    }

    @Test fun optionalTelephonyAndPrivateLedgerTransferRules() {
        val manifest = manifest()
        assertTrue(manifest.contains("""android:name="android.hardware.telephony" android:required="false""""))
        assertTrue(manifest.contains("""android:allowBackup="false""""))
        assertTrue(manifest.contains("""android:fullBackupContent="false""""))
        assertTrue(manifest.contains("""android:dataExtractionRules="@xml/data_extraction_rules""""))
        val rules = res("xml/data_extraction_rules.xml")
        for (mode in listOf("cloud-backup", "device-transfer")) {
            val section = rules.substringAfter("<$mode>").substringBefore("</$mode>")
            assertTrue(rules.contains("<$mode>") && rules.contains("</$mode>"))
            for (domain in listOf("root", "file", "database", "sharedpref", "external",
                "device_root", "device_file", "device_database", "device_sharedpref")) {
                assertTrue("$mode must exclude $domain", section.contains(
                    """<exclude domain="$domain" path="." />"""))
            }
        }
    }

    @Test fun widgetSizingKeepsFallbackAndAndroid12Overrides() {
        for (name in listOf("today", "credit", "runway")) {
            val file = "widget_${name}_info.xml"
            val legacy = res("xml/$file")
            val modern = res("xml-v31/$file")
            for (attr in listOf("targetCellWidth", "targetCellHeight", "maxResizeWidth", "maxResizeHeight")) {
                assertFalse(legacy.contains("android:$attr="))
                assertTrue(modern.contains("android:$attr="))
            }
            assertTrue(legacy.contains("android:minResizeWidth="))
            assertTrue(legacy.contains("android:minResizeHeight="))
            assertEquals(legacy.lines(), modern.lines().filterNot {
                it.contains("android:targetCell") || it.contains("android:maxResize")
            })
        }
    }

    // ---------------------------------------------------------------- widget resource contract

    @Test
    fun todayWidgetIsNativeTextViewsWithNavyCardAndOnlyTinyBitmaps() {
        val layout = res("layout/widget_today.xml")
        for (name in listOf("today", "credit", "runway")) {
            val xml = res("layout/widget_$name.xml")
            assertTrue(xml.contains("@+id/brand_mark"))
            assertFalse(xml.contains("brand_name"))
            assertFalse(xml.contains("android:text=\"Monertia\""))
        }
        // Native text views for every piece of copy (no whole-card bitmap).
        for (id in listOf("brand_mark", "brand_time", "tv_eyebrow", "tv_state", "tv_currency", "tv_amount", "bar", "tv_used", "tv_quota", "tv_foot")) {
            assertTrue("widget_today must contain @+id/$id", layout.contains("@+id/$id"))
        }
        assertTrue("row_meta hosts 今日已花 / 参考额度", layout.contains("@+id/row_meta"))
        assertEquals("only the brand mark and the bar may be ImageViews", 2, Regex("<ImageView").findAll(layout).count())
        assertEquals("eight real TextViews", 8, Regex("<TextView").findAll(layout).count())
        // M6 brand navy card (icon-C navy), not the old lime gradient / old placeholder.
        assertTrue(layout.contains("android:background=\"@drawable/m6_widget_bg_today_navy\""))
        assertFalse(layout.contains("m6_widget_bg_today_light"))
        assertFalse(layout.contains("widget_placeholder"))
        // Default colours match the navy card: white mark / amount, light meta text.
        assertTrue(layout.contains("""android:src="@drawable/widget_today_mark""""))
        val whiteMark = res("drawable/widget_today_mark.xml")
        assertTrue(whiteMark.contains("""android:fillColor="#FFFFFFFF""""))
        fun glyph(xml: String): List<String> {
            val attr = Regex("""android:(viewportWidth|viewportHeight|pathData)="([^"]+)"""")
            return attr.findAll(xml).map { it.value }.toList()
        }
        val expected = glyph(res("drawable/ic_m5_mark.xml"))
        assertEquals(3, expected.size)
        assertEquals(expected, glyph(whiteMark))

        val navy = res("drawable/m6_widget_bg_today_navy.xml")
        assertTrue(navy.contains("#FF314681") && navy.contains("#FF223569") && navy.contains("#FF132344"))
        assertTrue("rounded 22dp card", navy.contains("android:radius=\"22dp\""))
        val navyDark = res("drawable/m6_widget_bg_today_navy_dark.xml")
        assertTrue(navyDark.contains("#FF2B3F76") && navyDark.contains("#FF1D2E5C") && navyDark.contains("#FF101C3A"))
    }

    @Test
    fun widgetDescriptionsUseM6WordingNotOldOverBudgetCopy() {
        val strings = res("values/m5_surface_strings.xml")
        assertTrue("4x2 today description mentions 今日已花 / 参考额度", strings.contains("今日已花与参考额度"))
        assertTrue("picker description mentions 今天已超出", strings.contains("今天已超出"))
        assertFalse("old 已用与今日额度 wording retired", strings.contains("已用与今日额度"))
        assertFalse("old 今日已超支 wording retired in widget descriptions", strings.contains("今日已超支"))
    }

    // ---------------------------------------------------------------- M6.1 preview page copy cleanup (user重点6)

    @Test
    fun systemSurfacesPageIsPreviewOnlyWithoutDesignComparisonOrDevJargon() {
        val src = listOf(
            "src/main/java/com/monertia/app/ui/m5/screens/M6SystemSurfacesScreen.kt",
            "app/src/main/java/com/monertia/app/ui/m5/screens/M6SystemSurfacesScreen.kt",
            "../app/src/main/java/com/monertia/app/ui/m5/screens/M6SystemSurfacesScreen.kt"
        ).map { File(it) }.firstOrNull { it.isFile }?.readText()
            ?: error("M6SystemSurfacesScreen.kt not found from ${File(".").absolutePath}")

        // Only inspect user-visible string literals in code: strip block/line comments first, because the
        // KDoc legitimately names the retired wording it documents.
        val code = src
            .replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("(?m)//.*$"), "")
        val literals = Regex("\"([^\"\\\\]*(?:\\\\.[^\"\\\\]*)*)\"").findAll(code)
            .map { it.groupValues[1] }.filter { it.isNotBlank() }.toList()
        val all = literals.joinToString("\n")

        // The page is an in-app preview, not a design-candidate wall: no B/C/B+C comparison, no "对照稿".
        for (banned in listOf("B · 青柠", "C · 折叠", "B+C", "对照稿", "候选", "比稿", "小尺寸圆角", "圆形遮罩")) {
            assertFalse("design-comparison wording '$banned' must not appear in user-visible strings", all.contains(banned))
        }
        // No developer / acceptance jargon in the production settings page.
        for (banned in listOf("drawable", "幂等", "验收", "演示", "原生文字", "原生模板", "采集设置", "通知频道", "通知与图标", "实测")) {
            assertFalse("dev/acceptance wording '$banned' must not appear in user-visible strings", all.contains(banned))
        }
        // The page says what it is: a preview, with real notifications / lock screen / widgets decided by the system.
        assertTrue("page title is 通知与预览", literals.contains("通知与预览"))
        assertTrue("sections marked 应用内预览", literals.contains("应用内预览"))
        assertTrue("current icon note mentions OEM cropping", literals.any { it.contains("系统桌面会按机型裁切") })
        assertTrue("page states it is not a real-device result", literals.any { it.contains("不代表真机上的实际显示效果") })
        assertTrue("lock-screen note mentions real lock screen decided by system", literals.any { it.contains("真实锁屏由手机系统与机型决定") })
        // Final-page shortcut labels are human words, not internal ones.
        assertTrue("shortcut 自动记账", literals.contains("自动记账"))
        assertTrue("shortcut 查看账本", literals.contains("查看账本"))
    }
}
