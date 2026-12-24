package app.quipo.ai.tools

import app.quipo.ai.data.AiDataPort
import app.quipo.ai.data.AiEntity
import app.quipo.ai.data.intField
import app.quipo.ai.data.isDone
import app.quipo.ai.data.longField
import app.quipo.ai.data.stringField
import app.quipo.ai.tool.AiTool
import app.quipo.ai.tool.AiToolContext
import app.quipo.ai.tool.AiToolDef
import app.quipo.domain.TimetableSettings
import app.quipo.domain.coversWeek
import app.quipo.domain.parseWeeks
import java.time.LocalDate
import java.time.ZoneId

// ---------------------------------------------------------------------------
// 课表 / 我的一天 只读工具
//
// 课表设置与课程都来自本机：设置存 SharedPreferences，课程是同步实体。
// 归档只在本机（TimetableArchive.payload 是 TimetableCodec 生成的 JSON）。
// ---------------------------------------------------------------------------

// F06：课程字段上限的唯一来源是 CourseRules（UI / MCP / Store / 备份共用）
internal const val MAX_COURSE_NAME_LENGTH: Int = app.quipo.domain.CourseRules.MAX_NAME
internal const val MAX_COURSE_TEXT_LENGTH: Int = app.quipo.domain.CourseRules.MAX_ROOM
internal const val MAX_COURSE_NOTE_LENGTH: Int = app.quipo.domain.CourseRules.MAX_NOTE

private val WEEKDAY_NAMES = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

internal fun weekdayLabel(weekday: Int): String = WEEKDAY_NAMES.getOrElse(weekday - 1) { "周$weekday" }

/** 课表设置的统一输出（timetable_get / timetable_update 共用）。 */
internal fun timetableMap(
    settings: TimetableSettings,
    today: LocalDate,
    courseCount: Int,
    archiveCount: Int,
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
    "periodMinutes" to settings.periodMinutes,
    "breakMinutes" to settings.breakMinutes,
    "periodCount" to settings.periodCount,
    "periods" to settings.periods.mapIndexed { index, period ->
        linkedMapOf<String, Any?>(
            "index" to index + 1,
            "start" to period.startText,
            "end" to period.endText,
            "startMinute" to period.startMinute,
            "endMinute" to period.endMinute,
            "section" to settings.sectionOf(index)
        )
    },
    "zone" to zone.id,
    "today" to today.toString(),
    "currentWeek" to settings.weekOf(today),
    "inSemester" to (!today.isBefore(settings.semesterMonday) &&
        today.isBefore(settings.semesterMonday.plusWeeks(settings.totalWeeks.toLong()))),
    "courseCount" to courseCount,
    "archiveCount" to archiveCount
)

/** 课程的统一输出（courses_list / courses_create_batch / courses_update / entity_get 的字段口径）。 */
internal fun courseMap(
    course: AiEntity,
    includeWeeksList: Boolean = true,
    includeCreatedAt: Boolean = true
): LinkedHashMap<String, Any?> = linkedMapOf<String, Any?>(
    "id" to course.id,
    "name" to course.stringField("name"),
    "room" to course.stringField("room"),
    "teacher" to course.stringField("teacher"),
    "weekday" to course.intField("weekday", 1),
    "weekdayName" to weekdayLabel(course.intField("weekday", 1)),
    "startPeriod" to course.intField("startPeriod", 1),
    "endPeriod" to course.intField("endPeriod", 1),
    "weeks" to course.stringField("weeks"),
    "colorIndex" to course.intField("color", 0),
    "note" to course.stringField("note")
).apply {
    if (includeWeeksList) put("weeksList", parseWeeks(course.stringField("weeks")).sorted())
    if (includeCreatedAt) put("createdAt", course.longField("createdAt"))
}

