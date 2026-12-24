package app.quipo.mcp.tools

import app.quipo.core.ColorPalette
import app.quipo.core.PeriodTime
import app.quipo.core.TimetableCodec
import app.quipo.core.courseValidationError
import app.quipo.core.TimetableSettings
import app.quipo.core.toCourseProjection
import app.quipo.core.weeksIntersect
import app.quipo.mcp.data.CourseCreateInput
import app.quipo.mcp.data.CoursePatch
import app.quipo.mcp.data.FieldUpdate
import app.quipo.mcp.data.McpDataPort
import app.quipo.mcp.data.McpWritePort
import app.quipo.mcp.protocol.McpTool
import app.quipo.mcp.protocol.McpToolDef
import app.quipo.mcp.protocol.McpToolException
import app.quipo.mcp.protocol.ToolContext
import app.quipo.mcp.protocol.ToolOrigin
import java.util.TreeSet
import java.util.UUID

// ---------------------------------------------------------------------------
// 公共常量/类型
// ---------------------------------------------------------------------------

private const val MAX_COURSE_NAME = 200
private const val MAX_COURSE_SHORT_TEXT = 500
private const val MAX_COURSE_NOTE = 2_000
private const val MAX_COURSES_PER_BATCH = 60
private const val MAX_COURSE_WARNINGS = 40

private val LOCAL_SETTINGS_NOTE =
    "课表设置与课程会跨端同步；历史课表归档只保存在本机（会进本机备份），不会同步。"

/** timetable_start_new 的确认请求；桌面端实现弹窗并以决定返回。 */
data class TimetableStartNewRequest(
    val batchId: String,
    val courseCount: Int,
    val archiveName: String,
    val requestedAt: Long,
    val expiresAt: Long,
    val origin: ToolOrigin,
    val clientName: String? = null
)

/** timetable_start_new 确认框的用户决定。 */
enum class TimetableStartNewDecision { APPROVED, DENIED, TIMEOUT, CANCELLED }

private data class CourseValues(
    val name: String,
    val room: String,
    val teacher: String,
    val weekday: Int,
    val startPeriod: Int,
    val endPeriod: Int,
    val weeks: String,
    val colorIndex: Int,
    val note: String
)

// ---------------------------------------------------------------------------
// 校验辅助
// ---------------------------------------------------------------------------

private fun parseWeeksInput(raw: Any?, field: String, totalWeeks: Int): String {
    val tokens = when (raw) {
        is String -> {
            if (raw.isBlank()) return ""
            raw.split(',').map { it.trim() }
        }

        is List<*> -> {
            if (raw.isEmpty()) return ""
            raw.mapIndexed { index, value ->
                val number = value as? Number
                    ?: invalidArgument("$field[$index]: 必须是整数周次")
                val week = number.toInt()
                if (number.toDouble() % 1.0 != 0.0) invalidArgument("$field[$index]: 必须是整数周次")
                week.toString()
            }
        }

        else -> invalidArgument("$field: 必须是逗号分隔字符串或整数数组")
    }

    val out = TreeSet<Int>()
    tokens.forEach { token ->
        if (token.isEmpty()) invalidArgument("$field: 含空周次片段")
        val dash = token.indexOf('-')
        if (dash >= 0) {
            if (token.indexOf('-', dash + 1) >= 0) invalidArgument("$field: 无法解析周次区间「$token」")
            val from = token.substring(0, dash).trim().toIntOrNull()
                ?: invalidArgument("$field: 周次区间起点必须是整数")
            val to = token.substring(dash + 1).trim().toIntOrNull()
                ?: invalidArgument("$field: 周次区间终点必须是整数")
            if (from < 1 || to > totalWeeks || from > to) {
                invalidArgument("$field: 周次 $from-$to 超出当前范围 1–$totalWeeks；请先 timetable_update 调整总周数")
            }
            out.addAll(from..to)
        } else {
            val week = token.toIntOrNull() ?: invalidArgument("$field: 无法解析周次「$token」")
            if (week !in 1..totalWeeks) {
                invalidArgument("$field: 周次 $week 超出当前范围 1–$totalWeeks；请先 timetable_update 调整总周数")
            }
            out += week
        }
    }
    return out.joinToString(",")
}

