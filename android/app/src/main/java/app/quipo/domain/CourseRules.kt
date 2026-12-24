package app.quipo.domain

import app.quipo.data.Course

/**
 * F06 课程字段的统一规则（UI / Store / MCP / 备份共用同一份常量与判定）。
 *
 * 上限按码点（code point）计，避免 emoji 被算成两个字符而被截断成半个代理对。
 * 旧数据可能超限：读取/同步/删除不受影响，只有编辑保存时才要求缩到限内。
 */
object CourseRules {

    const val MAX_NAME = 200
    const val MAX_ROOM = 500
    const val MAX_TEACHER = 500
    const val MAX_NOTE = 2000
    const val COLOR_COUNT = 19

    fun codePointLength(text: String): Int = text.codePointCount(0, text.length)

    /** 按码点截断（不切坏代理对）。 */
    fun truncate(text: String, max: Int): String {
        if (codePointLength(text) <= max) return text
        return text.substring(0, text.offsetByCodePoints(0, max))
    }

    /** 复制课程时的建议名称：`源名（副本）`，并遵守上限。 */
    fun copyName(source: String): String {
        val suffix = "（副本）"
        val base = source.trim().ifEmpty { "课程" }
        // 先截源名再拼后缀：保证后缀永远保留，且总长不超上限
        return truncate(base, MAX_NAME - codePointLength(suffix)) + suffix
    }

    /**
     * 写入前的兜底规范化（Store 层）：trim + 按码点截断 + 基础范围夹取。
     *
     * UI/MCP 已经给出可见错误；这里保证任何其它写入路径也不会把超限值写进新数据。
     * 读取/同步/删除旧数据不经过这里，因此旧超长数据仍可读、可同步、可删。
     */
    fun sanitize(course: Course): Course {
        val start = course.startPeriod.coerceAtLeast(1)
        return course.copy(
            name = truncate(course.name.trim(), MAX_NAME),
            room = truncate(course.room.trim(), MAX_ROOM),
            teacher = truncate(course.teacher.trim(), MAX_TEACHER),
            note = truncate(course.note.trim(), MAX_NOTE),
            weekday = course.weekday.coerceIn(1, 7),
            startPeriod = start,
            endPeriod = course.endPeriod.coerceAtLeast(start),
            color = course.color.coerceIn(0, COLOR_COUNT - 1),
            weeks = if (course.weeks.isBlank()) "" else encodeWeeks(parseWeeks(course.weeks))
        )
    }

    /**
     * 保存前的校验；返回中文错误（空 = 通过）。
     *
     * [weeks] 为空表示"没有选择任何周"（新编辑不允许）；旧数据的空串"每周"由调用方在读取时展开成全周。
     */
    fun validate(
        name: String,
        room: String,
        teacher: String,
        note: String,
        weekday: Int,
        startPeriod: Int,
        endPeriod: Int,
        periodCount: Int,
        color: Int,
        weeks: Set<Int>,
        totalWeeks: Int
    ): List<String> {
        val errors = ArrayList<String>()
        val trimmedName = name.trim()
        when {
            trimmedName.isEmpty() -> errors += "课程名不能为空"
            codePointLength(trimmedName) > MAX_NAME -> errors += "课程名最多 $MAX_NAME 字"
        }
        if (codePointLength(room.trim()) > MAX_ROOM) errors += "教室最多 $MAX_ROOM 字"
        if (codePointLength(teacher.trim()) > MAX_TEACHER) errors += "老师最多 $MAX_TEACHER 字"
        if (codePointLength(note.trim()) > MAX_NOTE) errors += "备注最多 $MAX_NOTE 字"
        if (weekday !in 1..7) errors += "星期必须是 1–7"
        if (periodCount < 1) errors += "当前没有可用的节次，请先设置作息"
        if (startPeriod !in 1..periodCount || endPeriod !in 1..periodCount) {
            errors += "节次必须在 1–$periodCount 之间"
        } else if (startPeriod > endPeriod) {
            errors += "结束节不能早于起始节"
        }
        if (color !in 0 until COLOR_COUNT) errors += "颜色超出范围"
        if (weeks.isEmpty()) {
            errors += "至少选择一周"
        } else if (weeks.any { it !in 1..totalWeeks }) {
            errors += "周次超出本学期范围（1–$totalWeeks）"
        }
        return errors
    }

    /** 周次是否有交集；空集合按"每周"（旧数据兼容）处理。 */
    fun weeksIntersect(a: Set<Int>, b: Set<Int>): Boolean = when {
        a.isEmpty() || b.isEmpty() -> true
        else -> a.any { it in b }
    }

    /**
     * 与 [candidate] 冲突的课程：同 weekday、节次区间相交、周次有交集；排除自身（按 id）。
     *
     * 只用于保存前的提示/确认，不代表禁止重叠。
     */
    fun conflicts(candidate: Course, all: List<Course>): List<Course> = all.filter { other ->
        other.id != candidate.id &&
            other.weekday == candidate.weekday &&
            other.startPeriod <= candidate.endPeriod &&
            candidate.startPeriod <= other.endPeriod &&
            weeksIntersect(parseWeeks(other.weeks), parseWeeks(candidate.weeks))
    }

    /** 冲突的中文展示（名称 + 星期/节次）。 */
    fun describe(course: Course, weekdayNames: List<String>): String {
        val day = weekdayNames.getOrNull(course.weekday - 1) ?: "周${course.weekday}"
        val periods = if (course.startPeriod == course.endPeriod) {
            "第${course.startPeriod}节"
        } else {
            "第${course.startPeriod}-${course.endPeriod}节"
        }
        return "「${course.name}」$day $periods"
    }
}
