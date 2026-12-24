package app.quipo.widget

import app.quipo.data.Course
import app.quipo.domain.TimetableSettings
import app.quipo.domain.formatMinute
import app.quipo.domain.occurrencesOn
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 课表小组件一列要显示的内容（纯数据，颜色只存 index）。 */
data class ClassSlotUi(
    val courseId: Long,
    val name: String,
    val room: String,
    val teacher: String,
    val periodLabel: String,
    val startMinute: Int,
    val endMinute: Int,
    /** ListPalette 下标，Provider 里再转 ARGB。 */
    val colorIndex: Int,
    /** 此刻正在上（start ≤ now < end）。 */
    val ongoing: Boolean
) {
    val timeText: String get() = formatMinute(startMinute)
}

/** 没课可显示时的原因，决定空态文案。 */
enum class TimetableEmpty {
    /** 有课，正常显示。 */
    NONE,

    /** 一门课都没配置。 */
    NO_COURSES,

    /** 今天不在学期范围内（未配置学期 / 学期已结束）。 */
    OUT_OF_SEMESTER,

    /** 今天没有这门课的排期（含周末没课、周次不覆盖）。 */
    NO_CLASS_TODAY,

    /** 今天的课都已经上完。 */
    ALL_FINISHED
}

data class NextClassesUi(
    val date: LocalDate,
    val slots: List<ClassSlotUi>,
    val empty: TimetableEmpty
)

/**
 * 选出「今天当前时刻起还没结束的最近两节课」。
 *
 * 时间边界约定：**[startMinute, endMinute) 半开区间**。
 * - 当前时刻正好等于开课分钟 → 本节课进行中，仍然入选；
 * - 当前时刻正好等于下课分钟 → 本节课视为已结束，不再入选（避免 09:45 还显示 09:00–09:45 的课）。
 *
 * 排序按开始时间；进行中的课因为开始时间更早，自然排在最前。
 */
object NextClasses {

    const val MAX_SLOTS = 2

    fun build(
        settings: TimetableSettings,
        courses: List<Course>,
        date: LocalDate,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault()
    ): NextClassesUi {
        if (courses.isEmpty()) {
            return NextClassesUi(date, emptyList(), TimetableEmpty.NO_COURSES)
        }
        if (settings.isBeforeSemester(date) || settings.isAfterSemester(date)) {
            return NextClassesUi(date, emptyList(), TimetableEmpty.OUT_OF_SEMESTER)
        }
        val occurrences = occurrencesOn(settings, courses, date)
        if (occurrences.isEmpty()) {
            return NextClassesUi(date, emptyList(), TimetableEmpty.NO_CLASS_TODAY)
        }
        val nowMinute = minuteOfDay(nowMillis, zone)
        val slots = occurrences
            .filter { it.endMinute > nowMinute }
            .sortedBy { it.startMinute }
            .take(MAX_SLOTS)
            .map { occurrence ->
                ClassSlotUi(
                    courseId = occurrence.courseId,
                    name = occurrence.name,
                    room = occurrence.room,
                    teacher = occurrence.teacher,
                    periodLabel = occurrence.periodLabel,
                    startMinute = occurrence.startMinute,
                    endMinute = occurrence.endMinute,
                    colorIndex = occurrence.colorIndex,
                    ongoing = occurrence.startMinute <= nowMinute
                )
            }
        return NextClassesUi(
            date = date,
            slots = slots,
            empty = if (slots.isEmpty()) TimetableEmpty.ALL_FINISHED else TimetableEmpty.NONE
        )
    }

    /** 当天第几分钟（0-based）。 */
    fun minuteOfDay(millis: Long, zone: ZoneId = ZoneId.systemDefault()): Int {
        val time = Instant.ofEpochMilli(millis).atZone(zone).toLocalTime()
        return time.hour * 60 + time.minute
    }
}