private fun parseClockMinute(field: String, text: String): Int {
    if (text == "24:00") return 24 * 60
    val match = Regex("^(\\d{1,2}):(\\d{2})$").matchEntire(text.trim())
        ?: invalidArgument("$field: 时间格式必须是 HH:mm")
    val hour = match.groupValues[1].toInt()
    val minute = match.groupValues[2].toInt()
    if (hour !in 0..23 || minute !in 0..59) invalidArgument("$field: 时间必须在 00:00–24:00 之间")
    return hour * 60 + minute
}

private fun validateCourseValues(
    field: String,
    values: CourseValues,
    settings: TimetableSettings
): CourseValues {
    val name = values.name.trim()
    val periodCount = settings.periodCount
    if (periodCount <= 0) invalidArgument("$field: 当前课表没有节次，请先用 timetable_update 设置节数与时间")
    // 与 UI / Store 同一套校验与中文错误（core.courseValidationError）。
    courseValidationError(
        name = name, room = values.room, teacher = values.teacher, note = values.note,
        weekday = values.weekday, startPeriod = values.startPeriod, endPeriod = values.endPeriod,
        periodCount = periodCount, color = values.colorIndex, weeks = values.weeks,
        totalWeeks = settings.totalWeeks
    )?.let { invalidArgument(it) }
    return values.copy(name = name, weeks = values.weeks)
}

private fun courseValuesOf(entity: app.quipo.core.Merger.Entity): CourseValues = CourseValues(
    name = entity.stringField("name"),
    room = entity.stringField("room"),
    teacher = entity.stringField("teacher"),
    weekday = entity.intField("weekday", 1),
    startPeriod = entity.intField("startPeriod", 1),
    endPeriod = entity.intField("endPeriod", entity.intField("startPeriod", 1)),
    weeks = entity.stringField("weeks"),
    colorIndex = entity.intField("color", 0),
    note = entity.stringField("note")
)

private fun CourseValues.summary(): LinkedHashMap<String, Any?> = linkedMapOf(
    "name" to name,
    "room" to room,
    "teacher" to teacher,
    "weekday" to weekday,
    "weekdayName" to weekdayName(weekday),
    "startPeriod" to startPeriod,
    "endPeriod" to endPeriod,
    "weeks" to weeks,
    "colorIndex" to colorIndex,
    "note" to note
)

private data class ConflictOther(val index: Int?, val id: String?, val values: CourseValues)

private fun warningsFor(
    candidateIndex: Int,
    candidateId: String?,
    candidate: CourseValues,
    others: List<ConflictOther>
): List<LinkedHashMap<String, Any?>> = others.mapNotNull { other ->
    if (candidate.weekday != other.values.weekday) return@mapNotNull null
    val periodOverlap = candidate.startPeriod <= other.values.endPeriod &&
        other.values.startPeriod <= candidate.endPeriod
    if (!periodOverlap) return@mapNotNull null
    if (!weeksIntersect(candidate.weeks, other.values.weeks)) return@mapNotNull null
    linkedMapOf<String, Any?>(
        "index" to candidateIndex,
        "courseId" to candidateId,
        "conflictWithId" to other.id,
        "conflictWithIndex" to other.index,
        "type" to "weekday_period_weeks_overlap",
        "message" to "${weekdayName(candidate.weekday)} 第${candidate.startPeriod}-${candidate.endPeriod}节" +
            " 与${if (other.id != null) "课程 ${other.id}" else "本批第 ${(other.index ?: 0) + 1} 项"}" +
            "时间重叠且周次有交集"
    )
}

private fun nextAutoColor(used: MutableSet<Int>): Int {
    val free = (0..18).firstOrNull { it !in used }
    val picked = free ?: (used.size % 19)
    used += picked
    return picked
}

// ---------------------------------------------------------------------------
// timetable_update
// ---------------------------------------------------------------------------

private val periodsArgSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "start" to stringSchema("开始时间 HH:mm。"),
        "end" to stringSchema("结束时间 HH:mm。")
    )
)

private val timetableUpdateDataSchema: Map<String, Any?> = objectSchema(
    timetableSettingsSchema.schemaProperties().plus(
        linkedMapOf<String, Any?>(
            "changed" to booleanSchema("设置是否实际变化。"),
            "changedFields" to arraySchema(stringSchema("变化的设置字段。"), description = "变化的设置字段。"),
            "localOnly" to booleanSchema("恒为 false：课表设置是同步实体。"),
            "note" to stringSchema("同步说明。")
        )
    )
)

