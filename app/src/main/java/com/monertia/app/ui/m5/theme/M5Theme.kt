package com.monertia.app.ui.m5.theme

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/**
 * M13 palette.
 * The six user themes share the same paper, text and action roles.
 */
enum class M5Mode(val key: String, val label: String) {
    LIGHT("light", "浅色"), DARK("dark", "深色"), SYSTEM("system", "跟随系统")
}

enum class M5Motion(val key: String, val label: String, val subtitle: String) {
    FULL("full", "完整效果", "下拉铺色、金额与进度缓动"),
    SIMPLE("simple", "轻微过渡", "金额短淡入"),
    STATIC("static", "静态模式", "关闭非必要动画")
}

enum class M5LockPrivacy(val level: Int, val label: String) {
    FULL(0, "完整展示"), STATE_ONLY(1, "仅展示状态"), HIDDEN(2, "完全隐藏");
    companion object {
        fun fromLevel(level: Int): M5LockPrivacy = entries.firstOrNull { it.level == level } ?: STATE_ONLY
    }
}

data class M5ThemeSpec(
    val name: String,
    val hero: Long, val soft: Long, val glow: Long, val brand: Long, val accent: Long,
    val label: Long, val mist: Long, val off: Long,
    val darkHero: Long, val darkSoft: Long, val darkGlow: Long, val darkInk: Long
)

val M5Themes: List<M5ThemeSpec> = listOf(
    M5ThemeSpec("青柠绿", 0xFFCDEE73, 0xFFE6FA99, 0xFF9CE4D4, 0xFF253369, 0xFF454FCB, 0xFF375B30, 0xFFEDF1F9, 0xFFF3FBD9, 0xFF293A65, 0xFF38554D, 0xFF476544, 0xFFDDF5A2),
    M5ThemeSpec("晴空蓝", 0xFF88CCF8, 0xFFCCF3FF, 0xFFB3B8FA, 0xFF173C72, 0xFF235DB0, 0xFF2B4A73, 0xFFE8F0FA, 0xFFEAF8FF, 0xFF1D395B, 0xFF304465, 0xFF325A76, 0xFFA8DBFF),
    M5ThemeSpec("珊瑚橙", 0xFFFFAE98, 0xFFFFE0B3, 0xFFFFBDD3, 0xFF643139, 0xFFA34450, 0xFF673D44, 0xFFF9ECEB, 0xFFFFF1DD, 0xFF51303B, 0xFF6A4246, 0xFF614454, 0xFFFFC4B4),
    M5ThemeSpec("丁香紫", 0xFFC4ACFA, 0xFFEBD8FF, 0xFFA6C9F7, 0xFF432D73, 0xFF6945AD, 0xFF51416A, 0xFFF0EBFA, 0xFFF5EEFF, 0xFF382B5C, 0xFF53406D, 0xFF454B70, 0xFFD4C2FF),
    M5ThemeSpec("碧水绿", 0xFF7DDCC0, 0xFFC7F8DC, 0xFF7ECFDE, 0xFF144E48, 0xFF0E746A, 0xFF24554B, 0xFFE7F4EF, 0xFFECFFF6, 0xFF173F3E, 0xFF30594E, 0xFF315764, 0xFFA2E9D1),
    M5ThemeSpec("琥珀黄", 0xFFFFD067, 0xFFFFEFA6, 0xFFFFB78C, 0xFF55401E, 0xFF965C14, 0xFF674D25, 0xFFFBF1DB, 0xFFFFF6D8, 0xFF4F3A25, 0xFF695030, 0xFF64433A, 0xFFFFE1A1)
)

data class M5Colors(
    val themeIndex: Int,
    val dark: Boolean,
    val name: String,
    // hero family
    val hero: Color, val soft: Color, val glow: Color,
    val heroInk: Color, val heroLabel: Color, val unfilled: Color,
    // brand & accent
    val brand: Color, val accent: Color, val onBrand: Color,
    // paper / ink
    val bg: Color, val surface: Color, val softSurface: Color,
    val ink: Color, val muted: Color, val sub: Color, val line: Color,
    val glass: Color,
    // semantics
    val danger: Color, val positive: Color, val warning: Color,
    val overInk: Color,
    // category icon backgrounds
    val catCoffeeBg: Color, val catCoffeeFg: Color,
    val catShoppingBg: Color, val catShoppingFg: Color,
    val catFoodBg: Color, val catFoodFg: Color,
    val catTransitBg: Color, val catTransitFg: Color,
    // support
    val scrim: Color,
    val widgetNavy: Color
)

