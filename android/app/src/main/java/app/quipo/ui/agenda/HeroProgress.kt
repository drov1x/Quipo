package app.quipo.ui.agenda

/**
 * 日程概览 Hero 进度环的纯展示逻辑（K11/M-U01-08）。
 *
 * 只做数值到文案/比例的换算，便于 JVM 单测；颜色与排版留在 Composable。
 * 空态（total == 0）仍隐藏整个环，因此这里不做“空环”文案。
 */
object HeroProgress {

    /** 环的基准直径（fontScale 1.0）。 */
    const val RING_SIZE_DP = 56f
    const val RING_STROKE_DP = 6f

    /** 中心文字的字号范围：优先 12sp，最宽的数也不能低于 8sp。 */
    const val CENTER_MAX_FONT_SP = 12f
    const val CENTER_MIN_FONT_SP = 8f

    /** 数字与环内壁之间留的左右空隙。 */
    const val CENTER_HORIZONTAL_PADDING_DP = 4f

    /** 环的扫过比例；total 非正或数据异常时夹在 0..1。 */
    fun ratio(done: Int, total: Int): Float {
        if (total <= 0) return 0f
        return (done.toFloat() / total).coerceIn(0f, 1f)
    }

    /** 环中心主文本：`done/total`。 */
    fun centerLabel(done: Int, total: Int): String = "$done/$total"

    /** 读屏语义：“已完成 X 项，共 Y 项”。 */
    fun description(done: Int, total: Int): String = "已完成 $done 项，共 $total 项"

    /** 没有日程时整环隐藏（空态不出现空环/0/0）。 */
    fun isVisible(total: Int): Boolean = total > 0

    /**
     * 大字号时环适度变大（1.0 → 56dp，2.0 → 80dp），而不是把数字压到不可读。
     * 上限 80dp 仍能放进两行 Hero 的最小高度。
     */
    fun ringSizeDp(fontScale: Float): Float =
        RING_SIZE_DP + (fontScale - 1f).coerceIn(0f, 1f) * 24f

    /** 环内可用于文字的内径。 */
    fun innerDiameterDp(
        ringSizeDp: Float,
        strokeDp: Float = RING_STROKE_DP
    ): Float = (ringSizeDp - strokeDp).coerceAtLeast(0f)

    /** 扣掉左右空隙后的可用文字宽度。 */
    fun availableTextWidthDp(
        ringSizeDp: Float,
        strokeDp: Float = RING_STROKE_DP,
        paddingDp: Float = CENTER_HORIZONTAL_PADDING_DP
    ): Float = (innerDiameterDp(ringSizeDp, strokeDp) - paddingDp).coerceAtLeast(1f)

    /**
     * 从 [maxSp] 起按 0.5sp 缩小，直到 [widthAt] 测得的宽度不超过可用宽度；
     * 最低到 [minSp]（宁可贴边也不砍到不可读）。[widthAt] 由调用方用真实字体测量，
     * 单测可注入近似模型。
     */
    fun fittedFontSizeSp(
        availableWidthDp: Float,
        maxSp: Float = CENTER_MAX_FONT_SP,
        minSp: Float = CENTER_MIN_FONT_SP,
        widthAt: (sp: Float) -> Float
    ): Float {
        var sp = maxSp
        while (sp > minSp && widthAt(sp) > availableWidthDp) sp -= 0.5f
        return sp
    }
}