internal class TimetableUpdateTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "timetable_update",
        title = "修改课表设置",
        description = "修改课表设置：semesterMonday（会归一化到周一）、totalWeeks(1..40)、showWeekends、" +
            "showInactiveCourses、上午/下午/晚上节数(各 0..8)、每节分钟(15..120 且 5 的倍数)、课间分钟(0..30)。" +
            "任一节数/分钟变化会按 generatePeriods 重新生成节次时间；也可显式传 periods:[{start,end}] " +
            "（需递增不重叠，数量等于三类节数之和）。resetToDefaults=true 先恢复默认设置（不动课程），" +
            "其它字段可继续覆盖。$LOCAL_SETTINGS_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "semesterMonday" to stringSchema("学期第 1 周周一，yyyy-MM-dd；会归一化到周一。", pattern = DATE_PATTERN),
                "totalWeeks" to integerSchema("总周数。", minimum = 1, maximum = 40),
                "showWeekends" to booleanSchema("是否显示周末。"),
                "showInactiveCourses" to booleanSchema("是否显示非本周课程。"),
                "morningCount" to integerSchema("上午节数。", minimum = 0, maximum = 8),
                "afternoonCount" to integerSchema("下午节数。", minimum = 0, maximum = 8),
                "eveningCount" to integerSchema("晚上节数。", minimum = 0, maximum = 8),
                "periodMinutes" to integerSchema(
                    "每节分钟数；15..120 且为 5 的倍数。",
                    minimum = TimetableSettings.MIN_PERIOD_MINUTES,
                    maximum = TimetableSettings.MAX_PERIOD_MINUTES
                ),
                "breakMinutes" to integerSchema("课间分钟数。", minimum = 0, maximum = 30),
                "periods" to arraySchema(periodsArgSchema, description = "显式节次时间；与节数总和一致。"),
                "resetToDefaults" to booleanSchema("是否先恢复默认设置（不影响课程）。")
            ),
            required = emptyList()
        ).plus(mapOf("minProperties" to 1)),
        outputSchema = envelopeSchema(timetableUpdateDataSchema),
        annotations = writeAnnotations("修改课表设置", idempotent = true)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val before = readPort.timetable()
        val reset = arguments.boolArg("resetToDefaults") ?: false
        var updated = if (reset) TimetableSettings() else before

        arguments.stringArg("semesterMonday").let { raw ->
            if (raw != null) {
                val date = parseDateArg("semesterMonday", raw)
                updated = updated.copy(semesterMonday = TimetableSettings.mondayOf(date))
            }
        }
        arguments.intArg("totalWeeks")?.let { weeks ->
            if (weeks !in 1..40) invalidArgument("totalWeeks: 必须在 1..40 之间")
            updated = updated.copy(totalWeeks = weeks)
        }
        arguments.boolArg("showWeekends")?.let { updated = updated.copy(showWeekends = it) }
        arguments.boolArg("showInactiveCourses")?.let { updated = updated.copy(showInactiveCourses = it) }

        val morning = arguments.intArg("morningCount")
        val afternoon = arguments.intArg("afternoonCount")
        val evening = arguments.intArg("eveningCount")
        val periodMinutes = arguments.intArg("periodMinutes")
        val breakMinutes = arguments.intArg("breakMinutes")
        listOf("morningCount" to morning, "afternoonCount" to afternoon, "eveningCount" to evening)
            .forEach { (name, value) ->
                if (value != null && value !in 0..8) invalidArgument("$name: 必须在 0..8 之间")
            }
        if (periodMinutes != null) {
            if (periodMinutes !in TimetableSettings.MIN_PERIOD_MINUTES..TimetableSettings.MAX_PERIOD_MINUTES ||
                periodMinutes % TimetableSettings.STEP_MINUTES != 0
            ) {
                invalidArgument(
                    "periodMinutes: 必须在 ${TimetableSettings.MIN_PERIOD_MINUTES}.." +
                        "${TimetableSettings.MAX_PERIOD_MINUTES} 之间且为 ${TimetableSettings.STEP_MINUTES} 的倍数"
                )
            }
        }
        if (breakMinutes != null && breakMinutes !in 0..30) invalidArgument("breakMinutes: 必须在 0..30 之间")

        updated = updated.copy(
            morningCount = morning ?: updated.morningCount,
            afternoonCount = afternoon ?: updated.afternoonCount,
            eveningCount = evening ?: updated.eveningCount,
            periodMinutes = periodMinutes ?: updated.periodMinutes,
            breakMinutes = breakMinutes ?: updated.breakMinutes
        )
        val totalPeriods = updated.morningCount + updated.afternoonCount + updated.eveningCount
        if (totalPeriods < 1) invalidArgument("至少保留 1 节")
        if (totalPeriods > 24) invalidArgument("总节数最多 24")

        val explicitPeriods = arguments["periods"]
        if (explicitPeriods != null) {
            val list = explicitPeriods as? List<*> ?: invalidArgument("periods: 必须是数组")
            if (list.isEmpty()) invalidArgument("periods: 不能为空")
            val parsed = list.mapIndexed { index, item ->
                val map = item as? Map<*, *> ?: invalidArgument("periods[$index]: 必须是对象")
                val startText = map["start"] as? String
                    ?: invalidArgument("periods[$index].start: 必填 HH:mm")
                val endText = map["end"] as? String
                    ?: invalidArgument("periods[$index].end: 必填 HH:mm")
                val start = parseClockMinute("periods[$index].start", startText)
                val end = parseClockMinute("periods[$index].end", endText)
                if (start >= end) invalidArgument("periods[$index]: start 必须早于 end")
                PeriodTime(start, end)
            }
            parsed.forEachIndexed { index, period ->
                if (index > 0 && period.startMinute < parsed[index - 1].endMinute) {
                    invalidArgument("periods[$index]: 与上一节重叠（必须递增且不重叠）")
                }
            }
            val expected = updated.morningCount + updated.afternoonCount + updated.eveningCount
            if (parsed.size != expected) {
                invalidArgument("periods: 数量 ${parsed.size} 必须等于上午+下午+晚上节数之和 $expected")
            }
            updated = updated.copy(periods = parsed)
        } else if (morning != null || afternoon != null || evening != null ||
            periodMinutes != null || breakMinutes != null || reset
        ) {
            updated = updated.copy(
                periods = TimetableSettings.generatePeriods(
                    updated.morningCount,
                    updated.afternoonCount,
                    updated.eveningCount,
                    updated.periodMinutes,
                    updated.breakMinutes
                )
            )
        }

        val changedFields = buildList {
            if (before.semesterMonday != updated.semesterMonday) add("semesterMonday")
            if (before.totalWeeks != updated.totalWeeks) add("totalWeeks")
            if (before.showWeekends != updated.showWeekends) add("showWeekends")
            if (before.showInactiveCourses != updated.showInactiveCourses) add("showInactiveCourses")
            if (before.morningCount != updated.morningCount) add("morningCount")
            if (before.afternoonCount != updated.afternoonCount) add("afternoonCount")
            if (before.eveningCount != updated.eveningCount) add("eveningCount")
            if (before.periodMinutes != updated.periodMinutes) add("periodMinutes")
            if (before.breakMinutes != updated.breakMinutes) add("breakMinutes")
            if (before.periods != updated.periods) add("periods")
        }
        if (changedFields.isNotEmpty()) port.saveTimetable(updated)

        return linkedMapOf<String, Any?>().apply {
            putAll(timetableSettingsSummary(updated, ctx.zone))
            put("changed", changedFields.isNotEmpty())
            put("changedFields", changedFields)
            put("localOnly", false)
            put("note", LOCAL_SETTINGS_NOTE)
        }
    }
}

