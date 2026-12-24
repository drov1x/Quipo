package app.quipo.desktop

import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font as PlatformFont
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import java.io.File

/**
 * 颜色令牌。深色 / 浅色两套，来自 Android 同一套 Radix Slate；
 * 语义色（四象限等）两套共用。
 */
private data class InkPalette(
    val bg: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val surfaceHover: Color,
    val outline: Color,
    val ink: Color,
    val muted: Color,
    val faint: Color,
    val statCard: Color
)

// 深色：Radix Slate 暗色（不是纯黑，带一点灰）
private val DarkInk = InkPalette(
    bg = Color(0xFF151517),
    surface = Color(0xFF1D1E21),
    surfaceHigh = Color(0xFF26272B),
    surfaceHover = Color(0xFF2C2D32),
    outline = Color(0xFF3C3F44),
    ink = Color(0xFFEDEEF0),
    muted = Color(0xFFB0B4BA),
    faint = Color(0xFF7E838C),
    statCard = Color(0xFF26272B)
)

// 浅色：Radix Slate 亮色
private val LightInk = InkPalette(
    // K42：仍很浅但略冷的页面底，与纯白卡面拉开一档（旧 F9F9FB 与白卡几乎融在一起）。
    bg = Color(0xFFF3F4F6),
    surface = Color(0xFFFFFFFF),
    surfaceHigh = Color(0xFFF0F0F3),
    surfaceHover = Color(0xFFE8E8EC),
    // 略深一档的冷中性描边：白卡分离靠它而不是模糊阴影。
    outline = Color(0xFFD4D6DD),
    ink = Color(0xFF1C2024),
    muted = Color(0xFF60646C),
    faint = Color(0xFF8B8D98),
    // 右侧白面板里的统计卡用极浅中性填充（不再是白里套白 + 阴影）。
    statCard = Color(0xFFF6F7F9)
)

/** 当前是否浅色主题；由 App 根部根据设置写入。 */
var isLightTheme by mutableStateOf(false)
    private set

fun applyLightTheme(light: Boolean) {
    isLightTheme = light
}

/** SM_LIGHT 调试覆盖最高优先；没有覆盖时用已保存偏好。 */
fun effectiveLightTheme(envOverride: Boolean?, saved: Boolean): Boolean = envOverride ?: saved

/** 外观偏好的持久化值。 */
fun lightThemeMetaValue(light: Boolean): String = if (light) "1" else "0"

object Ink {
    private val p: InkPalette get() = if (isLightTheme) LightInk else DarkInk
    val bg: Color get() = p.bg
    val surface: Color get() = p.surface
    val surfaceHigh: Color get() = p.surfaceHigh
    val surfaceHover: Color get() = p.surfaceHover
    val outline: Color get() = p.outline
    val ink: Color get() = p.ink
    val muted: Color get() = p.muted
    val faint: Color get() = p.faint
    /** 右栏统计卡底色：深色比表面亮一档；浅色用极浅冷中性灰，与 White RightCard 靠边界分离。 */
    val statCard: Color get() = p.statCard

    val q1 = Color(0xFFE5484D) // 重要且紧急
    val q2: Color get() = QuadrantTokens.q2(isLightTheme).accent // 重要不紧急（琥珀）
    val q3: Color get() = QuadrantTokens.q3(isLightTheme).accent // 紧急不重要（蓝）
    val q4: Color get() = QuadrantTokens.q4(isLightTheme).accent // 不重要不紧急

    /** 危险语义（删除/清空/放弃）唯一来源；从当前 colorScheme.error 派生。 */
    val danger: Color get() = if (isLightTheme) LightScheme.error else DarkScheme.error

    /** 危险色作为文字时的可读版本（浅底/深底都 ≥4.5）。 */
    val dangerText: Color get() = dangerTextColor(isLightTheme)

    /** 逾期是状态色，不是“重要且紧急”，也不等于危险。 */
    val overdue: Color get() = overdueColor(isLightTheme)

    /** 非四象限的聚合/“其他”数据色，避免误改 Q4 灰。 */
    val aggregate: Color get() = aggregateColor(isLightTheme)

    val success = Color(0xFF30A46C)
    val warning = Color(0xFFF76B15)
}

/**
 * 深色 / 浅色的基础 scheme：只作为 MaterialTheme 的底子，
 * primary 由用户选择的基础色在 Main.kt 里覆盖。
 * UI 组件一律从 MaterialTheme.colorScheme 取主色，不要再直接引用这里的颜色。
 */
internal val DarkScheme = darkColorScheme(
    primary = Color(0xFF6E56CF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFF291F43),
    onPrimaryContainer = Color(0xFFE2DDFE),
    background = Color(0xFF111113),
    onBackground = Color(0xFFEDEEF0),
    surface = Color(0xFF18191B),
    onSurface = Color(0xFFEDEEF0),
    surfaceVariant = Color(0xFF212225),
    onSurfaceVariant = Color(0xFFB0B4BA),
    outline = Color(0xFF43484E),
    outlineVariant = Color(0xFF363A3F),
    error = DangerRed,
    onError = OnDangerDark,
    errorContainer = Color(0xFF3A1D1F),
    onErrorContainer = Color(0xFFFF8A8F)
)