private val timetableGetDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "semesterMonday" to stringSchema("第 1 周周一 yyyy-MM-dd。"),
        "totalWeeks" to integerSchema("本学期总周数。"),
        "showWeekends" to booleanSchema("是否显示周末。"),
        "showInactiveCourses" to booleanSchema("是否显示非本周课程（灰显）。"),
        "morningCount" to integerSchema("上午节数。"),
        "afternoonCount" to integerSchema("下午节数。"),
        "eveningCount" to integerSchema("晚上节数。"),
        "periodMinutes" to integerSchema("每节分钟数。"),
        "breakMinutes" to integerSchema("课间分钟数。"),
        "periodCount" to integerSchema("总节数。"),
        "periods" to arraySchema(
            objectSchema(
                linkedMapOf(
                    "index" to integerSchema("节次（1-based）。"),
                    "start" to stringSchema("开始时间 HH:mm。"),
                    "end" to stringSchema("结束时间 HH:mm。"),
                    "startMinute" to integerSchema("开始（当天第几分钟）。"),
                    "endMinute" to integerSchema("结束（当天第几分钟）。"),
                    "section" to stringSchema("上午/下午/晚上。")
                )
            ),
            description = "节次时间表。"
        ),
        "today" to stringSchema("今天 yyyy-MM-dd。"),
        "currentWeek" to integerSchema("今天属于第几周（夹取到 1..totalWeeks）。"),
        "courseCount" to integerSchema("课程数。"),
        "archiveCount" to integerSchema("历史课表归档数。")
    )
)

internal class TimetableGetTool(private val port: AiDataPort) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "timetable_get",
        title = "读取课表设置",
        description = "返回课表设置：学期第 1 周周一、总周数、显示选项、上午/下午/晚上节数、每节/课间分钟、" +
            "逐节起止时间（可读 HH:mm）、今天、当前周、课程数与历史课表归档数。只读。",
        inputSchema = objectSchema(emptyMap(), required = emptyList()),
        outputSchema = envelopeSchema(timetableGetDataSchema),
        annotations = readOnlyAnnotations("读取课表设置")
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val settings = port.timetable()
        val today = localDateOf(ctx.nowMillis, ctx.zone)
        return timetableMap(
            settings = settings,
            today = today,
            courseCount = port.courses().size,
            archiveCount = port.timetableArchives().size,
            zone = ctx.zone
        )
    }
}

// ---------------------------------------------------------------------------
// courses_list
// ---------------------------------------------------------------------------

private val coursesListDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "week" to nullableIntegerSchema(
            "请求的 week 参数原值；未传 week 时为 null（即使 includeInactive=false 内部用了当前周）。"
        ),
        "total" to integerSchema("返回的课程数。"),
        "items" to arraySchema(
            objectSchema(
                linkedMapOf(
                    "id" to stringSchema("课程 canonical id（与 entity_get course 一致）。"),
                    "name" to stringSchema("课程名。"),
                    "room" to stringSchema("教室；可空。"),
                    "teacher" to stringSchema("老师；可空。"),
                    "weekday" to integerSchema("1=周一 … 7=周日。"),
                    "weekdayName" to stringSchema("中文星期。"),
                    "startPeriod" to integerSchema("开始节次（1-based）。"),
                    "endPeriod" to integerSchema("结束节次（1-based，闭区间）。"),
                    "weeks" to stringSchema("生效周次原始字符串（逗号分隔）；空串=每周。"),
                    "weeksList" to arraySchema(integerSchema("周次。"), description = "解析后的周次；空数组=每周。"),
                    "colorIndex" to integerSchema("颜色索引 0–18（按 AI prompt 的颜色表理解）。"),
                    "note" to stringSchema("备注。"),
                    "createdAt" to nullableIntegerSchema("创建时刻 epoch 毫秒。"),
                    "active" to linkedMapOf<String, Any?>(
                        "type" to listOf("boolean", "null"),
                        "description" to "该周是否生效；只有请求 week（或 includeInactive=false 隐含当前周）时出现，否则省略。"
                    )
                )
            ),
            description = "课程列表，按 weekday、startPeriod、id 排序。"
        )
    )
)

