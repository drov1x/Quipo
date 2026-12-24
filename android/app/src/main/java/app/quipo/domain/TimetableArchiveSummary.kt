package app.quipo.domain

import app.quipo.data.Course

/** 归档详情里课程清单摘要的一行：名称 + 时间 + 备注摘要。 */
data class ArchiveCourseRow(
    val name: String,
    val schedule: String,
    val note: String
)

/**
 * 归档详情的课程清单摘要（Q5=C：网格为主，清单摘要并存）。
 *
 * 只读展示，不参与归档存储/同步；[periodRange] 是所有课程的节次跨度。
 */
data class ArchiveCourseSummary(
    val courseCount: Int,
    val periodRange: String,
    val rows: List<ArchiveCourseRow>,
    val hiddenCount: Int,
    val notedCount: Int
)

private val archiveWeekdayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

fun archiveCourseSummary(courses: List<Course>, maxRows: Int = 3): ArchiveCourseSummary {
    if (courses.isEmpty()) {
        return ArchiveCourseSummary(
            courseCount = 0,
            periodRange = "无课程",
            rows = emptyList(),
            hiddenCount = 0,
            notedCount = 0
        )
    }

    val minPeriod = courses.minOf { it.startPeriod.coerceAtLeast(1) }
    val maxPeriod = courses.maxOf { course ->
        course.endPeriod.coerceAtLeast(course.startPeriod.coerceAtLeast(1))
    }
    val periodRange =
        if (minPeriod == maxPeriod) "第${minPeriod}节" else "第${minPeriod}-${maxPeriod}节"
    val sorted = courses.sortedWith(
        compareBy<Course> { it.weekday }.thenBy { it.startPeriod }.thenBy { it.name }
    )
    val limit = maxRows.coerceAtLeast(0)
    val rows = sorted.take(limit).map { course ->
        val day = archiveWeekdayNames.getOrNull(course.weekday - 1) ?: "周${course.weekday}"
        val start = course.startPeriod.coerceAtLeast(1)
        val end = course.endPeriod.coerceAtLeast(start)
        val periods = if (start == end) "第${start}节" else "第${start}-${end}节"
        ArchiveCourseRow(
            name = course.name,
            schedule = "$day $periods",
            note = CourseRules.truncate(course.note.replace('\n', ' ').trim(), 30)
        )
    }

    return ArchiveCourseSummary(
        courseCount = courses.size,
        periodRange = periodRange,
        rows = rows,
        hiddenCount = (courses.size - rows.size).coerceAtLeast(0),
        notedCount = courses.count { it.note.isNotBlank() }
    )
}
