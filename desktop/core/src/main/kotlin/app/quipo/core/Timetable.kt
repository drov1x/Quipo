package app.quipo.core

import app.quipo.sync.Json
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** 一节课的时间段（当天第几分钟开始/结束）。 */
data class PeriodTime(val startMinute: Int, val endMinute: Int) {
    val startText: String get() = formatMinute(startMinute)
    val endText: String get() = formatMinute(endMinute)
}

fun formatMinute(minuteOfDay: Int): String {
    val h = (minuteOfDay / 60) % 24
    val m = minuteOfDay % 60
    return "%02d:%02d".format(h, m)
}

/** wire 布尔：写端只写 0/1；读端兼容 true/false、"1"/"0"、1/0。 */
fun wireBool(value: Any?): Boolean = when (value) {
    is Boolean -> value
    is Number -> value.toInt() != 0
    is String -> value.trim().lowercase() in setOf("1", "true")
    else -> false
}

/** 未知形态（或缺失）时按字段缺省，而不是一律 false。 */
fun wireBoolOrDefault(value: Any?, default: Boolean): Boolean = when (value) {
    is Boolean -> value
    is Number -> value.toInt() != 0
    is String -> when (value.trim().lowercase()) {
        "1", "true" -> true
        "0", "false" -> false
        else -> default
    }
    else -> default
}

fun wireInt(value: Any?): Int? = when (value) {
    is Number -> value.toInt()
    is String -> value.trim().toIntOrNull()
    else -> null
}

/** periods wire：`start-end;...`，只保留 0 <= start < end <= 1440 的段。 */
fun parsePeriodsWire(raw: String?): List<PeriodTime> {
    if (raw.isNullOrBlank()) return emptyList()
    val parsed = raw.split(';').map { item ->
        val parts = item.trim().split('-')
        if (parts.size != 2) return emptyList()
        val start = parts[0].trim().toIntOrNull() ?: return emptyList()
        val end = parts[1].trim().toIntOrNull() ?: return emptyList()
        if (start in 0..1440 && end in 0..1440 && start < end) PeriodTime(start, end) else return emptyList()
    }
    // 任一段非法 → 整串弃用（与 Android 一致），不保留“部分有效”。
    return parsed
}

/**
 * 课表全局设置。与 Android 端 TimetableSettings 对齐：
 * periods 是最终结果（可逐节改），不是参数。
 */