// ---------------------------------------------------------------------------
// courses_create_batch
// ---------------------------------------------------------------------------

private val courseCreateItemSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "name" to stringSchema("课程名；必填，trim 后非空。", minLength = 1, maxLength = 200),
        "room" to stringSchema("教室；可空。", maxLength = 500),
        "teacher" to stringSchema("老师；可空。", maxLength = 500),
        "weekday" to integerSchema("星期 1..7（周一=1）；默认 1。", minimum = 1, maximum = 7),
        "startPeriod" to integerSchema("开始节次；默认 1。", minimum = 1),
        "endPeriod" to integerSchema("结束节次；默认同 startPeriod。", minimum = 1),
        "weeks" to linkedMapOf<String, Any?>(
            "type" to listOf("string", "array"),
            "items" to integerSchema("周次。"),
            "description" to "周次：\"1,2,3\"、\"1-8\"、\"1,3,5-8\" 或 [1,2,3]；空=每周。"
        ),
        "colorIndex" to integerSchema(
            "颜色 0..18；省略时自动分配不同颜色。色表：" + ColorPalette.shortTableText() + "。",
            minimum = 0,
            maximum = 18
        ),
        "note" to stringSchema("备注；可空。", maxLength = 2000)
    ),
    required = listOf("name")
)

