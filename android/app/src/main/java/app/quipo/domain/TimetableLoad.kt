package app.quipo.domain

import app.quipo.data.Course
import java.time.LocalDate

/**
 * F06 Q4：课表负荷统计的共享纯计算（Android 统计页与 AI/MCP 投影同源）。
 *
 * 口径：
 * - 本周 = [monday] 起自然周周一至周日（含尚未到的课）；
 * - 按当前同步设置（节次时间、学期起点、总周数）与课程周次展开；
 * - 跨学期夹取：`occurrencesOn` 只看学期范围，范围外不计；
 * - 不扣节假日/调休；
 * - 无课程返回 null；有课程但本周无课返回全 0 的空结果。
 *
 * 并列规则（固定并测试）：最忙一天同次数取较早星期；最早一节同开始时间取较小节次。
 */
data class TimetableLoad(
    val weekSessions: Int,
    val weekMinutes: Int,
    /** 1 = 周一 … 7 = 周日。 */
    val busiestWeekday: Int?,
    val busiestDayCount: Int,
    val earliestMinute: Int?
)

fun timetableLoad(
    courses: List<Course>,
    settings: TimetableSettings,
    monday: LocalDate
): TimetableLoad? {
    if (courses.isEmpty()) return null
    val days = (0..6).map { monday.plusDays(it.toLong()) }
    val occurrences = days.flatMap { date ->
        occurrencesOn(settings, courses, date).map { date to it }
    }
    if (occurrences.isEmpty()) {
        return TimetableLoad(0, 0, null, 0, null)
    }
    val minutes = occurrences.sumOf { (_, occurrence) ->
        (occurrence.endMinute - occurrence.startMinute).coerceAtLeast(0)
    }
    val busiest = days
        .map { date -> date.dayOfWeek.value to occurrences.count { it.first == date } }
        .filter { it.second > 0 }
        // 次数大者优先；并列时星期小者优先
        .maxWithOrNull(compareBy({ it.second }, { -it.first }))
    val earliest = occurrences.minWithOrNull(
        compareBy(
            { it.second.startMinute },
            { leadingPeriodOf(it.second.periodLabel) }
        )
    )
    return TimetableLoad(
        weekSessions = occurrences.size,
        weekMinutes = minutes,
        busiestWeekday = busiest?.first,
        busiestDayCount = busiest?.second ?: 0,
        earliestMinute = earliest?.second?.startMinute
    )
}

/** `第12-13节` → 12（并列规则里比较节次用）。 */
private fun leadingPeriodOf(label: String): Int =
    label.dropWhile { !it.isDigit() }.takeWhile { it.isDigit() }.toIntOrNull() ?: Int.MAX_VALUE