data class TimetableSettings(
    val semesterMonday: LocalDate = defaultSemesterMonday(),
    val totalWeeks: Int = 20,
    val showWeekends: Boolean = false,
    val showInactiveCourses: Boolean = true,
    val morningCount: Int = 4,
    val afternoonCount: Int = 4,
    val eveningCount: Int = 3,
    val periodMinutes: Int = 45,
    val breakMinutes: Int = 5,
    val periods: List<PeriodTime> = generatePeriods(4, 4, 3, 45, 5)
) {
    val periodCount: Int get() = periods.size

    val morningRange: IntRange get() = 0 until morningCount
    val afternoonRange: IntRange get() = morningCount until (morningCount + afternoonCount)
    val eveningRange: IntRange get() = (morningCount + afternoonCount) until periods.size

    /** 规范 wire data：字段顺序固定，布尔写 0/1（F06 同步契约）。 */
    fun toWireData(): LinkedHashMap<String, Any?> = linkedMapOf(
        "settingsVersion" to 1L,
        "semesterMonday" to semesterMonday.toEpochDay(),
        "totalWeeks" to totalWeeks.toLong(),
        "showWeekends" to if (showWeekends) 1L else 0L,
        "showInactiveCourses" to if (showInactiveCourses) 1L else 0L,
        "morning" to morningCount.toLong(),
        "afternoon" to afternoonCount.toLong(),
        "evening" to eveningCount.toLong(),
        "periodMinutes" to periodMinutes.toLong(),
        "breakMinutes" to breakMinutes.toLong(),
        "periods" to periods.joinToString(";") { "${it.startMinute}-${it.endMinute}" }
    )

    fun sectionOf(index: Int): String = when (index) {
        in morningRange -> "上午"
        in afternoonRange -> "下午"
        else -> "晚上"
    }

    /** 今天属于第几周（1-based，夹到 1..totalWeeks）。 */
    fun weekOf(date: LocalDate): Int {
        val days = ChronoUnit.DAYS.between(semesterMonday, date)
        return (Math.floorDiv(days, 7L).toInt() + 1).coerceIn(1, totalWeeks.coerceAtLeast(1))
    }

    fun weekStart(week: Int): LocalDate = semesterMonday.plusWeeks((week - 1).toLong())

    fun isBeforeSemester(date: LocalDate): Boolean = date.isBefore(semesterMonday)

    fun isAfterSemester(date: LocalDate): Boolean =
        ChronoUnit.DAYS.between(semesterMonday, date) >= totalWeeks * 7L

    companion object {
        const val MIN_PERIOD_MINUTES = 15
        const val MAX_PERIOD_MINUTES = 120
        const val STEP_MINUTES = 5

        fun defaultSemesterMonday(today: LocalDate = LocalDate.now()): LocalDate {
            val year = if (today.monthValue >= 8) today.year else today.year - 1
            return LocalDate.of(year, 9, 1).with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))
        }

        fun mondayOf(date: LocalDate): LocalDate =
            date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

        fun generatePeriods(
            morning: Int,
            afternoon: Int,
            evening: Int,
            periodMinutes: Int,
            breakMinutes: Int
        ): List<PeriodTime> {
            val result = mutableListOf<PeriodTime>()
            fun fill(count: Int, startMinuteOfDay: Int) {
                var cursor = startMinuteOfDay
                repeat(count) {
                    result += PeriodTime(cursor, cursor + periodMinutes)
                    cursor += periodMinutes + breakMinutes
                }
            }
            fill(morning, 8 * 60)
            fill(afternoon, 14 * 60)
            fill(evening, 19 * 60)
            return result
        }
    }
}

/** 改完某一节后，把后面受影响的节次顺延，避免重叠。 */
fun reflowAfter(periods: List<PeriodTime>, editedIndex: Int, breakMinutes: Int): List<PeriodTime> {
    if (editedIndex !in periods.indices) return periods
    val result = periods.toMutableList()
    var previousEnd = result[editedIndex].endMinute
    for (index in editedIndex + 1 until result.size) {
        val current = result[index]
        val duration = (current.endMinute - current.startMinute).coerceAtLeast(5)
        val earliest = previousEnd + breakMinutes
        val newStart = if (current.startMinute < earliest) earliest else current.startMinute
        result[index] = PeriodTime(newStart, newStart + duration)
        previousEnd = result[index].endMinute
    }
    return result
}

/**
 * 解析周次："1,2,3"、"1-8"、"1,3,5-8" → Set<Int>；空串表示"每周都有"。
 *
 * 非数字/倒序区间片段会被忽略（与旧实现的宽松语义一致）；需要严格报错的工具层
 * 应先逐段校验再调用。
 */
fun parseWeeks(raw: String): Set<Int> {
    if (raw.isBlank()) return emptySet()
    val out = linkedSetOf<Int>()
    raw.split(',').forEach { part ->
        val token = part.trim()
        if (token.isEmpty()) return@forEach
        val dash = token.indexOf('-')
        if (dash > 0 && token.indexOf('-', dash + 1) < 0) {
            val from = token.substring(0, dash).trim().toIntOrNull()
            val to = token.substring(dash + 1).trim().toIntOrNull()
            if (from != null && to != null && from > 0 && to >= from) {
                for (week in from..to) out += week
            }
        } else {
            token.toIntOrNull()?.takeIf { it > 0 }?.let { out += it }
        }
    }
    return out
}

fun encodeWeeks(weeks: Set<Int>): String = weeks.sorted().joinToString(",")