internal class CoursesListTool(private val port: AiDataPort) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "courses_list",
        title = "列出课程",
        description = "列出课表里的全部课程（可按 week/weekday 过滤）。weeks 是逗号分隔的周次，空串表示每周；" +
            "weeksList 是解析后的周次。给定 week 时每项附 active（该周是否生效）；includeInactive=false 时只返回当周生效课程。只读。",
        inputSchema = objectSchema(
            linkedMapOf(
                "week" to integerSchema("周次（1–totalWeeks）；给定时标记 active。", minimum = 1, maximum = 40),
                "weekday" to integerSchema("只返回该星期（1=周一 … 7=周日）。", minimum = 1, maximum = 7),
                "includeInactive" to booleanSchema("默认 true：返回全部并标 active；false 时只返回当周生效课程。")
            ),
            required = emptyList()
        ),
        outputSchema = envelopeSchema(coursesListDataSchema),
        annotations = readOnlyAnnotations("列出课程")
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val settings = port.timetable()
        val weekArg = arguments.intArg("week")
        if (weekArg != null && weekArg !in 1..settings.totalWeeks) {
            invalidArgument("week: 必须在 1–${settings.totalWeeks} 之间（先 timetable_update 调整总周数）")
        }
        val weekday = arguments.intArg("weekday")
        if (weekday != null && weekday !in 1..7) invalidArgument("weekday: 必须在 1–7 之间")
        val includeInactive = arguments.boolArg("includeInactive") ?: true
        val today = localDateOf(ctx.nowMillis, ctx.zone)
        val effectiveWeek = weekArg ?: settings.weekOf(today)

        val items = port.courses()
            .filter { weekday == null || it.intField("weekday", 1) == weekday }
            .sortedWith(
                compareBy<AiEntity>({ it.intField("weekday", 1) }, { it.intField("startPeriod", 1) }, { it.id })
            )
            .mapNotNull { course ->
                val active = coversWeek(course.stringField("weeks"), effectiveWeek)
                if (!includeInactive && active != true) return@mapNotNull null
                val map = courseMap(course)
                if (weekArg != null || !includeInactive) map["active"] = active
                map
            }

        return linkedMapOf<String, Any?>(
            "week" to effectiveWeek,
            "total" to items.size,
            "items" to items,
            "includeInactive" to includeInactive
        )
    }
}

// ---------------------------------------------------------------------------
// timetable_archives_list / timetable_archive_get
// ---------------------------------------------------------------------------

private val archivesListDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "total" to integerSchema("归档数。"),
        "items" to arraySchema(
            objectSchema(
                linkedMapOf(
                    "id" to stringSchema("归档 id（数字的字符串形式，用于删除/读取）。"),
                    "name" to stringSchema("归档名称。"),
                    "courseCount" to integerSchema("归档时的课程数。"),
                    "createdAt" to integerSchema("归档时刻 epoch 毫秒。"),
                    "createdAtIso" to nullableStringSchema("归档时刻 ISO-8601。")
                )
            ),
            description = "历史课表归档，新的在前。"
        )
    )
)

internal class TimetableArchivesListTool(private val port: AiDataPort) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "timetable_archives_list",
        title = "列出历史课表",
        description = "列出本机保存的历史课表归档（id/名称/课程数/归档时间）。归档只在当前设备，不同步。只读。",
        inputSchema = objectSchema(emptyMap(), required = emptyList()),
        outputSchema = envelopeSchema(archivesListDataSchema),
        annotations = readOnlyAnnotations("列出历史课表")
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val items = port.timetableArchives().map { archive ->
            linkedMapOf<String, Any?>(
                "id" to archive.id.toLong(),
                "name" to archive.stringField("name"),
                "courseCount" to archive.intField("courseCount", 0),
                "createdAt" to archive.longField("createdAt"),
                "createdAtIso" to isoTime(archive.longField("createdAt"), ctx.zone)
            )
        }
        return linkedMapOf<String, Any?>("total" to items.size, "items" to items, "localOnly" to true)
    }
}

