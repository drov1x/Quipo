package app.quipo.core

/**
 * 清单与课程共用的 19 色调色板（index 0..18）。
 *
 * 单一数据源：顺序与色值必须和桌面 `Palette.kt`、Android `ListPalette.kt` 完全一致。
 * AI prompt、工具描述与 UI 都从这里取色名/十六进制，避免手写色表漂移。
 *
 * [argb] 是带不透明 alpha 的 32 位 ARGB（与 Compose `Color.toArgb()` 可直接比较）。
 */
object ColorPalette {

    /** 全局主题色缺省索引（两端必须一致；Android `ListPalette` 同为 5）。 */
    const val DEFAULT_INDEX = 5

    data class ColorEntry(
        val index: Int,
        val nameZh: String,
        val nameEn: String,
        /** 展示用十六进制 `#RRGGBB`（不含 alpha）。 */
        val hex: String,
        /** 不透明 ARGB，例如 `0xFF6E56CF.toInt()`。 */
        val argb: Int
    )

    val entries: List<ColorEntry> = listOf(
        ColorEntry(0, "紫罗兰", "violet", "#6E56CF", 0xFF6E56CF.toInt()),
        ColorEntry(1, "蓝", "blue", "#0090FF", 0xFF0090FF.toInt()),
        ColorEntry(2, "靛蓝", "indigo", "#3E63DD", 0xFF3E63DD.toInt()),
        ColorEntry(3, "天蓝", "sky", "#3AB7DA", 0xFF3AB7DA.toInt()),
        ColorEntry(4, "青", "cyan", "#00A2C7", 0xFF00A2C7.toInt()),
        ColorEntry(5, "玉绿", "jade", "#29A383", 0xFF29A383.toInt()),
        ColorEntry(6, "蓝绿", "teal", "#12A594", 0xFF12A594.toInt()),
        ColorEntry(7, "绿", "green", "#30A46C", 0xFF30A46C.toInt()),
        ColorEntry(8, "草绿", "grass", "#46A758", 0xFF46A758.toInt()),
        ColorEntry(9, "青柠", "lime", "#8DC63F", 0xFF8DC63F.toInt()),
        ColorEntry(10, "琥珀黄", "amber", "#FFC53D", 0xFFFFC53D.toInt()),
        ColorEntry(11, "橙", "orange", "#F76B15", 0xFFF76B15.toInt()),
        ColorEntry(12, "棕", "brown", "#AD7F58", 0xFFAD7F58.toInt()),
        ColorEntry(13, "红", "red", "#E5484D", 0xFFE5484D.toInt()),
        ColorEntry(14, "绯红", "crimson", "#D33D6E", 0xFFD33D6E.toInt()),
        ColorEntry(15, "粉", "pink", "#D6409F", 0xFFD6409F.toInt()),
        ColorEntry(16, "梅紫", "plum", "#AB4ABA", 0xFFAB4ABA.toInt()),
        ColorEntry(17, "鸢尾蓝", "iris", "#5B5BD6", 0xFF5B5BD6.toInt()),
        ColorEntry(18, "石板灰", "slate", "#6F7683", 0xFF6F7683.toInt())
    )

    val size: Int get() = entries.size

    /** 越界返回 null（安全，不抛异常）。 */
    fun byIndex(index: Int): ColorEntry? = entries.getOrNull(index)

    /** 越界返回 `未知颜色`，便于 prompt/日志安全展示。 */
    fun name(index: Int): String = byIndex(index)?.nameZh ?: "未知颜色"

    /**
     * Prompt 用的完整色表：每行 [perLine] 项，格式 `index=中文名 #RRGGBB`，
     * 行间用换行、行内用「；」，最后一项以「。」结束。
     */
    fun tableText(perLine: Int = 5): String {
        val step = perLine.coerceAtLeast(1)
        val lines = entries.chunked(step).map { chunk ->
            chunk.joinToString("；") { "${it.index}=${it.nameZh} ${it.hex}" }
        }
        return lines.mapIndexed { index, line ->
            if (index == lines.lastIndex) "$line。" else "$line；"
        }.joinToString("\n")
    }

    /** 工具描述用的短色表：`0=紫罗兰 1=蓝 … 18=石板灰`（单行）。 */
    fun shortTableText(): String = entries.joinToString(" ") { "${it.index}=${it.nameZh}" }
}
