package app.quipo.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 配色来自 Radix Colors（MIT），映射关系见 docs/COLOR-SYSTEM.md：
 * 中性 = Slate，品牌 = Violet，四象限 = Red / Blue / Amber / Slate，休息 = Teal。
 *
 * 视觉取向：大圆角、无描边（靠底色差与投影分层）、实心彩色徽章、一处品牌渐变。
 */

// ---------------- 间距 ----------------

object Space {
    val xxs = 2.dp
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 20.dp
    val xxl = 24.dp
    val xxxl = 32.dp

    val pageGutter = 16.dp
    /** 所有页面标题的统一上边距与行高 */
    val pageTop = 8.dp
    val titleRowHeight = 48.dp
    val listBottom = 84.dp
    val rowMinHeight = 64.dp
    val rowPaddingV = 12.dp
    val touchMin = 44.dp
    val buttonHeight = 48.dp
}

val CardShape = RoundedCornerShape(ComponentGeometry.taskCard)
val ButtonShape = RoundedCornerShape(18.dp)
val HeroShape = RoundedCornerShape(30.dp)

// ---------------- Radix 色板速查 ----------------

private object Radix {
    // Slate
    const val slate1 = 0xFFFCFCFD.toInt()
    const val slate2 = 0xFFF9F9FB.toInt()
    const val slate3 = 0xFFF0F0F3.toInt()
    const val slate4 = 0xFFE8E8EC.toInt()
    const val slate6 = 0xFFD9D9E0.toInt()
    const val slate7 = 0xFFCDCED6.toInt()
    const val slate11 = 0xFF60646C.toInt()
    const val slate12 = 0xFF1C2024.toInt()

    const val slate1Dark = 0xFF111113.toInt()
    const val slate2Dark = 0xFF18191B.toInt()
    const val slate3Dark = 0xFF212225.toInt()
    const val slate4Dark = 0xFF272A2D.toInt()
    const val slate6Dark = 0xFF363A3F.toInt()
    const val slate7Dark = 0xFF43484E.toInt()
    const val slate11Dark = 0xFFB0B4BA.toInt()
    const val slate12Dark = 0xFFEDEEF0.toInt()

    // Violet
    const val violet3 = 0xFFF4F0FE.toInt()
    const val violet9 = 0xFF6E56CF.toInt()
    const val violet11 = 0xFF6550B9.toInt()
    const val violet12 = 0xFF2F265F.toInt()

    const val violet3Dark = 0xFF291F43.toInt()
    const val violet10Dark = 0xFF7D66D9.toInt()
    const val violet11Dark = 0xFFBAA7FF.toInt()
    const val violet12Dark = 0xFFE2DDFE.toInt()

    // Teal
    const val teal3 = 0xFFE0F8F3.toInt()
    const val teal9 = 0xFF12A594.toInt()
    const val teal11 = 0xFF008573.toInt()
    const val teal12 = 0xFF0D3D38.toInt()

    const val teal3Dark = 0xFF0D2D2A.toInt()
    const val teal10Dark = 0xFF0EB39E.toInt()
    const val teal11Dark = 0xFF0BD8B6.toInt()
    const val teal12Dark = 0xFFADF0DD.toInt()

    // Red（错误态）
    const val red3 = 0xFFFEEBEC.toInt()
    const val red9 = 0xFFE5484D.toInt()
    const val red11 = 0xFFCE2C31.toInt()
    const val red3Dark = 0xFF3B1219.toInt()
    const val red9Dark = 0xFFE5484D.toInt()
    const val red11Dark = 0xFFFF9592.toInt()

    // Blue
    const val blue9 = 0xFF0090FF.toInt()
}

// ---------------- 渐变 ----------------

/** 品牌渐变由基础色派生，见 [ScheduleTheme] 的 provide。 */
val LocalBrandGradient = staticCompositionLocalOf<Brush> {
    Brush.linearGradient(listOf(Color(Radix.violet9), Color(Radix.blue9)))
}

val BrandGradient: Brush
    @Composable get() = LocalBrandGradient.current

val RestGradient: Brush
    @Composable get() = Brush.linearGradient(
        listOf(Color(Radix.teal9), Color(Radix.teal11Dark))
    )

// ---------------- 字体 ----------------

private fun base(
    size: Int,
    line: Int,
    weight: FontWeight = FontWeight.Normal,
    tracking: TextUnit = 0.sp
) = TextStyle(
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = weight,
    letterSpacing = tracking,
    platformStyle = PlatformTextStyle(includeFontPadding = false)
)

val AppTypography = Typography(
    displaySmall = base(34, 40, FontWeight.Bold, (-0.6).sp),
    headlineSmall = base(24, 32, FontWeight.SemiBold),
    titleLarge = base(20, 28, FontWeight.SemiBold),
    titleMedium = base(16, 24, FontWeight.SemiBold),
    titleSmall = base(14, 20, FontWeight.SemiBold),
    bodyLarge = base(16, 24, FontWeight.Medium),
    bodyMedium = base(14, 22),
    labelLarge = base(14, 20, FontWeight.Medium),
    labelMedium = base(12, 18),
    labelSmall = base(11, 14, FontWeight.Medium),
    displayMedium = base(52, 58, FontWeight.SemiBold, (-1).sp)
        .copy(fontFeatureSettings = "tnum")
)

