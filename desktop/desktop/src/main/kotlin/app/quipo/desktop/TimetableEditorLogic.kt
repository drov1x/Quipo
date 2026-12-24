package app.quipo.desktop

import app.quipo.core.CourseLike
import app.quipo.core.Merger
import app.quipo.core.encodeWeeks
import app.quipo.core.parseWeeks

/**
 * 课程编辑器的可比较快照：用于“有未保存改动”判断。
 *
 * 周次存显式集合（旧空串在打开时已展开成全周，见 [editorWeeks]），
 * 因此旧数据打开后不点任何东西不算脏。
 */
data class CourseEditorState(
    val name: String = "",
    val room: String = "",
    val teacher: String = "",
    val weekday: Int = 1,
    val startPeriod: Int = 1,
    val endPeriod: Int = 1,
    val weeks: Set<Int> = emptySet(),
    val color: Int = 0,
    val note: String = ""
) {
    val weeksWire: String get() = encodeWeeks(weeks)
}

/** 周次快捷：全选（含“每周”语义）、单周、双周。 */
enum class WeeksQuick { All, Odd, Even }

/**
 * 旧数据 `weeks=""` 表示每周：编辑器里展开成显式全周（与 Android `editorWeeks` 同口径）。
 * 不改 `coversWeek` 的读取语义，也不改存储格式。
 */
fun editorWeeks(raw: String, totalWeeks: Int): Set<Int> =
    if (raw.isBlank()) {
        (1..totalWeeks.coerceAtLeast(1)).toSet()
    } else {
        parseWeeks(raw)
    }

/** 周次快捷结果，始终限制在 1..[totalWeeks]。 */
fun applyWeeksQuick(current: Set<Int>, quick: WeeksQuick, totalWeeks: Int): Set<Int> {
    val all = (1..totalWeeks.coerceAtLeast(1)).toSet()
    val picked = when (quick) {
        WeeksQuick.All -> all
        WeeksQuick.Odd -> all.filter { it % 2 == 1 }.toSet()
        WeeksQuick.Even -> all.filter { it % 2 == 0 }.toSet()
    }
    // 学期只有一周时“双周”会是空集：退回当前选择，再退回全周，保证至少一周。
    return picked.ifEmpty { current.intersect(all).ifEmpty { all } }
}

/** 备注计数与保存校验一致：对 trim 后的内容按码点计数。 */
fun noteCodePointCount(note: String): Int {
    val trimmed = note.trim()
    return trimmed.codePointCount(0, trimmed.length)
}

/**
 * 保存前的冲突拦截决策（V-B5D-01）。
 *
 * 冲突弹窗确认过一次后必须真正放行；不能靠把 pending 状态置空再递归 save()，
 * 那样会在同一调用栈里立刻重新拦截，课程永远写不进去。
 */
fun conflictBlocksSave(conflictCount: Int, conflictConfirmed: Boolean): Boolean =
    conflictCount > 0 && !conflictConfirmed

/**
 * 面板关闭后要重开同一课程时的实体解析：必须用**最新**课程列表，
 * 不能用点击时闭包里的旧列表。
 *
 * - 保存成功后返回刚写入的新实体，下一次保存不会拿旧实体把字段回滚；
 * - 课程已删除时返回 null，调用方应直接关闭面板，不重开已删课程。
 */
internal fun resolveCourseForReopen(courses: List<Merger.Entity>, courseId: String): Merger.Entity? =
    courses.firstOrNull { it.id == courseId }

/**
 * 结束时间展示：`PeriodTime.endMinute` 允许 1440（当天 24:00），
 * 不能被夹成 23:59。
 */
fun formatMinuteAllowEndOfDay(minute: Int): String =
    if (minute >= 1440) "24:00" else app.quipo.core.formatMinute(minute.coerceIn(0, 1439))

// ---------------- 归档摘要（Q5=C：网格为主，清单摘要并存） ----------------

/** 归档详情里课程清单摘要的一行：名称 + 时间 + 备注摘要。 */
data class ArchiveCourseRow(val name: String, val schedule: String, val note: String)

/**
 * 归档详情的课程清单摘要。只读展示，不参与归档存储/同步；
 * [periodRange] 是所有课程的节次跨度。
 */
data class ArchiveCourseSummary(
    val courseCount: Int,
    val periodRange: String,
    val rows: List<ArchiveCourseRow>,
    val hiddenCount: Int,
    val notedCount: Int
)

private val archiveWeekdayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

fun archiveCourseSummary(courses: List<CourseLike>, maxRows: Int = 3): ArchiveCourseSummary {
    if (courses.isEmpty()) {
        return ArchiveCourseSummary(0, "无课程", emptyList(), 0, 0)
    }
    val minPeriod = courses.minOf { it.startPeriod.coerceAtLeast(1) }
    val maxPeriod = courses.maxOf { course -> course.endPeriod.coerceAtLeast(course.startPeriod.coerceAtLeast(1)) }
    val periodRange = if (minPeriod == maxPeriod) "第${minPeriod}节" else "第${minPeriod}-${maxPeriod}节"
    val sorted = courses.sortedWith(compareBy({ it.weekday }, { it.startPeriod }, { it.name }))
    val rows = sorted.take(maxRows.coerceAtLeast(0)).map { course ->
        val day = archiveWeekdayNames.getOrNull(course.weekday - 1) ?: "周${course.weekday}"
        val start = course.startPeriod.coerceAtLeast(1)
        val end = course.endPeriod.coerceAtLeast(start)
        val periods = if (start == end) "第${start}节" else "第${start}-${end}节"
        ArchiveCourseRow(
            name = course.name,
            schedule = "$day $periods",
            note = truncateText(course.note.replace('\n', ' ').trim(), 30)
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

/** 按码点截断，避免切断 emoji 代理对。 */
fun truncateText(text: String, max: Int): String {
    if (max <= 0) return ""
    if (text.codePointCount(0, text.length) <= max) return text
    val points = text.codePoints().limit(max.toLong()).toArray()
    return String(points, 0, points.size) + "…"
}

/**
 * 复制课程的命名规则（与 Android 一致）：`原名（副本）`，总长按码点不超过 200。
 * 原名过长时先按码点截断原名再加后缀，不切断 emoji 代理对。
 */
fun copyCourseName(name: String, max: Int = 200): String {
    val suffix = "（副本）"
    val base = name.trim().ifEmpty { "课程" }
    val limit = (max - suffix.length).coerceAtLeast(1)
    val kept = if (base.codePointCount(0, base.length) > limit) {
        val points = base.codePoints().limit(limit.toLong()).toArray()
        String(points, 0, points.size)
    } else {
        base
    }
    return kept + suffix
}
