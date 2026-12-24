package app.quipo.mcp.tools

import app.quipo.core.TimetableCodec
import app.quipo.core.coversWeek
import app.quipo.mcp.data.McpDataPort
import app.quipo.mcp.data.McpTimetableArchive
import app.quipo.mcp.protocol.McpTool
import app.quipo.mcp.protocol.McpToolDef
import app.quipo.mcp.protocol.ToolContext

// ---------------------------------------------------------------------------
// timetable_get
// ---------------------------------------------------------------------------

private val timetableGetDataSchema: Map<String, Any?> = objectSchema(
    timetableSettingsSchema.schemaProperties().plus(
        linkedMapOf<String, Any?>(
            "today" to stringSchema("上下文时区的今天，yyyy-MM-dd。"),
            "currentWeek" to integerSchema("今天属于第几周（1-based，夹在 1..totalWeeks）。"),
            "inSemester" to booleanSchema("今天是否在学期范围内。"),
            "courseCount" to integerSchema("当前课程数。"),
            "archiveCount" to integerSchema("本机历史课表归档数。")
        )
    )
)

internal class TimetableGetTool(private val port: McpDataPort) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "timetable_get",
        title = "读取课表设置",
        description = "读取当前课表设置（学期第 1 周周一、总周数、周末/非本周显示、上午/下午/晚上节数、" +
            "每节/课间分钟、逐节时间）、今天是第几周、课程数与历史归档数。只读。" +
            "课表设置与课程会跨端同步；历史课表归档只保存在本机（会进本机备份），不同步。",
        inputSchema = objectSchema(linkedMapOf(), required = emptyList()),
        outputSchema = envelopeSchema(timetableGetDataSchema),
        annotations = readOnlyAnnotations("读取课表设置")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val settings = port.timetable()
        val today = localDateOf(ctx.nowMillis, ctx.zone)
        val currentWeek = settings.weekOf(today)
        return linkedMapOf<String, Any?>().apply {
            putAll(timetableSettingsSummary(settings, ctx.zone))
            put("today", today.toString())
            put("currentWeek", currentWeek)
            put("inSemester", !settings.isBeforeSemester(today) && !settings.isAfterSemester(today))
            put("courseCount", port.courses().size)
            put("archiveCount", port.timetableArchives().size)
        }
    }
}

// ---------------------------------------------------------------------------
// courses_list
// ---------------------------------------------------------------------------

private val coursesListDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "items" to arraySchema(courseSummarySchema, description = "课程列表，按星期、开始节次、id 排序。"),
        "total" to integerSchema("当前过滤条件下的条数。"),
        "week" to integerSchema("计算 active 用的周次（week 参数或当前周）。"),
        "includeInactive" to booleanSchema("是否包含非本周课程。")
    )
)

internal class CoursesListTool(private val port: McpDataPort) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "courses_list",
        title = "列出课程",
        description = "列出课表课程；可按星期过滤，并按指定周（默认当前周）标记 active（该周是否生效）。" +
            "默认返回全部课程并标记 active；includeInactive=false 时只返回该周生效课程。" +
            "weeks 为空表示每周；课程是同步实体。只读。$UNTRUSTED_NOTICE",
        inputSchema = objectSchema(
            linkedMapOf(
                "week" to integerSchema("周次（1-based）；默认当前周。", minimum = 1),
                "weekday" to integerSchema("只保留该星期（1..7，周一=1）。", minimum = 1, maximum = 7),
                "includeInactive" to booleanSchema("是否包含非本周课程；默认 true。")
            ),
            required = emptyList()
        ),
        outputSchema = envelopeSchema(coursesListDataSchema),
        annotations = readOnlyAnnotations("列出课程")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val settings = port.timetable()
        val today = localDateOf(ctx.nowMillis, ctx.zone)
        val week = arguments.intArg("week") ?: settings.weekOf(today)
        if (week !in 1..settings.totalWeeks) {
            invalidArgument("week: 必须在 1–${settings.totalWeeks} 之间；如学期周数不对请先用 timetable_update 调整")
        }
        val weekday = arguments.intArg("weekday")
        if (weekday != null && weekday !in 1..7) invalidArgument("weekday: 必须在 1..7 之间")
        val includeInactive = arguments.boolArg("includeInactive") ?: true

        val items = port.courses()
            .filter { weekday == null || it.intField("weekday", 1) == weekday }
            .map { it to coversWeek(it.stringField("weeks"), week) }
            .filter { includeInactive || it.second }
            .sortedWith(
                compareBy(
                    { it.first.intField("weekday", 1) },
                    { it.first.intField("startPeriod", 1) },
                    { it.first.id }
                )
            )
            .map { (entity, active) -> courseSummary(entity, active, extended = true) }

        return linkedMapOf<String, Any?>(
            "items" to items,
            "total" to items.size,
            "week" to week,
            "includeInactive" to includeInactive
        )
    }
}