private val courseCreateResultSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "index" to integerSchema("输入数组下标（0-based）。"),
        "position" to integerSchema("第几项（1-based，便于人读）。"),
        "ok" to booleanSchema("该项是否创建成功。"),
        "id" to nullableStringSchema("创建成功时的课程 id。"),
        "course" to linkedMapOf<String, Any?>(
            "type" to listOf("object", "null"),
            "description" to "创建成功时的课程摘要。"
        ),
        "error" to nullableStringSchema("失败原因（安全摘要）。")
    )
)

private val courseWarningSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "index" to integerSchema("本批输入下标（0-based）。"),
        "courseId" to nullableStringSchema("本批课程 id。"),
        "conflictWithId" to nullableStringSchema("冲突的已有课程 id。"),
        "conflictWithIndex" to nullableIntegerSchema("冲突的同批课程下标。"),
        "type" to stringSchema("冲突类型。"),
        "message" to stringSchema("可读提示。")
    )
)

private val coursesCreateBatchDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "items" to arraySchema(courseCreateResultSchema, description = "逐项结果，顺序与输入一致。"),
        "created" to integerSchema("成功创建数量。", minimum = 0),
        "errors" to integerSchema("失败数量。", minimum = 0),
        "warnings" to arraySchema(courseWarningSchema, description = "同星期/节次相交/周次有交集的提醒；不影响创建。"),
        "sync" to syncHintSchema
    )
)

internal class CoursesCreateBatchTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "courses_create_batch",
        title = "批量创建课程",
        description = "一次创建 1–60 门课程。每项 name 必填；weekday 1..7；startPeriod/endPeriod 必须在当前节次范围内且 " +
            "start<=end；weeks 支持 \"1,2,3\"、\"1-8\"、\"1,3,5-8\" 或 [1,2,3]（空=每周），范围 1..totalWeeks；" +
            "colorIndex 省略时自动分配不同颜色。逐项校验/创建，某项失败不影响其它项；" +
            "与已有/同批课程同星期、节次相交且周次有交集时只返回 warnings，仍会创建。" +
            "越界错误会提示先用 timetable_update 调整设置。课程会同步到手机。$WRITE_UNTRUSTED_NOTE",
        inputSchema = objectSchema(
            linkedMapOf(
                "courses" to linkedMapOf<String, Any?>(
                    "type" to "array",
                    "items" to courseCreateItemSchema,
                    "description" to "课程列表（1–60 项）。",
                    "minItems" to 1,
                    "maxItems" to MAX_COURSES_PER_BATCH
                )
            ),
            required = listOf("courses")
        ),
        outputSchema = envelopeSchema(coursesCreateBatchDataSchema),
        annotations = writeAnnotations("批量创建课程", idempotent = false)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val raw = arguments["courses"] as? List<*> ?: invalidArgument("courses: 必须是数组")
        if (raw.isEmpty()) invalidArgument("courses: 至少 1 项")
        if (raw.size > MAX_COURSES_PER_BATCH) invalidArgument("courses: 最多 $MAX_COURSES_PER_BATCH 项")
        val settings = readPort.timetable()
        val existing = readPort.courses().map { courseValuesOf(it) to it.id }
        val accepted = mutableListOf<Triple<Int, String, CourseValues>>()
        val usedColors = existing.mapNotNull { it.first.colorIndex }.toMutableSet()
        val warnings = mutableListOf<LinkedHashMap<String, Any?>>()
        val items = mutableListOf<LinkedHashMap<String, Any?>>()
        var created = 0
        var errors = 0

        raw.forEachIndexed { index, item ->
            val position = index + 1
            val map = item as? Map<*, *>
            if (map == null) {
                errors++
                items += linkedMapOf(
                    "index" to index,
                    "position" to position,
                    "ok" to false,
                    "id" to null,
                    "course" to null,
                    "error" to linkedMapOf<String, Any?>(
                        "code" to "INVALID_ARGUMENT",
                        "message" to "必须是对象"
                    )
                )
                return@forEachIndexed
            }
            try {
                @Suppress("UNCHECKED_CAST")
                val args = map as Map<String, Any?>
                val colorRaw = args["colorIndex"]
                val color = if (colorRaw == null) nextAutoColor(usedColors) else {
                    val value = intValue("courses[$index].colorIndex", colorRaw)
                    if (value !in 0..18) invalidArgument("courses[$index].colorIndex: 必须在 0–18 之间")
                    usedColors += value
                    value
                }
                val values = validateCourseValues(
                    "courses[$index]",
                    CourseValues(
                        name = args["name"] as? String ?: invalidArgument("courses[$index].name: 必填"),
                        room = args["room"] as? String ?: "",
                        teacher = args["teacher"] as? String ?: "",
                        weekday = args["weekday"]?.let { intValue("courses[$index].weekday", it) }
                            ?: invalidArgument("courses[$index].weekday: 必填"),
                        startPeriod = args["startPeriod"]?.let { intValue("courses[$index].startPeriod", it) }
                            ?: invalidArgument("courses[$index].startPeriod: 必填"),
                        endPeriod = args["endPeriod"]?.let { intValue("courses[$index].endPeriod", it) }
                            ?: args["startPeriod"]?.let { intValue("courses[$index].startPeriod", it) } ?: 1,
                        weeks = parseWeeksInput(args["weeks"] ?: "", "courses[$index].weeks", settings.totalWeeks),
                        colorIndex = color,
                        note = args["note"] as? String ?: ""
                    ),
                    settings
                )
                val result = port.createCourse(
                    CourseCreateInput(
                        name = values.name,
                        room = values.room,
                        teacher = values.teacher,
                        weekday = values.weekday,
                        startPeriod = values.startPeriod,
                        endPeriod = values.endPeriod,
                        weeks = values.weeks,
                        colorIndex = values.colorIndex,
                        note = values.note
                    )
                )
                created++
                accepted += Triple(index, result.id, values)
                val others = existing.map { ConflictOther(null, it.second, it.first) } +
                    accepted.filter { it.first != index }.map { ConflictOther(it.first, it.second, it.third) }
                warnings += warningsFor(index, result.id, values, others)
                items += linkedMapOf(
                    "index" to index,
                    "position" to position,
                    "ok" to true,
                    "id" to result.id,
                    "course" to values.summary(),
                    "error" to null
                )
            } catch (e: McpToolException) {
                errors++
                items += linkedMapOf(
                    "index" to index,
                    "position" to position,
                    "ok" to false,
                    "id" to null,
                    "course" to null,
                    "error" to linkedMapOf<String, Any?>(
                        "code" to e.code,
                        "message" to (e.message ?: e.code)
                    )
                )
            } catch (_: Exception) {
                errors++
                items += linkedMapOf(
                    "index" to index,
                    "position" to position,
                    "ok" to false,
                    "id" to null,
                    "course" to null,
                    "error" to linkedMapOf<String, Any?>(
                        "code" to "INTERNAL",
                        "message" to "创建失败（内部错误）"
                    )
                )
            }
        }

        return linkedMapOf<String, Any?>(
            "items" to items,
            "created" to created,
            "errors" to errors,
            "warnings" to warnings.take(MAX_COURSE_WARNINGS),
            "sync" to syncHint(readPort.syncStatus(), SCOPE_COURSES)
        )
    }
}

