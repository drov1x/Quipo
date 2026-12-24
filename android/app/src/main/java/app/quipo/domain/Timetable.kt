package app.quipo.domain

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** 一节课的时间段（当天第几分钟开始/结束）。 */
data class PeriodTime(val startMinute: Int, val endMinute: Int) {
    val startText: String get() = formatMinute(startMinute)
    val endText: String get() = formatMinute(endMinute)
}

/**
 * 课表的全局设置。
 *
 * - [semesterMonday]：第 1 周的周一。用户填"开始上课时间"时会被回溯到当周周一。
 * - 节次时间表 [periods] 由「上午/下午/晚上节数 + 每节时长 + 课间」自动生成，
 *   生成后允许逐节修改，所以这里存的是最终结果而不是参数。
 */
data class TimetableSettings(
    val semesterMonday: LocalDate = defaultSemesterMonday(),
    val totalWeeks: Int = 20,
    val showWeekends: Boolean = false,
    /** 本周没有的课也画在课表上（灰色），方便看整学期的安排。 */
    val showInactiveCourses: Boolean = true,
    val morningCount: Int = 4,
    val afternoonCount: Int = 4,
    val eveningCount: Int = 3,
    val periodMinutes: Int = 45,
    val breakMinutes: Int = 5,
    val periods: List<PeriodTime> = generatePeriods(4, 4, 3, 45, 5)
) {
    val periodCount: Int get() = periods.size

    /** 上午/下午/晚上各自的起始下标（0-based）。 */
    val morningRange: IntRange get() = 0 until morningCount
    val afternoonRange: IntRange
        get() = morningCount until (morningCount + afternoonCount)
    val eveningRange: IntRange
        get() = (morningCount + afternoonCount) until periods.size

    fun sectionOf(index: Int): String = when (index) {
        in morningRange -> "上午"
        in afternoonRange -> "下午"
        else -> "晚上"
    }

    /** 某个课程块统一用"第 N 节"的称呼。 */
    fun label(index: Int): String = "第 ${index + 1} 节"

    /** 今天属于第几周（1-based，超出范围会夹取）。 */
    fun weekOf(date: LocalDate): Int {
        val days = ChronoUnit.DAYS.between(semesterMonday, date)
        val week = Math.floorDiv(days, 7L).toInt() + 1
        return week.coerceIn(1, totalWeeks)
    }

    /** 是不是已经开学（用于「还没开学」空态）。 */
    fun isBeforeSemester(date: LocalDate): Boolean = date.isBefore(semesterMonday)

    /** 是否已过学期末。 */
    fun isAfterSemester(date: LocalDate): Boolean =
        ChronoUnit.DAYS.between(semesterMonday, date) >= totalWeeks * 7L

    companion object {
        const val MIN_PERIOD_MINUTES = 15
        const val MAX_PERIOD_MINUTES = 120
        const val STEP_MINUTES = 5

        /** 默认学期起点：今年 9 月的第一个周一。 */
        fun defaultSemesterMonday(today: LocalDate = LocalDate.now()): LocalDate {
            val year = if (today.monthValue >= 8) today.year else today.year - 1
            return LocalDate.of(year, 9, 1)
                .with(TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY))
        }

        /** 用户填的任意日期 → 那一周的周一。 */
        fun mondayOf(date: LocalDate): LocalDate =
            date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

        /**
         * 自动生成节次时间：上午 08:00、下午 14:00、晚上 19:00 开始，
         * 每节 [periodMinutes] 分钟，节间休息 [breakMinutes] 分钟。
         */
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

fun formatMinute(minuteOfDay: Int): String {
    val h = (minuteOfDay / 60) % 24
    val m = minuteOfDay % 60
    return "%02d:%02d".format(h, m)
}

/**
 * 改完某一节后，把后面受影响的节次顺延，避免重叠。
 *
 * 规则：下一节的开始时间不得早于「上一节结束 + 课间」。
 * 本来就排在更晚的（比如午休后 14:00 才开始）保持不动，不会把大段间隔压掉。
 */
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

/** 解析 "1,2,3" → Set<Int>；空串表示"每周都有"。 */
fun parseWeeks(raw: String): Set<Int> =
    raw.split(',').mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }.toSet()

fun encodeWeeks(weeks: Set<Int>): String = weeks.sorted().joinToString(",")