fun coversWeek(rawWeeks: String, week: Int): Boolean {
    val set = parseWeeks(rawWeeks)
    return set.isEmpty() || week in set
}

/** 两组周次是否有交集；空集表示每周，因此与任何非空周次都相交。 */
fun weeksIntersect(a: String, b: String): Boolean {
    val left = parseWeeks(a)
    val right = parseWeeks(b)
    return left.isEmpty() || right.isEmpty() || left.any { it in right }
}

/** 课程实体 → 渲染投影；字段缺省与桌面课表页保持一致（名字避开 ReminderPlanner 的私有扩展）。 */
fun Merger.Entity.toCourseProjection(): CourseLike = CourseLike(
    id = id,
    name = data["name"]?.toString() ?: "",
    room = data["room"]?.toString() ?: "",
    teacher = data["teacher"]?.toString() ?: "",
    weekday = (data["weekday"] as? Number)?.toInt() ?: 1,
    startPeriod = (data["startPeriod"] as? Number)?.toInt() ?: 1,
    endPeriod = (data["endPeriod"] as? Number)?.toInt() ?: 1,
    weeks = data["weeks"]?.toString() ?: "",
    color = (data["color"] as? Number)?.toInt() ?: 0,
    note = data["note"]?.toString() ?: ""
)

/**
 * timetable 单例实体 → [TimetableSettings]；缺字段时用默认值（与桌面课表页 parseSettings 一致）。
 */
fun Merger.Entity?.toTimetableSettings(): TimetableSettings {
    return timetableSettingsFrom(this?.data ?: emptyMap())
}

/** 统一的 timetable 行解析：页面、Store、归档预览、MCP 共用（缺省一致）。 */
fun timetableSettingsFrom(d: Map<String, Any?>): TimetableSettings {
    var morning = (wireInt(d["morning"]) ?: 4).coerceIn(0, 8)
    var afternoon = (wireInt(d["afternoon"]) ?: 4).coerceIn(0, 8)
    var evening = (wireInt(d["evening"]) ?: 3).coerceIn(0, 8)
    // 旧异常行：总节数为 0 时回退完整默认（不是 counts 0 + 11 节时间）。
    if (morning + afternoon + evening == 0) {
        morning = 4
        afternoon = 4
        evening = 3
    }
    val periodMinutes = (wireInt(d["periodMinutes"]) ?: 45).coerceIn(15, 120)
    val breakMinutes = (wireInt(d["breakMinutes"]) ?: 5).coerceIn(0, 30)
    val parsed = parsePeriodsWire(d["periods"] as? String)
    // 节数之和与 periods 不一致时按参数重建，避免同步一个自相矛盾的组合。
    val periods = if (parsed.size == morning + afternoon + evening && parsed.isNotEmpty()) {
        parsed
    } else {
        TimetableSettings.generatePeriods(morning, afternoon, evening, periodMinutes, breakMinutes)
            .ifEmpty { TimetableSettings.generatePeriods(4, 4, 3, 45, 5) }
    }
    val semesterMonday = (d["semesterMonday"] as? Number)?.toLong()?.let { LocalDate.ofEpochDay(it) }
        ?: TimetableSettings.defaultSemesterMonday()
    return TimetableSettings(
        semesterMonday = semesterMonday,
        // 新数据 1..40；旧备份可能 >40，保守按原值读取（上限 100 防异常值），UI 提示。
        totalWeeks = (wireInt(d["totalWeeks"]) ?: 20).coerceIn(1, 100),
        showWeekends = wireBoolOrDefault(d["showWeekends"], false),
        showInactiveCourses = wireBoolOrDefault(d["showInactiveCourses"], true),
        morningCount = morning,
        afternoonCount = afternoon,
        eveningCount = evening,
        periodMinutes = periodMinutes,
        breakMinutes = breakMinutes,
        periods = periods
    )
}

/** 旧数据的学期总周数超过新数据上限（40）时需要提示。 */
fun timetableTotalWeeksNeedsAttention(d: Map<String, Any?>): Boolean =
    (wireInt(d["totalWeeks"]) ?: 20) > 40

