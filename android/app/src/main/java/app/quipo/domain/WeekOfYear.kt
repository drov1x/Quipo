package app.quipo.domain

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/**
 * 「第几周」按自然年算：**含 1 月 1 日的那一周是第 1 周**，周一为一周起点。
 *
 * 例：2026-01-01 是周四 → 第 1 周 = 2025-12-29 ~ 2026-01-04，
 * 第 2 周 = 2026-01-05 ~ 2026-01-11。
 */
object WeekOfYear {

    fun week1Monday(year: Int): LocalDate =
        LocalDate.of(year, 1, 1).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    fun weekOf(date: LocalDate): Int {
        // 12 月最后几天可能已经属于下一年的第 1 周（如 2025-12-29 → 2026 年第 1 周）
        val nextYearStart = week1Monday(date.year + 1)
        if (!date.isBefore(nextYearStart)) {
            return (ChronoUnit.DAYS.between(nextYearStart, date) / 7).toInt() + 1
        }
        val start = week1Monday(date.year)
        return (ChronoUnit.DAYS.between(start, date) / 7).toInt() + 1
    }

    fun weekStart(date: LocalDate): LocalDate =
        date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    /** 这一周的 7 天（周一 → 周日）。 */
    fun weekDates(date: LocalDate): List<LocalDate> {
        val monday = weekStart(date)
        return (0L..6L).map { monday.plusDays(it) }
    }

    /**
     * 周视图窗口向后（未来）翻一页。
     * 初始窗口可能是 today-1（不一定是周一）；第一次翻页对齐到下一周周一，
     * 此后每月/每周都严格加 7 天。
     */
    fun weekWindowForward(windowStart: LocalDate): LocalDate {
        val nextMonday = weekStart(windowStart.plusDays(6))
        return if (nextMonday == windowStart) nextMonday.plusWeeks(1) else nextMonday
    }

    /** 周视图窗口向前（过去）翻一页；规则与 [weekWindowForward] 对称。 */
    fun weekWindowBackward(windowStart: LocalDate): LocalDate {
        val monday = weekStart(windowStart)
        return if (monday == windowStart) monday.minusWeeks(1) else monday
    }
}
