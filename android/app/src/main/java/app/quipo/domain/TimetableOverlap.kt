package app.quipo.domain

import app.quipo.data.Course

/** 同一星期、节次区间相交的一组课程（周次已按当前周过滤）。 */
data class CourseOverlap(val weekday: Int, val courses: List<Course>)

/**
 * F06：当前周的课程重叠分组（纯逻辑，UI 用它做稳定的重叠列表，不依赖网格块被裁切）。
 *
 * - 只看本周生效（`coversWeek`）的课程；
 * - 同星期且节次区间相交即同组（传递闭包：A∩B、B∩C → A/B/C 一组）；
 * - 每组按起始节、结束节、id 排序，组按星期、起始节排序；
 * - 只返回 size > 1 的组。
 */
fun overlapGroups(
    settings: TimetableSettings,
    courses: List<Course>,
    week: Int
): List<CourseOverlap> {
    val result = ArrayList<CourseOverlap>()
    for (day in 1..7) {
        val active = courses
            .filter { it.weekday == day && coversWeek(it.weeks, week) }
            .sortedWith(compareBy({ it.startPeriod }, { it.endPeriod }, { it.id }))
            .toMutableList()
        while (active.isNotEmpty()) {
            val group = mutableListOf(active.removeAt(0))
            var grew = true
            while (grew) {
                grew = false
                val iterator = active.iterator()
                while (iterator.hasNext()) {
                    val candidate = iterator.next()
                    val intersects = group.any { member ->
                        member.startPeriod <= candidate.endPeriod &&
                            candidate.startPeriod <= member.endPeriod
                    }
                    if (intersects) {
                        group += candidate
                        iterator.remove()
                        grew = true
                    }
                }
            }
            if (group.size > 1) {
                result += CourseOverlap(
                    weekday = day,
                    courses = group.sortedWith(compareBy({ it.startPeriod }, { it.endPeriod }, { it.id }))
                )
            }
        }
    }
    return result
}

/**
 * 课程块内的 `⚠N`：按**整个块区间**统计当前查看周的重叠课程，而不是只在起始节采样。
 *
 * [ghost] 非本周灰块不计数：顶部列表只列本周课程，灰块之间互叠不能显示成本周冲突。
 * 返回值至少 1（块自己）。
 */
fun blockOverlapCount(
    course: Course,
    courses: List<Course>,
    week: Int,
    ghost: Boolean
): Int {
    if (ghost) return 1
    val start = course.startPeriod.coerceAtLeast(1)
    val end = course.endPeriod.coerceAtLeast(start)
    val count = courses.count { other ->
        other.weekday == course.weekday &&
            coversWeek(other.weeks, week) &&
            other.startPeriod <= end &&
            start <= other.endPeriod
    }
    return count.coerceAtLeast(1)
}