/** 某一天实际上的一节课（课程 + 节次时间展开成一个具体时段）。 */
data class CourseOccurrence(
    val courseId: String,
    val name: String,
    val room: String,
    val teacher: String,
    val startMinute: Int,
    val endMinute: Int,
    val periodLabel: String,
    val colorIndex: Int
)

/**
 * 把课程展开成这一周内 [week] 的具体出现列表：按星期 + 周次覆盖 + 学期范围。
 * 返回的 map key 是 1..7 的星期。
 */
fun occurrencesInWeek(
    settings: TimetableSettings,
    courses: List<CourseLike>,
    week: Int
): Map<Int, List<CourseOccurrence>> {
    val result = LinkedHashMap<Int, MutableList<CourseOccurrence>>()
    for (day in 1..7) result[day] = mutableListOf()
    if (week !in 1..settings.totalWeeks || settings.periods.isEmpty()) return result
    val monday = settings.weekStart(week)
    val dates = (0..6).associate { day -> day + 1 to monday.plusDays(day.toLong()) }
    for (course in courses) {
        if (course.weekday !in 1..7) continue
        if (!coversWeek(course.weeks, week)) continue
        val date = dates[course.weekday] ?: continue
        if (settings.isBeforeSemester(date) || settings.isAfterSemester(date)) continue
        val startIndex = (course.startPeriod - 1).coerceIn(0, settings.periods.lastIndex)
        val endIndex = (course.endPeriod - 1).coerceIn(startIndex, settings.periods.lastIndex)
        result.getValue(course.weekday) += CourseOccurrence(
            courseId = course.id,
            name = course.name,
            room = course.room,
            teacher = course.teacher,
            startMinute = settings.periods[startIndex].startMinute,
            endMinute = settings.periods[endIndex].endMinute,
            periodLabel = if (course.startPeriod == course.endPeriod) "第${course.startPeriod}节"
            else "第${course.startPeriod}-${course.endPeriod}节",
            colorIndex = course.color
        )
    }
    result.values.forEach { it.sortBy { c -> c.startMinute } }
    return result
}

/** 课表负荷（本周）：与 Android StatsSnapshot 课表四项同口径。 */
data class TimetableLoad(
    /** 本周课次（每门课每天出现一次算 1 次，不是占用节数）。 */
    val weekSessions: Int = 0,
    val weekMinutes: Int = 0,
    val busiestWeekday: Int? = null,
    val busiestSessions: Int = 0,
    val earliestPeriod: Int? = null,
    val earliestMinute: Int = 0
)

/**
 * 自然周（周一至周日）的课表负荷：按课表设置与课程周次展开，跨学期夹取、范围外不计，不扣节假日。
 * 无课时返回全 0 对象（空态）。并列规则：最忙日取较早星期；最早节取同一时间下较小节次。
 */
