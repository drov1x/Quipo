package app.quipo.ui.memo

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 备忘页「习惯」顶部日期条：屏宽 7 等份的**连续横向卷轴**（无页、无级滑动）。
 *
 * 坐标约定（全部是纯函数，便于单测）：
 * - `centerPos`：屏幕中心当前位置，单位是「天」，可为小数（15.0 = 15 号居中；15.5 = 15、16 号各距中心半格）；
 * - 每格宽度 = 屏宽 / 7；`day` 相对中心偏移 = day - centerPos（槽位）；
 * - 大小规则：只有离中心不到 1 格的那一两天放大（正中 1.0；停在两天中间时两个相邻日各放大一半、一样大），
 *   其余日期统一为基础大小 0.94（锁在 15 居中时，除 15 外其他数字一样大；底大小不能太小，否则圆圈看着发虚）；
 * - 停稳后的选中日 = 离中心最近的一天（四舍五入）。
 */
internal const val MEMO_CAROUSEL_SLOTS = 7
internal const val MEMO_CAROUSEL_HALF_SPAN = 3.5f
internal const val MEMO_CAROUSEL_BASE_SCALE = 0.94f

/** 可见日期（epochDay）范围：最多 8 天，两端各可能半露（正好停在一格中间时）。 */
internal fun memoCarouselVisibleRange(centerPos: Float): IntRange =
    ceil((centerPos - MEMO_CAROUSEL_HALF_SPAN).toDouble()).toInt()..
        floor((centerPos + MEMO_CAROUSEL_HALF_SPAN).toDouble()).toInt()

/**
 * 离中心 [distDays] 天的日期缩放。
 *
 * 只有离中心 < 1 格的日期参与放大（三角权重：正中 1 → 1 格外 0），
 * 所以锁在 15 居中时只有 15 是 1.0、其余全是 0.94；滑到 15/16 中间时两者都是 0.97、一样大，
 * 其他日期仍是 0.94（比它们小一点）。
 */
internal fun memoCarouselScale(distDays: Float): Float {
    val weight = (1f - abs(distDays)).coerceIn(0f, 1f)
    return MEMO_CAROUSEL_BASE_SCALE + (1f - MEMO_CAROUSEL_BASE_SCALE) * weight
}

/** 停稳后居中的日期（最近一天）；正好在两天之间时取更晚的一天（往左滑的惯性方向）。 */
internal fun memoCarouselNearestDay(centerPos: Float): Int = centerPos.roundToInt()

/** 某天中心相对屏幕中心的水平偏移（槽位，左负右正）。 */
internal fun memoCarouselSlotOffset(centerPos: Float, day: Int): Float = day - centerPos

/** 某天中心的屏幕 x（dp）：屏宽 7 等份后，中心在 3.5 槽处。 */
internal fun memoCarouselCenterX(centerPos: Float, day: Int, width: Float): Float =
    width / 2f + memoCarouselSlotOffset(centerPos, day) * (width / MEMO_CAROUSEL_SLOTS)

/** 停稳吸附目标：把中心位置吸附到最近的整天。 */
internal fun memoCarouselSnapOffset(centerPos: Float): Float =
    memoCarouselNearestDay(centerPos).toFloat() - centerPos

/** 中心连续位置（天）：锚点 + 相对锚点的位移（px）/ 格宽（px）。 */
internal fun memoCarouselCenterPos(anchorDay: Int, offsetPx: Float, slotPx: Float): Float =
    anchorDay + offsetPx / slotPx

/** 让 [day] 居中所需的相对锚点位移（px）。 */
internal fun memoCarouselOffsetForDay(anchorDay: Int, day: Int, slotPx: Float): Float =
    (day - anchorDay) * slotPx

/**
 * 日期条的可滚动上下限（epochDay）。
 *
 * - 下限：**最早一条习惯记录的前 3 天**；一条记录都没有时是今天前 3 天（只作上下文，不能居中）；
 * - 上限：今天后 3 天（允许提前给接下来三天打卡，不再无限未来）。
 *
 * 最早记录在今天之后属于异常数据：未来记录不能证明过去有打卡，
 * 因此按「无记录」处理，仍然给出 `今天-3 .. 今天+3` 的完整 7 天窗口，而不是空区间。
 */
internal fun memoCarouselDayBounds(todayEpochDay: Long, earliestLogEpochDay: Long?): IntRange {
    val max = (todayEpochDay + 3L).toInt()
    val min = if (earliestLogEpochDay == null || earliestLogEpochDay > todayEpochDay) {
        (todayEpochDay - 3L).toInt()
    } else {
        (earliestLogEpochDay - 3L).toInt()
    }
    return min..max
}

/**
 * 卷轴中心允许停留的范围。
 *
 * 日期条只有 7 列，[memoCarouselDayBounds] 是「最早记录 - 3 ~ 今天 + 3」的**可见范围**；
 * 若中心也能停到这两个边界，就会出现半屏空日期。所以：
 * - 有记录（最早记录 ≤ 今天）：中心只能在 `[最早记录, 今天]` 内；
 *   中心到最早记录时窗口左边缘正好是「最早记录 - 3」，中心到今天时右边缘正好是「今天 + 3」；
 * - 无记录：只允许 `[今天, 今天]`；可见窗口是「今天-3 ~ 今天+3」，左右各 3 天只作上下文；
 * - 异常的未来最早记录：同无记录处理，只允许今天居中
 *   （未来记录不能证明过去有打卡，也不能让中心落在可见范围之外）。
 */
internal fun memoCarouselCenterBounds(todayEpochDay: Int, earliestLogEpochDay: Int?): IntRange =
    when {
        earliestLogEpochDay == null || earliestLogEpochDay > todayEpochDay -> todayEpochDay..todayEpochDay
        else -> earliestLogEpochDay..todayEpochDay
    }

/** 把卷轴中心位置夹在允许停留的中心范围内（不是可见日期上下限）。 */
internal fun memoCarouselClampCenterPos(centerPos: Float, centerBounds: IntRange): Float =
    centerPos.coerceIn(centerBounds.first.toFloat(), centerBounds.last.toFloat())

/** 可见日期范围同样截断在上下限内，避免在边界外画出「不存在的日期」。 */
internal fun memoCarouselVisibleRangeInBounds(centerPos: Float, bounds: IntRange): IntRange {
    val visible = memoCarouselVisibleRange(centerPos)
    return maxOf(visible.first, bounds.first)..minOf(visible.last, bounds.last)
}