private val archiveGetDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "id" to stringSchema("归档 id。"),
        "name" to stringSchema("归档名称。"),
        "courseCount" to integerSchema("归档时的课程数。"),
        "createdAt" to integerSchema("归档时刻 epoch 毫秒。"),
        "createdAtIso" to nullableStringSchema("归档时刻 ISO-8601。"),
        "settings" to objectSchema(
            linkedMapOf(
                "semesterMonday" to stringSchema("第 1 周周一 yyyy-MM-dd。"),
                "totalWeeks" to integerSchema("总周数。"),
                "showWeekends" to booleanSchema("是否显示周末。"),
                "showInactiveCourses" to booleanSchema("是否显示非本周课程。"),
                "morningCount" to integerSchema("上午节数。"),
                "afternoonCount" to integerSchema("下午节数。"),
                "eveningCount" to integerSchema("晚上节数。"),
                "periodMinutes" to integerSchema("每节分钟数。"),
                "breakMinutes" to integerSchema("课间分钟数。"),
                "periodCount" to integerSchema("总节数。"),
                "periods" to arraySchema(
                    objectSchema(
                        linkedMapOf(
                            "index" to integerSchema("节次（1-based）。"),
                            "start" to stringSchema("开始 HH:mm。"),
                            "end" to stringSchema("结束 HH:mm。")
                        )
                    ),
                    description = "节次时间表。"
                )
            )
        ),
        "courses" to arraySchema(
            objectSchema(
                linkedMapOf(
                    "index" to integerSchema("归档内序号（1-based）。"),
                    "id" to stringSchema("归档内不透明 id（不是当前课程 id）。"),
                    "name" to stringSchema("课程名。"),
                    "room" to stringSchema("教室。"),
                    "teacher" to stringSchema("老师。"),
                    "weekday" to integerSchema("星期 1..7。"),
                    "weekdayName" to stringSchema("中文星期。"),
                    "startPeriod" to integerSchema("开始节次。"),
                    "endPeriod" to integerSchema("结束节次。"),
                    "weeks" to stringSchema("周次字符串；空=每周。"),
                    "weeksList" to arraySchema(integerSchema("周次。"), description = "解析后的周次。"),
                    "colorIndex" to integerSchema("颜色索引（按 AI prompt 的颜色表理解）。")
                )
            ),
            description = "归档里的课程（只读）。"
        )
    )
)

