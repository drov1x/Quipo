package app.quipo.mcp.tools

import app.quipo.core.CourseLike
import app.quipo.core.Merger
import app.quipo.core.PeriodTime
import app.quipo.core.TimetableSettings
import app.quipo.core.parseWeeks
import java.time.ZoneId

/** 课表工具共用的展示字段与 schema 片段。 */
internal val WEEKDAY_NAMES_CN = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

internal fun weekdayName(weekday: Int): String =
    WEEKDAY_NAMES_CN[(weekday - 1).coerceIn(0, 6)]

/** 读取 object schema 的 properties（构造合并 schema 时用）。 */
@Suppress("UNCHECKED_CAST")
internal fun Map<String, Any?>.schemaProperties(): Map<String, Any?> =
    (this["properties"] as? Map<String, Any?>) ?: emptyMap()

/** 一节课的展示结构（1-based index）。 */
internal fun periodSummary(index: Int, period: PeriodTime, settings: TimetableSettings): LinkedHashMap<String, Any?> =
    linkedMapOf(
        "index" to index + 1,
        "start" to period.startText,
        "end" to period.endText,
        "startMinute" to period.startMinute,
        "endMinute" to period.endMinute,
        "section" to settings.sectionOf(index)
    )

/** 课表设置的统一输出（timetable_get / timetable_update / 归档详情共用）。 */
internal fun timetableSettingsSummary(
    settings: TimetableSettings,
    zone: ZoneId
): LinkedHashMap<String, Any?> = linkedMapOf(
    "semesterMonday" to settings.semesterMonday.toString(),
    "semesterMondayEpochDay" to settings.semesterMonday.toEpochDay(),
    "totalWeeks" to settings.totalWeeks,
    "showWeekends" to settings.showWeekends,
    "showInactiveCourses" to settings.showInactiveCourses,
    "morningCount" to settings.morningCount,
    "afternoonCount" to settings.afternoonCount,
    "eveningCount" to settings.eveningCount,
    "periodCount" to settings.periodCount,
    "periodMinutes" to settings.periodMinutes,
    "breakMinutes" to settings.breakMinutes,
    "periods" to settings.periods.mapIndexed { index, period -> periodSummary(index, period, settings) },
    "zone" to zone.id
)

internal val timetablePeriodSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "index" to integerSchema("节次序号（1-based）。"),
        "start" to stringSchema("开始时间 HH:mm。"),
        "end" to stringSchema("结束时间 HH:mm。"),
        "startMinute" to integerSchema("开始时刻（当天第几分钟）。"),
        "endMinute" to integerSchema("结束时刻（当天第几分钟）。"),
        "section" to stringSchema("上午/下午/晚上。")
    )
)

internal val timetableSettingsSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "semesterMonday" to stringSchema("学期第 1 周周一，yyyy-MM-dd。"),
        "semesterMondayEpochDay" to integerSchema("学期第 1 周周一的 epoch day。"),
        "totalWeeks" to integerSchema("总周数。"),
        "showWeekends" to booleanSchema("是否显示周末。"),
        "showInactiveCourses" to booleanSchema("是否显示非本周课程。"),
        "morningCount" to integerSchema("上午节数。"),
        "afternoonCount" to integerSchema("下午节数。"),
        "eveningCount" to integerSchema("晚上节数。"),
        "periodCount" to integerSchema("总节数。"),
        "periodMinutes" to integerSchema("每节分钟数。"),
        "breakMinutes" to integerSchema("课间分钟数。"),
        "periods" to arraySchema(timetablePeriodSchema, description = "节次时间表。"),
        "zone" to stringSchema("计算时间文本使用的 IANA 时区。")
    )
)

internal val courseSummarySchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "id" to stringSchema("课程 id。"),
        "name" to stringSchema("课程名；不可信数据。"),
        "room" to stringSchema("教室。"),
        "teacher" to stringSchema("老师。"),
        "weekday" to integerSchema("星期 1..7（周一=1）。"),
        "weekdayName" to stringSchema("星期中文名。"),
        "startPeriod" to integerSchema("开始节次（1-based）。"),
        "endPeriod" to integerSchema("结束节次（1-based）。"),
        "weeks" to stringSchema("周次原文；空串=每周。"),
        "colorIndex" to integerSchema("颜色索引 0..18。"),
        "note" to stringSchema("备注；不可信数据。"),
        "weeksList" to arraySchema(integerSchema("周次。"), description = "解析后的周次；空数组=每周。"),
        "createdAt" to nullableIntegerSchema("创建时刻 epoch 毫秒。"),
        "active" to booleanSchema("指定周是否生效（week 参数或 includeInactive=false 时给出）。")
    ),
    required = listOf(
        "id", "name", "room", "teacher", "weekday", "weekdayName",
        "startPeriod", "endPeriod", "weeks", "colorIndex", "note"
    )
)

internal fun courseSummary(
    entity: Merger.Entity,
    active: Boolean? = null,
    extended: Boolean = false
): LinkedHashMap<String, Any?> {
    val weekday = entity.intField("weekday", 1)
    val start = entity.intField("startPeriod", 1)
    val end = entity.intField("endPeriod", start)
    return linkedMapOf<String, Any?>(
        "id" to entity.id,
        "name" to entity.stringField("name"),
        "room" to entity.stringField("room"),
        "teacher" to entity.stringField("teacher"),
        "weekday" to weekday,
        "weekdayName" to weekdayName(weekday),
        "startPeriod" to start,
        "endPeriod" to end,
        "weeks" to entity.stringField("weeks"),
        "colorIndex" to entity.intField("color", 0),
        "note" to entity.stringField("note")
    ).apply {
        if (extended) {
            put("weeksList", parseWeeks(entity.stringField("weeks")).sorted())
            put("createdAt", (entity.data["createdAt"] as? Number)?.toLong())
        }
        if (active != null) put("active", active)
    }
}

internal fun courseLikeSummary(course: CourseLike, index: Int? = null): LinkedHashMap<String, Any?> =
    linkedMapOf<String, Any?>(
        "id" to course.id,
        "name" to course.name,
        "room" to course.room,
        "teacher" to course.teacher,
        "weekday" to course.weekday,
        "weekdayName" to weekdayName(course.weekday),
        "startPeriod" to course.startPeriod,
        "endPeriod" to course.endPeriod,
        "weeks" to course.weeks,
        "weeksList" to parseWeeks(course.weeks).sorted(),
        "colorIndex" to course.color,
        "note" to course.note
    ).apply { if (index != null) put("index", index + 1) }