fun computeTimetableLoad(
    settings: TimetableSettings,
    courses: List<CourseLike>,
    today: LocalDate
): TimetableLoad {
    if (settings.periods.isEmpty()) return TimetableLoad()
    val monday = TimetableSettings.mondayOf(today)
    val perDay = IntArray(8)
    var totalSessions = 0
    var totalMinutes = 0
    var earliestPeriod = 0
    var earliestMinute = Int.MAX_VALUE
    for (offset in 0..6) {
        val date = monday.plusDays(offset.toLong())
        if (settings.isBeforeSemester(date) || settings.isAfterSemester(date)) continue
        val week = (Math.floorDiv(
            ChronoUnit.DAYS.between(settings.semesterMonday, date), 7L
        ).toInt() + 1).coerceIn(1, settings.totalWeeks)
        if (week !in 1..settings.totalWeeks) continue
        val weekday = date.dayOfWeek.value
        for (course in courses) {
            if (course.weekday != weekday) continue
            if (!coversWeek(course.weeks, week)) continue
            val start = (course.startPeriod - 1).coerceIn(0, settings.periods.lastIndex)
            val end = (course.endPeriod - 1).coerceIn(start, settings.periods.lastIndex)
            perDay[weekday] += 1
            totalSessions += 1
            // 与 Android 一致：按该次课实际时段跨度累计（含课间/逐节自定义时间）。
            totalMinutes += settings.periods[end].endMinute - settings.periods[start].startMinute
            val startMinute = settings.periods[start].startMinute
            if (startMinute < earliestMinute ||
                (startMinute == earliestMinute && (earliestPeriod == 0 || start + 1 < earliestPeriod))
            ) {
                earliestMinute = startMinute
                earliestPeriod = start + 1
            }
        }
    }
    if (totalSessions == 0) return TimetableLoad()
    var busiestDay = 1
    for (day in 1..7) if (perDay[day] > perDay[busiestDay]) busiestDay = day
    return TimetableLoad(
        weekSessions = totalSessions,
        weekMinutes = totalMinutes,
        busiestWeekday = busiestDay,
        busiestSessions = perDay[busiestDay],
        earliestPeriod = earliestPeriod,
        earliestMinute = if (earliestMinute == Int.MAX_VALUE) 0 else earliestMinute
    )
}

/** 课表渲染只需要这些字段（桌面端从 Merger.Entity 映射过来）。 */
data class CourseLike(
    val id: String,
    val name: String,
    val room: String,
    val teacher: String,
    val weekday: Int,
    val startPeriod: Int,
    val endPeriod: Int,
    val weeks: String,
    val color: Int,
    val note: String = ""
)

/** 课程字段的统一校验（UI / MCP / 备份共用同一中文错误）。返回 null 表示合法。 */
fun courseValidationError(
    name: String,
    room: String,
    teacher: String,
    note: String,
    weekday: Int,
    startPeriod: Int,
    endPeriod: Int,
    periodCount: Int,
    color: Int,
    weeks: String,
    totalWeeks: Int,
    requireWeeks: Boolean = false
): String? {
    val safeName = name.trim()
    if (safeName.isEmpty()) return "课程名称不能为空"
    if (safeName.codePointCount(0, safeName.length) > 200) return "课程名称不能超过 200 个字符"
    if (room.codePointCount(0, room.length) > 500) return "教室不能超过 500 个字符"
    if (teacher.codePointCount(0, teacher.length) > 500) return "老师不能超过 500 个字符"
    if (note.codePointCount(0, note.length) > 2000) return "备注不能超过 2000 个字符"
    if (weekday !in 1..7) return "星期必须在 1..7"
    if (periodCount < 1) return "至少需要 1 个节次"
    if (startPeriod !in 1..periodCount || endPeriod !in 1..periodCount) return "节次必须在 1..$periodCount"
    if (startPeriod > endPeriod) return "开始节次不能晚于结束节次"
    if (color !in 0..18) return "颜色索引必须在 0..18"
    if (weeks.isNotBlank()) {
        weeks.split(',').forEach { part ->
            val token = part.trim()
            if (token.isEmpty()) return "周次格式不正确"
            val dash = token.indexOf('-')
            if (dash > 0 && token.indexOf('-', dash + 1) < 0) {
                val from = token.substring(0, dash).trim().toIntOrNull()
                val to = token.substring(dash + 1).trim().toIntOrNull()
                if (from == null || to == null || from < 1 || to < from || to > totalWeeks) {
                    return "周次必须是 1..$totalWeeks 的范围；请先 timetable_update 增加总周数"
                }
            } else {
                val week = token.toIntOrNull()
                if (week == null || week !in 1..totalWeeks) {
                    return "周次必须是 1..$totalWeeks；请先 timetable_update 增加总周数"
                }
            }
        }
    }
    val parsed = parseWeeks(weeks)
    if (requireWeeks && parsed.isEmpty()) return "请至少选择一周"
    return null
}

/** 历史课表归档的序列化（与 Android TimetableCodec 的 JSON 结构一致）。 */
object TimetableCodec {