fun m5Colors(themeIndex: Int, dark: Boolean): M5Colors {
    val t = M5Themes[themeIndex.coerceIn(0, M5Themes.lastIndex)]
    return if (!dark) M5Colors(
        themeIndex = themeIndex.coerceIn(0, M5Themes.lastIndex), dark = false, name = t.name,
        hero = Color(t.hero), soft = Color(t.soft), glow = Color(t.glow),
        heroInk = Color(t.brand), heroLabel = Color(t.label), unfilled = Color(t.off),
        brand = Color(t.brand), accent = Color(t.accent), onBrand = Color(0xFFFFFFFF),
        bg = Color(0xFFF5F7F6), surface = Color(0xFFFFFFFF), softSurface = Color(t.mist),
        ink = Color(0xFF172943), muted = Color(0xFF53647A), sub = Color(0xFF52627A), line = Color(0xFFE0E7E4),
        glass = Color(0xC7FFFFFF),
        danger = Color(0xFFB1424A), positive = Color(0xFF116D55), warning = Color(0xFF95601C),
        overInk = Color(0xFF972D42),
        catCoffeeBg = Color(0xFFECE8F9), catCoffeeFg = Color(0xFF6757A8),
        catShoppingBg = Color(0xFFE5F0D7), catShoppingFg = Color(0xFF47743D),
        catFoodBg = Color(0xFFFFF0DC), catFoodFg = Color(0xFF8E641F),
        catTransitBg = Color(0xFFE4EEF9), catTransitFg = Color(0xFF3465A0),
        scrim = Color(0x8A0E1B36), widgetNavy = Color(0xFF253369)
    ) else M5Colors(
        themeIndex = themeIndex.coerceIn(0, M5Themes.lastIndex), dark = true, name = t.name,
        hero = Color(t.darkHero), soft = Color(t.darkSoft), glow = Color(t.darkGlow),
        heroInk = Color(t.darkInk), heroLabel = Color(0xFFE2E9F1), unfilled = Color(0x3DFFFFFF),
        brand = Color(t.darkInk), accent = Color(t.darkInk), onBrand = Color(0xFF142033),
        bg = Color(0xFF101820), surface = Color(0xFF192433), softSurface = Color(0xFF25354C),
        ink = Color(0xFFEEF2F6), muted = Color(0xFFA9B6C5), sub = Color(0xFFC1CCD8), line = Color(0xFF324355),
        glass = Color(0xD91D293A),
        danger = Color(0xFFF3949D), positive = Color(0xFF83D5B2), warning = Color(0xFFF3C17B),
        overInk = Color(0xFFFFB2BF),
        catCoffeeBg = Color(0xFF3A3258), catCoffeeFg = Color(0xFFD0BDFC),
        catShoppingBg = Color(0xFF2A4638), catShoppingFg = Color(0xFFB2E0A0),
        catFoodBg = Color(0xFF483827), catFoodFg = Color(0xFFF3CE8B),
        catTransitBg = Color(0xFF293E55), catTransitFg = Color(0xFFA8D2FF),
        scrim = Color(0xB3081220), widgetNavy = Color(0xFF1E2B4D)
    )
}

val LocalM5Colors = staticCompositionLocalOf { m5Colors(0, false) }

val M5Typography = Typography(
    displayLarge = TextStyle(fontSize = 55.sp, lineHeight = 63.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1.8).sp),
    headlineLarge = TextStyle(fontSize = 30.sp, lineHeight = 38.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.6).sp),
    headlineMedium = TextStyle(fontSize = 23.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    headlineSmall = TextStyle(fontSize = 19.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.3).sp),
    titleLarge = TextStyle(fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold),
    titleSmall = TextStyle(fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold),
    bodyLarge = TextStyle(fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 13.sp, lineHeight = 19.sp, fontWeight = FontWeight.Normal),
    bodySmall = TextStyle(fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Bold),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold),
    labelSmall = TextStyle(fontSize = 10.5.sp, lineHeight = 14.sp, fontWeight = FontWeight.SemiBold)
)

