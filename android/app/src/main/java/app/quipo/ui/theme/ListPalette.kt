package app.quipo.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb

/**
 * 清单可选颜色。
 *
 * 取自 Radix Colors 的 9 级（最饱和的那一档），全部白字对比度 ≥ 4.5:1，
 * 亮黄（amber）例外——它配深色字，用 [textOn] 取反色即可。
 */
object ListPalette {

    /** 全局主题色的默认索引（玉绿）。两端必须一致；共享 fixture 测试会校验。 */
    const val DEFAULT_INDEX = 5

    /**
     * 一种调色板颜色的展示元数据（与 [colors] 同下标、同顺序）。
     *
     * [hex] 是 `#RRGGBB` 大写形式；[ColorTableTest] 断言它与 [colors] 的实际 ARGB 一致，
     * 因此 AI prompt 与工具描述可以放心引用这里的中文名/hex，不用两处硬编码。
     */
    data class ColorInfo(
        val index: Int,
        val chineseName: String,
        val englishName: String,
        val hex: String
    )

    private const val VIOLET = 0xFF6E56CF.toInt()
    private const val BLUE = 0xFF0090FF.toInt()
    private const val CYAN = 0xFF00A2C7.toInt()
    private const val TEAL = 0xFF12A594.toInt()
    private const val JADE = 0xFF29A383.toInt()
    private const val GREEN = 0xFF30A46C.toInt()
    private const val GRASS = 0xFF46A758.toInt()
    private const val LIME = 0xFF8DC63F.toInt()
    private const val AMBER = 0xFFFFC53D.toInt()
    private const val ORANGE = 0xFFF76B15.toInt()
    private const val BROWN = 0xFFAD7F58.toInt()
    private const val RED = 0xFFE5484D.toInt()
    private const val CRIMSON = 0xFFD33D6E.toInt()
    private const val PINK = 0xFFD6409F.toInt()
    private const val PLUM = 0xFFAB4ABA.toInt()
    private const val IRIS = 0xFF5B5BD6.toInt()
    private const val INDIGO = 0xFF3E63DD.toInt()
    private const val SKY = 0xFF3AB7DA.toInt()
    private const val SLATE = 0xFF6F7683.toInt()

    val colors = listOf(
        Color(VIOLET),
        Color(BLUE),
        Color(INDIGO),
        Color(SKY),
        Color(CYAN),
        Color(JADE),
        Color(TEAL),
        Color(GREEN),
        Color(GRASS),
        Color(LIME),
        Color(AMBER),
        Color(ORANGE),
        Color(BROWN),
        Color(RED),
        Color(CRIMSON),
        Color(PINK),
        Color(PLUM),
        Color(IRIS),
        Color(SLATE)
    )

    /** 19 色命名表（0–18），顺序与 [colors] 完全一致。 */
    val colorInfos: List<ColorInfo> = listOf(
        ColorInfo(0, "紫罗兰", "violet", "#6E56CF"),
        ColorInfo(1, "蓝", "blue", "#0090FF"),
        ColorInfo(2, "靛蓝", "indigo", "#3E63DD"),
        ColorInfo(3, "天蓝", "sky", "#3AB7DA"),
        ColorInfo(4, "青", "cyan", "#00A2C7"),
        ColorInfo(5, "玉绿", "jade", "#29A383"),
        ColorInfo(6, "蓝绿", "teal", "#12A594"),
        ColorInfo(7, "绿", "green", "#30A46C"),
        ColorInfo(8, "草绿", "grass", "#46A758"),
        ColorInfo(9, "青柠", "lime", "#8DC63F"),
        ColorInfo(10, "琥珀黄", "amber", "#FFC53D"),
        ColorInfo(11, "橙", "orange", "#F76B15"),
        ColorInfo(12, "棕", "brown", "#AD7F58"),
        ColorInfo(13, "红", "red", "#E5484D"),
        ColorInfo(14, "绯红", "crimson", "#D33D6E"),
        ColorInfo(15, "粉", "pink", "#D6409F"),
        ColorInfo(16, "梅紫", "plum", "#AB4ABA"),
        ColorInfo(17, "鸢尾蓝", "iris", "#5B5BD6"),
        ColorInfo(18, "石板灰", "slate", "#6F7683")
    )

    fun colorInfo(index: Int): ColorInfo = colorInfos.getOrElse(index) { colorInfos[0] }

    /** 中文颜色名（越界回退到默认色）。 */
    fun colorName(index: Int): String = colorInfo(index).chineseName

    /** 调色盘里有多少种颜色（基础色占 1 种，其余给清单）。 */
    val size: Int get() = colors.size

    fun color(index: Int): Color = colors.getOrElse(index) { colors[0] }

    /**
     * 由基础色生成渐变的两端：起点就是基础色本身，终点是色相偏移 +36°、
     * 略降饱和略提亮——保持同一"家族"，但能看出渐变。
     */
    fun gradientStops(index: Int): List<Color> {
        val base = color(index)
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(base.toArgb(), hsv)
        val hue = (hsv[0] + 36f) % 360f
        val saturation = (hsv[1] * 0.92f).coerceIn(0f, 1f)
        val value = (hsv[2] * 1.06f).coerceIn(0f, 1f)
        val end = Color(android.graphics.Color.HSVToColor(floatArrayOf(hue, saturation, value)))
        return listOf(base, end)
    }

    /** 亮黄上必须用深色字，否则对比度不达标。 */
    fun textOn(index: Int): Color = when (colors.getOrElse(index) { colors[0] }) {
        Color(AMBER), Color(LIME) -> Color(0xFF2F2A16)
        else -> Color.White
    }
}
