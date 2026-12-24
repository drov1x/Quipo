package app.quipo.desktop

import app.quipo.core.CourseLike
import app.quipo.core.TimetableSettings
import app.quipo.core.coversWeek
import app.quipo.core.formatMinute
import app.quipo.core.parseWeeks
import java.time.LocalDate

/**
 * 日程右栏课程只读详情的显示数据（K19 / M-U01-06）。
 *
 * 只做展示派生：字段来自课程实体与课表设置；空字段整行隐藏，不显示占位符，
 * 也不提供任何编辑控件。
 */
data class CourseDetailUi(
    val id: String,
    val name: String,
    val colorIndex: Int,
    val timeText: String?,
    val periodLabel: String?,
    val weekdayLabel: String,
    val weekNo: Int,
    val activeThisWeek: Boolean,
    val weeksSummary: String,
    val room: String,
    val teacher: String,
    val note: String
)

private val courseWeekdayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

/** 周次压缩：空=每周；否则把连续区间写成 `1–8、10–16`。 */
fun courseWeeksSummary(raw: String): String {
    val weeks = parseWeeks(raw).sorted()
    if (weeks.isEmpty()) return "每周"
    val ranges = mutableListOf<String>()
    var start = weeks.first()
    var prev = start
    for (week in weeks.drop(1)) {
        if (week == prev + 1) {
            prev = week
        } else {
            ranges += if (start == prev) "$start" else "$start–$prev"
            start = week
            prev = week
        }
    }
    ranges += if (start == prev) "$start" else "$start–$prev"
    return ranges.joinToString("、") + " 周"
}

/** 课程只读详情；[today] 只用于判断是否在本学期/本周有课。 */
fun courseDetailUi(course: CourseLike, settings: TimetableSettings, today: LocalDate): CourseDetailUi {
    val weekNo = settings.weekOf(today)
    val startIndex = (course.startPeriod - 1).coerceIn(0, settings.periods.lastIndex.coerceAtLeast(0))
    val endIndex = (course.endPeriod - 1).coerceIn(startIndex, settings.periods.lastIndex.coerceAtLeast(0))
    val startPeriod = settings.periods.getOrNull(startIndex)
    val endPeriod = settings.periods.getOrNull(endIndex)
    val timeText = if (startPeriod != null && endPeriod != null) {
        "${formatMinute(startPeriod.startMinute)}–${formatMinute(endPeriod.endMinute)}"
    } else {
        null
    }
    val periodLabel = when {
        startPeriod == null -> null
        course.startPeriod == course.endPeriod -> "第${course.startPeriod}节"
        else -> "第${course.startPeriod}-${course.endPeriod}节"
    }
    val inSemester = !settings.isBeforeSemester(today) && !settings.isAfterSemester(today)
    return CourseDetailUi(
        id = course.id,
        name = course.name.ifBlank { "(未命名课程)" },
        colorIndex = course.color,
        timeText = timeText,
        periodLabel = periodLabel,
        weekdayLabel = courseWeekdayNames.getOrElse(course.weekday - 1) { "" },
        weekNo = weekNo,
        activeThisWeek = inSemester && coversWeek(course.weeks, weekNo),
        weeksSummary = courseWeeksSummary(course.weeks),
        room = course.room,
        teacher = course.teacher,
        note = course.note
    )
}