// ---------------------------------------------------------------------------
// courses_update
// ---------------------------------------------------------------------------

private val coursesUpdateDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "course" to courseSummarySchema,
        "changed" to booleanSchema("是否有字段实际变化。"),
        "changedFields" to arraySchema(stringSchema("变化字段。"), description = "变化字段。"),
        "warnings" to arraySchema(courseWarningSchema, description = "与其它课程的时间冲突提醒。"),
        "sync" to syncHintSchema
    )
)

internal class CoursesUpdateTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "courses_update",
        title = "修改课程",
        description = "按 id 修改单门课程：name/room/teacher/weekday/startPeriod/endPeriod/weeks/colorIndex/note。" +
            "未传字段不变；room/teacher/note 传空串表示清空；weeks 传空串表示每周，支持 \"1-8\" 区间。" +
            "校验同 courses_create_batch；不存在返回 NOT_FOUND；返回更新后课程与冲突 warnings。课程会同步到手机。",
        inputSchema = objectSchema(
            linkedMapOf(
                "id" to stringSchema("课程 id（1–128 字符）。", minLength = 1, maxLength = MAX_ID_LENGTH),
                "name" to stringSchema("课程名；trim 后非空。", minLength = 1, maxLength = 200),
                "room" to stringSchema("教室；空串清空。", maxLength = 500),
                "teacher" to stringSchema("老师；空串清空。", maxLength = 500),
                "weekday" to integerSchema("星期 1..7。", minimum = 1, maximum = 7),
                "startPeriod" to integerSchema("开始节次。", minimum = 1),
                "endPeriod" to integerSchema("结束节次。", minimum = 1),
                "weeks" to linkedMapOf<String, Any?>(
                    "type" to listOf("string", "array"),
                    "items" to integerSchema("周次。"),
                    "description" to "周次：字符串（支持区间）或整数数组；空串=每周。"
                ),
                "colorIndex" to integerSchema(
                    "颜色 0..18。色表：" + ColorPalette.shortTableText() + "。",
                    minimum = 0,
                    maximum = 18
                ),
                "note" to stringSchema("备注；空串清空。", maxLength = 2000)
            ),
            required = listOf("id")
        ).plus(mapOf("minProperties" to 2)),
        outputSchema = envelopeSchema(coursesUpdateDataSchema),
        annotations = writeAnnotations("修改课程", idempotent = true)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val id = requireIdArg("id", arguments.stringArg("id"))
        val current = readPort.entity("course", id) ?: notFound("id: 未找到课程")
        val settings = readPort.timetable()
        val before = courseValuesOf(current)
        var values = before
        var patch = CoursePatch()

        if (arguments.containsKey("name")) {
            val name = arguments.stringArg("name") ?: invalidArgument("name: 必须是字符串")
            values = values.copy(name = name)
            patch = patch.copy(name = FieldUpdate.Set(name.trim()))
        }
        if (arguments.containsKey("room")) {
            val room = arguments.stringArg("room") ?: invalidArgument("room: 必须是字符串")
            values = values.copy(room = room)
            patch = patch.copy(room = FieldUpdate.Set(room))
        }
        if (arguments.containsKey("teacher")) {
            val teacher = arguments.stringArg("teacher") ?: invalidArgument("teacher: 必须是字符串")
            values = values.copy(teacher = teacher)
            patch = patch.copy(teacher = FieldUpdate.Set(teacher))
        }
        if (arguments.containsKey("weekday")) {
            val weekday = arguments.intArg("weekday") ?: invalidArgument("weekday: 必须是整数")
            values = values.copy(weekday = weekday)
            patch = patch.copy(weekday = FieldUpdate.Set(weekday))
        }
        if (arguments.containsKey("startPeriod")) {
            val start = arguments.intArg("startPeriod") ?: invalidArgument("startPeriod: 必须是整数")
            values = values.copy(startPeriod = start)
            patch = patch.copy(startPeriod = FieldUpdate.Set(start))
        }
        if (arguments.containsKey("endPeriod")) {
            val end = arguments.intArg("endPeriod") ?: invalidArgument("endPeriod: 必须是整数")
            values = values.copy(endPeriod = end)
            patch = patch.copy(endPeriod = FieldUpdate.Set(end))
        }
        if (arguments.containsKey("weeks")) {
            val weeks = parseWeeksInput(arguments["weeks"], "weeks", settings.totalWeeks)
            values = values.copy(weeks = weeks)
            patch = patch.copy(weeks = FieldUpdate.Set(weeks))
        }
        if (arguments.containsKey("colorIndex")) {
            val color = arguments.intArg("colorIndex") ?: invalidArgument("colorIndex: 必须是整数")
            values = values.copy(colorIndex = color)
            patch = patch.copy(colorIndex = FieldUpdate.Set(color))
        }
        if (arguments.containsKey("note")) {
            val note = arguments.stringArg("note") ?: invalidArgument("note: 必须是字符串")
            values = values.copy(note = note)
            patch = patch.copy(note = FieldUpdate.Set(note))
        }
        if (patch.isEmpty) invalidArgument("至少提供一个可修改字段")

        val valid = validateCourseValues("course", values, settings)
        val outcome = port.updateCourse(id, patch) ?: notFound("id: 未找到课程")
        val others = readPort.courses()
            .filter { it.id != id }
            .map { ConflictOther(null, it.id, courseValuesOf(it)) }
        return linkedMapOf<String, Any?>(
            "course" to courseSummary(outcome.entity),
            "changed" to outcome.changed,
            "changedFields" to outcome.changedFields.sorted(),
            "warnings" to warningsFor(0, id, valid, others),
            "sync" to syncHint(readPort.syncStatus(), SCOPE_COURSES)
        )
    }
}