    fun encode(settings: TimetableSettings, courses: List<CourseLike>): String {
        val json = linkedMapOf<String, Any?>(
            "semesterMonday" to settings.semesterMonday.toEpochDay(),
            "totalWeeks" to settings.totalWeeks.toLong(),
            "showWeekends" to settings.showWeekends,
            "showInactiveCourses" to settings.showInactiveCourses,
            "morning" to settings.morningCount.toLong(),
            "afternoon" to settings.afternoonCount.toLong(),
            "evening" to settings.eveningCount.toLong(),
            "periodMinutes" to settings.periodMinutes.toLong(),
            "breakMinutes" to settings.breakMinutes.toLong(),
            "periods" to settings.periods.map { listOf(it.startMinute.toLong(), it.endMinute.toLong()) },
            "courses" to courses.map { c ->
                linkedMapOf<String, Any?>(
                    "name" to c.name,
                    "room" to c.room,
                    "teacher" to c.teacher,
                    "weekday" to c.weekday.toLong(),
                    "start" to c.startPeriod.toLong(),
                    "end" to c.endPeriod.toLong(),
                    "weeks" to c.weeks,
                    "color" to c.color.toLong(),
                    "note" to c.note
                )
            }
        )
        return Json.write(json)
    }

    /** 解析失败时退化为默认设置 + 空课程，不让历史页崩掉。 */
    fun decode(payload: String): Pair<TimetableSettings, List<CourseLike>> = runCatching {
        val root = Json.parseObject(payload)
        val periodsJson = (root["periods"] as? List<*>) ?: emptyList<Any?>()
        val periods = periodsJson.mapNotNull { item ->
            val pair = item as? List<*> ?: return@mapNotNull null
            val start = (pair.getOrNull(0) as? Number)?.toInt() ?: return@mapNotNull null
            val end = (pair.getOrNull(1) as? Number)?.toInt() ?: return@mapNotNull null
            PeriodTime(start, end)
        }
        val settings = TimetableSettings(
            semesterMonday = java.time.LocalDate.ofEpochDay(
                (root["semesterMonday"] as? Number)?.toLong() ?: 0L
            ),
            totalWeeks = ((root["totalWeeks"] as? Number)?.toInt() ?: 20).coerceAtLeast(1),
            showWeekends = root["showWeekends"] == true,
            showInactiveCourses = if (root.containsKey("showInactiveCourses")) wireBool(root["showInactiveCourses"]) else true,
            morningCount = (root["morning"] as? Number)?.toInt() ?: 4,
            afternoonCount = (root["afternoon"] as? Number)?.toInt() ?: 4,
            eveningCount = (root["evening"] as? Number)?.toInt() ?: 3,
            periodMinutes = (root["periodMinutes"] as? Number)?.toInt() ?: 45,
            breakMinutes = (root["breakMinutes"] as? Number)?.toInt() ?: 5,
            periods = periods.ifEmpty { TimetableSettings.generatePeriods(4, 4, 3, 45, 5) }
        )
        val courseJson = (root["courses"] as? List<*>) ?: emptyList<Any?>()
        val courses = courseJson.mapIndexedNotNull { index, item ->
            val obj = item as? Map<*, *> ?: return@mapIndexedNotNull null
            CourseLike(
                id = "archive-${index + 1}",
                name = obj["name"]?.toString() ?: "",
                room = obj["room"]?.toString() ?: "",
                teacher = obj["teacher"]?.toString() ?: "",
                weekday = (obj["weekday"] as? Number)?.toInt() ?: 1,
                startPeriod = (obj["start"] as? Number)?.toInt() ?: 1,
                endPeriod = (obj["end"] as? Number)?.toInt() ?: 1,
                weeks = obj["weeks"]?.toString() ?: "",
                color = (obj["color"] as? Number)?.toInt() ?: 0,
                note = obj["note"]?.toString() ?: ""
            )
        }
        settings to courses
    }.getOrElse { TimetableSettings() to emptyList() }
}