internal class TimetableArchiveGetTool(private val port: AiDataPort) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "timetable_archive_get",
        title = "读取历史课表",
        description = "按 id 读取一个历史课表归档：归档信息 + 课表设置 + 课程列表（只读解码）。" +
            "归档只在当前设备，不同步。只读。",
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to stringSchema("归档 id（timetable_archives_list 返回的字符串）。", minLength = 1, maxLength = MAX_ID_LENGTH)
            ),
            required = listOf("id")
        ),
        outputSchema = envelopeSchema(archiveGetDataSchema),
        annotations = readOnlyAnnotations("读取历史课表")
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val id = parseArchiveId(arguments["id"], "id")
        val archive = port.entity("timetable_archive", id.toString()) ?: notFound("id: 未找到历史课表归档")
        val payload = archive.stringField("payload")
        val (settings, courses) = app.quipo.domain.TimetableCodec.decode(payload)
        return linkedMapOf<String, Any?>(
            "id" to id,
            "name" to archive.stringField("name"),
            "courseCount" to archive.intField("courseCount", 0),
            "createdAt" to archive.longField("createdAt"),
            "createdAtIso" to isoTime(archive.longField("createdAt"), ctx.zone),
            "settings" to linkedMapOf<String, Any?>(
                "semesterMonday" to settings.semesterMonday.toString(),
                "semesterMondayEpochDay" to settings.semesterMonday.toEpochDay(),
                "totalWeeks" to settings.totalWeeks,
                "showWeekends" to settings.showWeekends,
                "showInactiveCourses" to settings.showInactiveCourses,
                "morningCount" to settings.morningCount,
                "afternoonCount" to settings.afternoonCount,
                "eveningCount" to settings.eveningCount,
                "periodMinutes" to settings.periodMinutes,
                "breakMinutes" to settings.breakMinutes,
                "periodCount" to settings.periodCount,
                "periods" to settings.periods.mapIndexed { index, period ->
                    linkedMapOf<String, Any?>(
                        "index" to index + 1,
                        "start" to period.startText,
                        "end" to period.endText,
                        "startMinute" to period.startMinute,
                        "endMinute" to period.endMinute,
                        "section" to settings.sectionOf(index)
                    )
                },
                "zone" to ctx.zone.id
            ),
            "courses" to courses.mapIndexed { index, course ->
                linkedMapOf<String, Any?>(
                    "index" to index + 1,
                    "id" to "archive-${archive.id}-${index + 1}",
                    "name" to course.name,
                    "room" to course.room,
                    "teacher" to course.teacher,
                    "weekday" to course.weekday,
                    "weekdayName" to weekdayLabel(course.weekday),
                    "startPeriod" to course.startPeriod,
                    "endPeriod" to course.endPeriod,
                    "weeks" to course.weeks,
                    "weeksList" to parseWeeks(course.weeks).sorted(),
                    "colorIndex" to course.color
                )
            },
            "localOnly" to true
        )
    }

}

// ---------------------------------------------------------------------------
// my_day_list（只读）
// ---------------------------------------------------------------------------

private val myDayListDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "date" to stringSchema("日期 yyyy-MM-dd。"),
        "zone" to stringSchema("使用的 IANA 时区。"),
        "total" to integerSchema("条目数。"),
        "items" to arraySchema(taskSummarySchema, description = "「我的一天」任务摘要（与 context_today.myDay 同源）。"),
        "localOnly" to booleanSchema("恒为 true：我的一天标记是本地状态，不同步。")
    )
)

internal class MyDayListTool(private val port: AiDataPort) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "my_day_list",
        title = "我的一天",
        description = "返回指定日期（默认上下文时区的今天）的「我的一天」任务列表：今天到期、逾期未完成、" +
            "今天完成、当天手动拉进来的，减去被移出的。与 context_today.myDay 同源，字段用任务摘要。" +
            "这是本地视图标记，不同步，也不能通过工具增删。只读。$UNTRUSTED_NOTICE",
        inputSchema = objectSchema(
            linkedMapOf(
                "date" to stringSchema("日期 yyyy-MM-dd；默认今天。", pattern = DATE_PATTERN),
                "zone" to stringSchema("IANA 时区（如 Asia/Shanghai）；默认使用调用上下文时区。", minLength = 1, maxLength = 64)
            ),
            required = emptyList()
        ),
        outputSchema = envelopeSchema(myDayListDataSchema),
        annotations = readOnlyAnnotations("我的一天")
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val zone = resolveZone(arguments.stringArg("zone"), ctx.zone)
        val today = arguments.stringArg("date")?.let { parseDateArg("date", it) }
            ?: localDateOf(ctx.nowMillis, zone)
        val promoted = port.promotions(today.toString())
        val dismissed = port.dismissed()
        val listIds = ListIds(port)
        val repeat = repeatIndexOf(port, today.toEpochDay())
        val items = port.tasks()
            .filter { myDayBelongs(it, today, promoted, dismissed, zone) }
            .sortedWith(taskOrder)
            .map { taskSummary(it, zone, listIds, repeat) }
        return linkedMapOf<String, Any?>(
            "date" to today.toString(),
            "zone" to zone.id,
            "total" to items.size,
            "items" to items,
            "localOnly" to true
        )
    }
}