@Composable
fun M5Theme(
    themeIndex: Int,
    mode: M5Mode,
    content: @Composable () -> Unit
) {
    val systemDark = isSystemInDarkTheme()
    val dark = when (mode) {
        M5Mode.LIGHT -> false
        M5Mode.DARK -> true
        M5Mode.SYSTEM -> systemDark
    }
    val colors = m5Colors(themeIndex, dark)
    val scheme = if (dark) darkColorScheme(
        primary = colors.brand, onPrimary = colors.onBrand, secondary = colors.accent, onSecondary = colors.onBrand,
        background = colors.bg, onBackground = colors.ink, surface = colors.surface, onSurface = colors.ink,
        surfaceVariant = colors.softSurface, onSurfaceVariant = colors.sub, outline = colors.line,
        error = colors.danger, onError = Color.White
    ) else lightColorScheme(
        primary = colors.brand, onPrimary = colors.onBrand, secondary = colors.accent, onSecondary = colors.onBrand,
        background = colors.bg, onBackground = colors.ink, surface = colors.surface, onSurface = colors.ink,
        surfaceVariant = colors.softSurface, onSurfaceVariant = colors.sub, outline = colors.line,
        error = colors.danger, onError = Color.White
    )
    CompositionLocalProvider(LocalM5Colors provides colors) {
        MaterialTheme(colorScheme = scheme, typography = M5Typography, content = content)
    }
}

/**
 * Persisted M5 appearance/system preferences. Business state (hide amounts, receipts) stays in the repository;
 * these are presentation-only preferences and are read by notifications/widgets from the same source.
 */
object M5Prefs {
    private const val FILE = "monertia_m5_prefs"
    private const val K_THEME = "theme_index"
    private const val K_MODE = "display_mode"
    private const val K_MOTION = "motion"
    private const val K_LOCK_PRIVACY = "lock_privacy"

    private var prefs: SharedPreferences? = null
    var themeIndex by mutableIntStateOf(0)
        private set
    var mode by mutableStateOf(M5Mode.LIGHT)
        private set
    var keepPull by mutableStateOf(false)
        private set
    var motion by mutableStateOf(M5Motion.FULL)
        private set
    var lockPrivacy by mutableStateOf(M5LockPrivacy.STATE_ONLY)
        private set

    fun init(context: Context) {
        if (prefs != null) return
        val p = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        prefs = p
        themeIndex = p.getInt(K_THEME, 0).coerceIn(0, M5Themes.lastIndex)
        // Old builds defaulted to LIGHT without writing a key. Keep existing ledgers unchanged.
        val saved = p.getString(K_MODE, null)
        mode = M5Mode.entries.firstOrNull { it.key == saved }
            ?: if (context.getDatabasePath("monertia.db").exists()) M5Mode.LIGHT else M5Mode.SYSTEM
        if (saved == null) p.edit().putString(K_MODE, mode.key).apply()
        keepPull = p.getBoolean("keep_pull", false)
        motion = M5Motion.entries.firstOrNull { it.key == p.getString(K_MOTION, M5Motion.FULL.key) } ?: M5Motion.FULL
        lockPrivacy = M5LockPrivacy.fromLevel(p.getInt(K_LOCK_PRIVACY, M5LockPrivacy.STATE_ONLY.level))
    }

    fun updateTheme(index: Int) {
        themeIndex = index.coerceIn(0, M5Themes.lastIndex)
        prefs?.edit()?.putInt(K_THEME, themeIndex)?.apply()
    }

    fun updateMode(value: M5Mode) {
        mode = value
        prefs?.edit()?.putString(K_MODE, value.key)?.apply()
    }

    fun updateKeepPull(value: Boolean) {
        keepPull = value
        prefs?.edit()?.putBoolean("keep_pull", value)?.apply()
    }

    fun syncLaunchMode(context: Context) {
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            val manager = context.getSystemService(android.app.UiModeManager::class.java) ?: return
            try {
                manager.setApplicationNightMode(when (mode) {
                    M5Mode.LIGHT -> android.app.UiModeManager.MODE_NIGHT_NO
                    M5Mode.DARK -> android.app.UiModeManager.MODE_NIGHT_YES
                    M5Mode.SYSTEM -> android.app.UiModeManager.MODE_NIGHT_AUTO
                })
            } catch (_: RuntimeException) {
                // ROMs may refuse app-specific night mode. Never block opening the ledger.
            }
        }
    }

    fun updateMotion(value: M5Motion) {
        motion = value
        prefs?.edit()?.putString(K_MOTION, value.key)?.apply()
    }

    fun updateLockPrivacy(value: M5LockPrivacy) {
        lockPrivacy = value
        prefs?.edit()?.putInt(K_LOCK_PRIVACY, value.level)?.apply()
    }
}
