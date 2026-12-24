package app.quipo.domain

import java.time.LocalDate
import java.time.YearMonth

/**
 * 月历网格的纯算法：把一个月摊平成「周一到周日」的方格子。
 *
 * 单独抽出来是为了能脱离界面做单元测试 —— 月初偏移、月末补空、
 * 闰年二月这些边界都很容易算错。
 */
object MonthGrid {

    /** 每行 7 天，周一开头。首行之前和末行之后用 null 补位。 */
    fun weeks(month: YearMonth): List<List<LocalDate?>> = cells(month).chunked(7)

    /**
     * 与 [weeks] 同样的 7×N 网格，但前后补的是相邻月的真实日期（用于淡化显示）。
     *
     * 行数与 [weeks] 完全一致，点击相邻月日期可选中它并翻到对应月。
     */
    fun weeksWithAdjacent(month: YearMonth): List<List<LocalDate>> {
        val first = month.atDay(1)
        val leading = first.dayOfWeek.value - 1
        val start = first.minusDays(leading.toLong())
        return (0 until cells(month).size)
            .map { start.plusDays(it.toLong()) }
            .chunked(7)
    }

    /** 这一格属于当前展示月还是前后月的淡化日期。 */
    fun inDisplayedMonth(date: LocalDate, month: YearMonth): Boolean =
        YearMonth.from(date) == month

    /**
     * 月视图翻页后的「月锚 + 选中日」。
     *
     * 选中日不在目标月时移到该月 1 日，避免右键/右栏还停在看不见的旧日；
     * 选中日仍在目标月时保持不变。
     */
    data class MonthPage(val month: YearMonth, val selected: LocalDate)

    fun pageAfter(current: YearMonth, selected: LocalDate, deltaMonths: Long): MonthPage {
        val target = current.plusMonths(deltaMonths)
        val nextSelected = if (YearMonth.from(selected) == target) selected else target.atDay(1)
        return MonthPage(target, nextSelected)
    }

    fun cells(month: YearMonth): List<LocalDate?> {
        val first = month.atDay(1)
        // DayOfWeek.MONDAY.value == 1，所以减 1 得到月初前面要空几格
        val leadingBlanks = first.dayOfWeek.value - 1
        require(leadingBlanks in 0..6) { "非法的月初偏移: $leadingBlanks" }

        val result = MutableList<LocalDate?>(leadingBlanks) { null }
        for (day in 1..month.lengthOfMonth()) {
            result += month.atDay(day)
        }
        while (result.size % 7 != 0) {
            result += null
        }
        return result
    }

    fun title(month: YearMonth): String = "${month.year}年${month.monthValue}月"
}
