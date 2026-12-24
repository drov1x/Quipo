package app.quipo.ui.edit

import androidx.compose.ui.unit.dp

/**
 * 新建/编辑日程的「开始 ~ 结束」区间布局与校验（K14/K15、M-FRM-04）。
 *
 * 起止两行共用同一组列参数：日期列 `weight(1f)` 吃掉剩余宽度，时间列固定
 * [timeColumnWidth]；结束行不再放 ×，所以两行的日期/时间边界严格对齐。
 * `~` 是独立的居中连接行，纯装饰；跨天只要求 end > start。
 */
object TimeRangeLayout {

    /** 时间区右下角动作：未展开区间是 +，展开后是 ×（同一位置）。 */
    enum class RangeAction { ADD, REMOVE }

    const val ADD_RANGE_DESCRIPTION = "添加时间段"
    const val REMOVE_RANGE_DESCRIPTION = "移除时间段"

    /** 时间按钮的统一宽度（起止两行都用它）。 */
    val timeColumnWidth = 96.dp

    /** 竖排 `~` 连接行的高度。 */
    val connectorHeight = 20.dp

    /** × 等图标动作的最小触控区。 */
    val minimumTouchTarget = 48.dp

    /** 区间默认时长：开始 + 1 小时；跨午夜时自然落到次日。 */
    const val ONE_HOUR_MILLIS = 3_600_000L

    fun defaultEnd(startMillis: Long): Long = startMillis + ONE_HOUR_MILLIS

    /** 新增/编辑初始未展开显示 +；开启双时间后显示 ×。 */
    fun rangeAction(rangeEnabled: Boolean): RangeAction =
        if (rangeEnabled) RangeAction.REMOVE else RangeAction.ADD

    fun rangeActionDescription(rangeEnabled: Boolean): String =
        if (rangeEnabled) REMOVE_RANGE_DESCRIPTION else ADD_RANGE_DESCRIPTION

    /**
     * 区间校验：只在启用区间时要求结束严格晚于开始。
     * 不限制“同一天”，23:00 → 次日 00:00 合法。
     */
    fun validationError(startMillis: Long, endMillis: Long, rangeEnabled: Boolean): String? =
        if (rangeEnabled && endMillis <= startMillis) "结束时间必须晚于开始时间" else null
}