val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(18.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(24.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

// ---------------- 配色 ----------------

private val LightColors = lightColorScheme(
    primary = Color(Radix.violet9),
    onPrimary = Color.White,
    primaryContainer = Color(Radix.violet3),
    onPrimaryContainer = Color(Radix.violet12),
    secondary = Color(Radix.slate11),
    onSecondary = Color.White,
    secondaryContainer = Color(Radix.slate3),
    onSecondaryContainer = Color(Radix.slate12),
    tertiary = Color(Radix.teal9),
    onTertiary = Color.White,
    tertiaryContainer = Color(Radix.teal3),
    onTertiaryContainer = Color(Radix.teal12),
    error = Color(Radix.red9),
    onError = Color.White,
    errorContainer = Color(Radix.red3),
    onErrorContainer = Color(Radix.red11),
    background = Color(Radix.slate2),
    onBackground = Color(Radix.slate12),
    surface = Color.White,
    onSurface = Color(Radix.slate12),
    surfaceVariant = Color(Radix.slate3),
    onSurfaceVariant = Color(Radix.slate11),
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(Radix.slate1),
    surfaceContainer = Color(Radix.slate2),
    surfaceContainerHigh = Color(Radix.slate3),
    surfaceContainerHighest = Color(Radix.slate4),
    outline = Color(Radix.slate7),
    outlineVariant = Color(Radix.slate6),
    inverseSurface = Color(Radix.slate12),
    inverseOnSurface = Color(Radix.slate1),
    inversePrimary = Color(Radix.violet10Dark),
    surfaceTint = Color(Radix.violet9),
    scrim = Color.Black
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8B7BF0),           // violet-9 提亮，兼顾文字与实心填充
    onPrimary = Color.White,
    primaryContainer = Color(Radix.violet3Dark),
    onPrimaryContainer = Color(Radix.violet12Dark),
    secondary = Color(Radix.slate11Dark),
    onSecondary = Color(Radix.slate1Dark),
    secondaryContainer = Color(Radix.slate3Dark),
    onSecondaryContainer = Color(Radix.slate12Dark),
    tertiary = Color(Radix.teal10Dark),
    onTertiary = Color(0xFF00382F),
    tertiaryContainer = Color(Radix.teal3Dark),
    onTertiaryContainer = Color(Radix.teal12Dark),
    error = Color(Radix.red9Dark),
    onError = Color.White,
    errorContainer = Color(Radix.red3Dark),
    onErrorContainer = Color(Radix.red11Dark),
    background = Color(Radix.slate1Dark),
    onBackground = Color(Radix.slate12Dark),
    surface = Color(Radix.slate2Dark),
    onSurface = Color(Radix.slate12Dark),
    surfaceVariant = Color(Radix.slate3Dark),
    onSurfaceVariant = Color(Radix.slate11Dark),
    surfaceContainerLowest = Color(0xFF0C0C0E),
    surfaceContainerLow = Color(0xFF151517),
    surfaceContainer = Color(Radix.slate3Dark),
    surfaceContainerHigh = Color(Radix.slate4Dark),
    surfaceContainerHighest = Color(0xFF2E3135),
    outline = Color(Radix.slate7Dark),
    outlineVariant = Color(Radix.slate6Dark),
    inverseSurface = Color(Radix.slate12Dark),
    inverseOnSurface = Color(Radix.slate1Dark),
    inversePrimary = Color(Radix.violet9),
    surfaceTint = Color(Radix.violet11Dark),
    scrim = Color.Black
)

@Composable
fun ScheduleTheme(
    baseColorIndex: Int = 5,
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    // 主色由设置决定；四象限等语义色不跟着变
    val base = ListPalette.color(baseColorIndex)
    val onBase = ListPalette.textOn(baseColorIndex)
    // 选中容器 = 主色压到 surface 上（浅 14% / 深 26%）；前景再按对比度校正，
    // 保证亮色（琥珀黄/青绿等）上的选中态小字也 ≥4.5:1（M-GLB-05/06）。
    val surface = if (darkTheme) DarkColors.surface else LightColors.surface
    val container = SelectedTokens.container(base, surface, darkTheme)
    val onContainer = SelectedTokens.content(base, container)

    val scheme = if (darkTheme) {
        DarkColors.copy(
            primary = base,
            onPrimary = onBase,
            primaryContainer = container,
            onPrimaryContainer = onContainer,
            inversePrimary = base,
            surfaceTint = base
        )
    } else {
        LightColors.copy(
            primary = base,
            onPrimary = onBase,
            primaryContainer = container,
            onPrimaryContainer = onContainer,
            inversePrimary = base,
            surfaceTint = base
        )
    }

    MaterialTheme(
        colorScheme = scheme,
        typography = AppTypography,
        shapes = AppShapes
    ) {
        CompositionLocalProvider(
            LocalBrandGradient provides Brush.linearGradient(ListPalette.gradientStops(baseColorIndex)),
            content = content
        )
    }
}