/**
 * 编辑器打开时的周次：
 * - 旧数据空串 = 每周 → 展开成当前学期的全部周（只读兼容，不改 coversWeek 算法）；
 * - 非空串原样解析，超范围的周也保留，让保存校验能明确报错而不是静默丢掉。
 */
fun editorWeeks(raw: String, totalWeeks: Int): Set<Int> =
    if (raw.isBlank()) {
        (1..totalWeeks.coerceAtLeast(1)).toSet()
    } else {
        parseWeeks(raw)
    }

/** 课程的周次是否覆盖第 [week] 周。 */
fun coversWeek(rawWeeks: String, week: Int): Boolean {
    val set = parseWeeks(rawWeeks)
    return set.isEmpty() || week in set
}

/** 当前逐节时间是否已经偏离“按当前参数生成”的结果（用于重建前提示）。 */
fun hasCustomPeriods(settings: TimetableSettings): Boolean =
    settings.periods != TimetableSettings.generatePeriods(
        morning = settings.morningCount,
        afternoon = settings.afternoonCount,
        evening = settings.eveningCount,
        periodMinutes = settings.periodMinutes,
        breakMinutes = settings.breakMinutes
    )

/** 日期选择器用 UTC 午夜，和 Material3 DatePicker 的日期语义一致。 */
fun semesterPickerMillis(date: LocalDate): Long =
    date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

/** 选择器回传的毫秒按 UTC 还原成日期（正时区不会倒退一天）。 */
fun semesterFromPickerMillis(millis: Long): LocalDate =
    Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()

/** 全部节次都在一天 00:00–24:00 内且起止有序。 */
fun periodsWithinDay(periods: List<PeriodTime>): Boolean = periods.all {
    it.startMinute in 0..1439 && it.endMinute in (it.startMinute + 1)..1440
}

/**
 * 下一次保存是否会被 [TimetableWire.normalize] 重建节次（从而丢掉逐节自定义）。
 *
 * 与 normalize 的判定同口径：全 0 节、空列表、条数与上午/下午/晚上之和不一致、含越界时间。
 * 只改时长/课间且现有作息合法时不会重建。
 */
fun periodsWillBeRebuilt(settings: TimetableSettings): Boolean {
    val expected = settings.morningCount + settings.afternoonCount + settings.eveningCount
    if (expected == 0) return true
    return settings.periods.isEmpty() ||
        settings.periods.size != expected ||
        !periodsWithinDay(settings.periods)
}

/** 逐节编辑时从 [startMinute] 起最多能持续多少分钟（不跨过 24:00）。 */
fun maxPeriodDuration(startMinute: Int): Int =
    (1440 - startMinute.coerceIn(0, 1435)).coerceAtLeast(5)

/** 某一天实际上的一节课（课程 + 节次时间展开成一个具体时段）。 */
data class CourseOccurrence(
    val courseId: Long,
    val name: String,
    val room: String,
    val teacher: String,
    val startMinute: Int,
    val endMinute: Int,
    val periodLabel: String,
    val colorIndex: Int
) {
    val timeText: String get() = "${formatMinute(startMinute)}–${formatMinute(endMinute)}"
}

/**
 * 把课程展开成 [date] 这一天的具体节次。
 * 判定条件：星期匹配 + 周次覆盖 + 在学期范围内。
 */
fun occurrencesOn(
    settings: TimetableSettings,
    courses: List<app.quipo.data.Course>,
    date: LocalDate
): List<CourseOccurrence> {
    if (settings.isBeforeSemester(date) || settings.isAfterSemester(date)) return emptyList()
    if (settings.periods.isEmpty()) return emptyList()

    val weekday = date.dayOfWeek.value
    val week = settings.weekOf(date)

    return courses
        .filter { it.weekday == weekday && coversWeek(it.weeks, week) }
        .mapNotNull { course ->
            val startIndex = (course.startPeriod - 1).coerceIn(0, settings.periods.lastIndex)
            val endIndex = (course.endPeriod - 1).coerceIn(startIndex, settings.periods.lastIndex)
            CourseOccurrence(
                courseId = course.id,
                name = course.name,
                room = course.room,
                teacher = course.teacher,
                startMinute = settings.periods[startIndex].startMinute,
                endMinute = settings.periods[endIndex].endMinute,
                periodLabel = if (course.startPeriod == course.endPeriod) {
                    "第${course.startPeriod}节"
                } else {
                    "第${course.startPeriod}-${course.endPeriod}节"
                },
                colorIndex = course.color
            )
        }
        .sortedBy { it.startMinute }
}