// ---------------------------------------------------------------------------
// timetable_archives_list
// ---------------------------------------------------------------------------

private val archiveSummarySchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "id" to integerSchema("归档 id。"),
        "name" to stringSchema("归档名称。"),
        "courseCount" to integerSchema("归档内课程数。"),
        "createdAt" to integerSchema("归档时刻 epoch 毫秒。"),
        "createdAtIso" to nullableStringSchema("归档时刻 ISO-8601。")
    )
)

private val archivesListDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "items" to arraySchema(archiveSummarySchema, description = "历史课表归档，按创建时间倒序。"),
        "total" to integerSchema("归档总数。"),
        "localOnly" to booleanSchema("恒为 true：历史课表只保存在本机，不同步。")
    )
)

internal class TimetableArchivesListTool(private val port: McpDataPort) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "timetable_archives_list",
        title = "列出历史课表",
        description = "列出本机历史课表归档（id/名称/课程数/归档时间）。历史课表只保存在本机，不同步到手机。只读。",
        inputSchema = objectSchema(linkedMapOf(), required = emptyList()),
        outputSchema = envelopeSchema(archivesListDataSchema),
        annotations = readOnlyAnnotations("列出历史课表")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val items = port.timetableArchives().map { archive ->
            linkedMapOf<String, Any?>(
                "id" to archive.id,
                "name" to archive.name,
                "courseCount" to archive.courseCount,
                "createdAt" to archive.createdAt,
                "createdAtIso" to isoTime(archive.createdAt, ctx.zone)
            )
        }
        return linkedMapOf<String, Any?>(
            "items" to items,
            "total" to items.size,
            "localOnly" to true
        )
    }
}

// ---------------------------------------------------------------------------
// timetable_archive_get
// ---------------------------------------------------------------------------

private val archiveGetDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "id" to integerSchema("归档 id。"),
        "name" to stringSchema("归档名称。"),
        "courseCount" to integerSchema("归档内课程数。"),
        "createdAt" to integerSchema("归档时刻 epoch 毫秒。"),
        "createdAtIso" to nullableStringSchema("归档时刻 ISO-8601。"),
        "settings" to timetableSettingsSchema,
        "courses" to arraySchema(courseSummarySchema, description = "归档内课程（只读）。"),
        "localOnly" to booleanSchema("恒为 true：历史课表只保存在本机。")
    )
)

internal class TimetableArchiveGetTool(private val port: McpDataPort) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "timetable_archive_get",
        title = "读取历史课表",
        description = "按归档 id 读取一份历史课表的设置与课程（只读解码）。找不到返回 NOT_FOUND。" +
            "历史课表只保存在本机，不同步到手机。$UNTRUSTED_NOTICE",
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to linkedMapOf<String, Any?>(
                    "type" to listOf("string", "integer"),
                    "description" to "历史课表归档 id（数字或数字字符串）。"
                )
            ),
            required = listOf("id")
        ),
        outputSchema = envelopeSchema(archiveGetDataSchema),
        annotations = readOnlyAnnotations("读取历史课表")
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val id = parseArchiveIdArg("id", arguments["id"])
        val archive: McpTimetableArchive = port.timetableArchives().firstOrNull { it.id == id }
            ?: notFound("id: 未找到历史课表归档")
        val (settings, courses) = TimetableCodec.decode(archive.payload)
        return linkedMapOf<String, Any?>(
            "id" to archive.id,
            "name" to archive.name,
            "courseCount" to archive.courseCount,
            "createdAt" to archive.createdAt,
            "createdAtIso" to isoTime(archive.createdAt, ctx.zone),
            "settings" to timetableSettingsSummary(settings, ctx.zone),
            "courses" to courses
                .sortedWith(compareBy({ it.weekday }, { it.startPeriod }, { it.name }))
                .mapIndexed { index, course -> courseLikeSummary(course, index) },
            "localOnly" to true
        )
    }
}