// ---------------------------------------------------------------------------
// timetable_start_new
// ---------------------------------------------------------------------------

private val startNewDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "status" to stringSchema("approved / denied / timeout / cancelled / noop。"),
        "confirmed" to booleanSchema("是否真正批准并执行。"),
        "batchId" to nullableStringSchema("确认批次 id；noop 时为 null。"),
        "archiveId" to nullableIntegerSchema("新归档 id；未执行时为 null。"),
        "archiveName" to nullableStringSchema("归档名称。"),
        "courseCount"  to integerSchema("归档的课程数。", minimum = 0),
        "deletedCount" to integerSchema("已删除课程数。", minimum = 0),
        "localOnlyArchive" to booleanSchema("恒为 true：归档只在本机。"),
        "message" to stringSchema("结果说明。"),
        "sync" to syncHintSchema
    )
)

internal class TimetableStartNewTool(
    private val port: McpWritePort,
    private val readPort: McpDataPort,
    private val confirm: ((TimetableStartNewRequest) -> TimetableStartNewDecision)?,
    private val nowProvider: () -> Long
) : McpTool {

    override val def: McpToolDef = McpToolDef(
        name = "timetable_start_new",
        title = "开始新课表",
        description = "仅在用户明确要求「开始新课表/换新课表/清空重排」时调用：先弹桌面确认框" +
            "（默认取消，90 秒超时，拒绝/超时/取消零改动），批准后把当前课表设置与课程归档到本机历史课表，" +
            "再清空全部课程（逐条删除并同步到手机）。没有课程时返回 noop，不弹窗。" +
            "归档只保存在本机；课程删除会同步。不得擅自调用。",
        inputSchema = objectSchema(linkedMapOf(), required = emptyList()),
        outputSchema = envelopeSchema(startNewDataSchema),
        annotations = writeAnnotations("开始新课表", idempotent = false)
    )

    override fun call(arguments: Map<String, Any?>, ctx: ToolContext): Any? {
        val settings = readPort.timetable()
        val courses = readPort.courses()
        if (courses.isEmpty()) {
            return linkedMapOf<String, Any?>(
                "status" to "noop",
                "confirmed" to false,
                "batchId" to null,
                "archiveId" to null,
                "archiveName" to null,
                "courseCount" to 0,
                "clearedCourses" to 0,
                "deletedCount" to 0,
                "localOnlyArchive" to true,
                "errorCode" to null,
                "message" to "当前没有课程，无需归档或清空。",
                "sync" to syncHint(readPort.syncStatus(), SCOPE_COURSES)
            )
        }
        val archiveName = "${settings.semesterMonday.year} 学期 · ${settings.totalWeeks} 周"
        val payload = TimetableCodec.encode(settings, courses.map { it.toCourseProjection() })
        val now = nowProvider()
        val request = TimetableStartNewRequest(
            batchId = UUID.randomUUID().toString(),
            courseCount = courses.size,
            archiveName = archiveName,
            requestedAt = now,
            expiresAt = now + McpDeleteCoordinator.CONFIRM_TIMEOUT_MS_DEFAULT,
            origin = ctx.origin,
            clientName = ctx.clientName
        )
        val decision = if (confirm == null) {
            TimetableStartNewDecision.CANCELLED
        } else {
            try {
                confirm(request)
            } catch (_: Exception) {
                TimetableStartNewDecision.CANCELLED
            }
        }
        if (decision != TimetableStartNewDecision.APPROVED) {
            val status = when (decision) {
                TimetableStartNewDecision.DENIED -> "denied"
                TimetableStartNewDecision.TIMEOUT -> "timeout"
                else -> "cancelled"
            }
            return linkedMapOf<String, Any?>(
                "status" to status,
                "confirmed" to false,
                "batchId" to request.batchId,
                "archiveId" to null,
                "archiveName" to null,
                "courseCount" to courses.size,
                "clearedCourses" to 0,
                "deletedCount" to 0,
                "localOnlyArchive" to true,
                "errorCode" to null,
                "message" to "未确认，课表一项都未改动。",
                "sync" to syncHint(readPort.syncStatus(), SCOPE_COURSES)
            )
        }

        val outcome = port.startNewTimetable(archiveName, payload, courses.size)
        return linkedMapOf<String, Any?>(
            "status" to "approved",
            "confirmed" to true,
            "batchId" to request.batchId,
            "archiveId" to outcome.archiveId,
            "archiveName" to outcome.archiveName,
            "courseCount" to outcome.courseCount,
            "clearedCourses" to outcome.deletedCount,
            "deletedCount" to outcome.deletedCount,
            "localOnlyArchive" to true,
            "errorCode" to null,
            "message" to "旧课表已归档到本机历史课表，课程已清空；可在「课表设置→历史课表」查看。",
            "sync" to syncHint(readPort.syncStatus(), SCOPE_COURSES)
        )
    }
}
