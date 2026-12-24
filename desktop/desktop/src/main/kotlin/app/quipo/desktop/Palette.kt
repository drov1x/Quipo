package app.quipo.desktop

import androidx.compose.ui.graphics.Color

/**
 * 与 Android `ListPalette` 完全一致的 19 色。
 * 基础色由设置页选择；品牌渐变由基础色 HSV 色相 +36° 派生。
 */
object Palette {

    private val colors = listOf(
        0xFF6E56CF, // violet
        0xFF0090FF, // blue
        0xFF3E63DD, // indigo
        0xFF3AB7DA, // sky
        0xFF00A2C7, // cyan
        0xFF29A383, // jade
        0xFF12A594, // teal
        0xFF30A46C, // green
        0xFF46A758, // grass
        0xFF8DC63F, // lime
        0xFFFFC53D, // amber
        0xFFF76B15, // orange
        0xFFAD7F58, // brown
        0xFFE5484D, // red
        0xFFD33D6E, // crimson
        0xFFD6409F, // pink
        0xFFAB4ABA, // plum
        0xFF5B5BD6, // iris
        0xFF6F7683  // slate
    ).map { Color(it) }

    val size: Int get() = colors.size

    fun color(index: Int): Color = colors.getOrElse(index) { colors[0] }

    /** 与按钮同一套对比度感知规则；不再只对黄/柠檬写死深色。 */
    fun textOn(index: Int): Color = readableTextOn(colors.getOrElse(index) { colors[0] })

    /** 与 Android 相同的派生规则：色相 +36°，饱和度 ×0.92，明度 ×1.06。 */
    fun gradientStops(index: Int): List<Color> {
        val base = color(index)
        val awt = java.awt.Color(
            (base.red * 255).toInt(),
            (base.green * 255).toInt(),
            (base.blue * 255).toInt()
        )
        val hsb = java.awt.Color.RGBtoHSB(awt.red, awt.green, awt.blue, null)
        val hue = ((hsb[0] * 360f + 36f) % 360f) / 360f
        val saturation = (hsb[1] * 0.92f).coerceIn(0f, 1f)
        val value = (hsb[2] * 1.06f).coerceIn(0f, 1f)
        val end = java.awt.Color.getHSBColor(hue, saturation, value)
        return listOf(base, Color(end.red, end.green, end.blue))
    }
}