internal val LightScheme = lightColorScheme(
    primary = Color(0xFF6E56CF),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFF4F0FE),
    onPrimaryContainer = Color(0xFF2F265F),
    background = Color(0xFFF3F4F6),
    onBackground = Color(0xFF1C2024),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF1C2024),
    surfaceVariant = Color(0xFFF0F0F3),
    onSurfaceVariant = Color(0xFF60646C),
    outline = Color(0xFFCDCED6),
    outlineVariant = Color(0xFFD9D9E0),
    error = DangerRed,
    onError = OnDangerDark,
    errorContainer = Color(0xFFFBE9EA),
    onErrorContainer = Color(0xFFB4232A)
)

/** Android 同口径：浅色 14%，深色 26%。 */
fun primaryContainerFor(base: Color, light: Boolean): Color =
    base.copy(alpha = if (light) 0.14f else 0.26f)

/**
 * 字体只在这里定义，全应用统一走 AppType / AppTypography。
 *
 * 换字体不用改代码：把字体文件放到
 *   desktop/src/main/resources/fonts/app-regular.ttf
 *   desktop/src/main/resources/fonts/app-medium.ttf   （可选）
 *   desktop/src/main/resources/fonts/app-bold.ttf     （可选）
 * 或者只放一个 app.ttf 当常规字重。找不到就回退系统无衬线字体（Windows 上是 Segoe UI，
 * 中文由系统字体回退，不会缺字）。
 */
object AppType {
    val family: FontFamily = loadAppFont()

    val display = TextStyle(
        fontFamily = family, fontSize = 30.sp, fontWeight = FontWeight.Bold,
        letterSpacing = (-0.7).sp, lineHeight = 36.sp
    )
    val heroNumber = TextStyle(
        fontFamily = family, fontSize = 27.sp, fontWeight = FontWeight.Bold,
        letterSpacing = (-0.6).sp, lineHeight = 32.sp
    )
    val title = TextStyle(
        fontFamily = family, fontSize = 21.sp, fontWeight = FontWeight.Bold,
        letterSpacing = (-0.3).sp, lineHeight = 27.sp
    )
    val section = TextStyle(
        fontFamily = family, fontSize = 16.sp, fontWeight = FontWeight.SemiBold,
        letterSpacing = (-0.1).sp, lineHeight = 22.sp
    )
    val rowTitle = TextStyle(
        fontFamily = family, fontSize = 15.sp, fontWeight = FontWeight.Medium,
        lineHeight = 21.sp
    )
    val body = TextStyle(
        fontFamily = family, fontSize = 14.sp, fontWeight = FontWeight.Normal,
        lineHeight = 21.sp
    )
    val meta = TextStyle(
        fontFamily = family, fontSize = 12.sp, fontWeight = FontWeight.Normal,
        lineHeight = 17.sp
    )
    val label = TextStyle(
        fontFamily = family, fontSize = 11.sp, fontWeight = FontWeight.Medium,
        letterSpacing = 0.2.sp, lineHeight = 15.sp
    )
    val micro = TextStyle(
        fontFamily = family, fontSize = 10.sp, fontWeight = FontWeight.Medium,
        lineHeight = 14.sp
    )
    val number = TextStyle(
        fontFamily = family, fontSize = 24.sp, fontWeight = FontWeight.Bold,
        letterSpacing = (-0.4).sp, lineHeight = 28.sp
    )
}

val AppTypography = Typography(
    displayLarge = AppType.display,
    headlineMedium = AppType.title,
    titleMedium = AppType.section,
    bodyLarge = AppType.rowTitle,
    bodyMedium = AppType.body,
    labelLarge = AppType.meta,
    labelMedium = AppType.label,
    labelSmall = AppType.micro
)

/** 间距令牌：页面 gutter 等常用值集中在这里，避免每页各写一个 22/26。 */
object Space {
    val pageGutter = 26.dp
    val pageEnd = 22.dp
    val listGutter = 22.dp
    val tight = 4.dp
}

@OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
private fun loadAppFont(): FontFamily {
    val loader = AppType::class.java.classLoader
    fun read(name: String): ByteArray? =
        runCatching { loader.getResourceAsStream("fonts/$name")?.use { it.readBytes() } }.getOrNull()

    val regular = read("app-regular.ttf") ?: read("app.ttf")
    if (regular != null) {
        val dir = runCatching { java.nio.file.Files.createTempDirectory("quipo-font").toFile() }.getOrNull()
        if (dir != null) {
            dir.deleteOnExit()
            fun file(name: String, bytes: ByteArray): File =
                File(dir, name).apply { writeBytes(bytes); deleteOnExit() }
            val regularFile = file("regular.ttf", regular)
            val mediumFile = read("app-medium.ttf")?.let { file("medium.ttf", it) } ?: regularFile
            val semiboldFile = read("app-semibold.ttf")?.let { file("semibold.ttf", it) } ?: mediumFile
            val boldFile = read("app-bold.ttf")?.let { file("bold.ttf", it) } ?: semiboldFile
            return FontFamily(
                PlatformFont(regularFile, FontWeight.Normal),
                PlatformFont(mediumFile, FontWeight.Medium),
                PlatformFont(semiboldFile, FontWeight.SemiBold),
                PlatformFont(boldFile, FontWeight.Bold)
            )
        }
    }

    // 没有自带字体：用系统里最合适的中文无衬线字体
    val available = runCatching {
        java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
    }.getOrNull().orEmpty()
    val preferred = listOf(
        "Microsoft YaHei UI", "Microsoft YaHei", "Segoe UI", "PingFang SC",
        "Noto Sans CJK SC", "Source Han Sans SC"
    )
    val name = preferred.firstOrNull { it in available }
    return if (name != null) FontFamily(name) else FontFamily.SansSerif
}
