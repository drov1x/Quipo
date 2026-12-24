package app.quipo.ai.tools

import app.quipo.ai.data.AiDataPort
import app.quipo.ai.data.AiEntity
import app.quipo.ai.data.AiWritePort
import app.quipo.ai.data.CourseCreateInput
import app.quipo.ai.data.CoursePatch
import app.quipo.ai.data.FieldUpdate
import app.quipo.ai.data.intField
import app.quipo.ai.data.isProvided
import app.quipo.ai.data.providedValueOrNull
import app.quipo.ai.data.stringField
import app.quipo.ai.tool.AiTool
import app.quipo.ai.tool.AiToolAnnotations
import app.quipo.ai.tool.AiToolContext
import app.quipo.ai.tool.AiToolDef
import app.quipo.ai.tool.AiToolException
import app.quipo.domain.TimetableSettings
import app.quipo.domain.parseWeeks
import java.util.UUID

// ---------------------------------------------------------------------------
// 课表写/动作工具：timetable_update / courses_create_batch / courses_update /
// timetable_start_new
//
// 课程走现有 DAO（同步触发器产生 outbox），设置走 TimetablePrefs，
// 「开始新课表」归档成功后才清空课程。
// ---------------------------------------------------------------------------

private const val MAX_COURSES_PER_BATCH = 60
private const val MAX_WARNINGS = 40

private fun requireCourseName(raw: String?): String {
    val name = raw?.trim().orEmpty()
    if (name.isEmpty()) invalidArgument("name: 必填且不能为空白")
    if (name.codePointCount(0, name.length) > MAX_COURSE_NAME_LENGTH) {
        invalidArgument("name: 长度不能超过 $MAX_COURSE_NAME_LENGTH 个字符")
    }
    return name
}

private fun requireCourseText(field: String, raw: String?, max: Int = MAX_COURSE_TEXT_LENGTH): String {
    val text = raw ?: ""
    if (text.codePointCount(0, text.length) > max) {
        invalidArgument("$field: 长度不能超过 $max 个字符")
    }
    return text
}

private fun requireColor(raw: Int?): Int? {
    if (raw == null) return null
    if (raw !in LIST_COLOR_INDEX_MIN..LIST_COLOR_INDEX_MAX) {
        invalidArgument("colorIndex: 必须在 $LIST_COLOR_INDEX_MIN–$LIST_COLOR_INDEX_MAX 之间")
    }
    return raw
}

/**
 * 周次归一：接受 `[1,2,3]`、`"1,2,3"`、`"1-8"`、`"1,3,5-8"`；空/空串=每周（""）。
 * 结果升序去重、逗号分隔；越界 1..totalWeeks 报错。
 */
internal fun normalizeWeeks(raw: Any?, totalWeeks: Int, field: String = "weeks"): String {
    if (raw == null) return ""
    val values = LinkedHashSet<Int>()
    fun add(value: Int) {
        if (value !in 1..totalWeeks) {
            invalidArgument("$field: 周次 $value 越界（当前总周数 $totalWeeks，先 timetable_update 调整）")
        }
        values += value
    }

    when (raw) {
        is List<*> -> raw.forEachIndexed { index, item ->
            val number = item as? Number
                ?: invalidArgument("$field[$index]: 必须是整数周次")
            val value = number.toInt()
            if (number.toDouble() % 1.0 != 0.0) invalidArgument("$field[$index]: 必须是整数周次")
            add(value)
        }

        is String -> {
            val text = raw.trim()
            if (text.isEmpty()) return ""
            text.split(',').forEach { tokenRaw ->
                val token = tokenRaw.trim()
                if (token.isEmpty()) invalidArgument("$field: 不能有空项（如 1,,3）")
                if ('-' in token) {
                    val parts = token.split('-')
                    if (parts.size != 2) invalidArgument("$field: 区间格式必须是 A-B")
                    val from = parts[0].trim().toIntOrNull()
                        ?: invalidArgument("$field: 区间起点不是整数：$token")
                    val to = parts[1].trim().toIntOrNull()
                        ?: invalidArgument("$field: 区间终点不是整数：$token")
                    if (from > to) invalidArgument("$field: 区间起点不能大于终点：$token")
                    for (value in from..to) add(value)
                } else {
                    add(token.toIntOrNull() ?: invalidArgument("$field: 不是整数周次：$token"))
                }
            }
        }

        else -> invalidArgument("$field: 必须是周次数组或逗号分隔字符串")
    }
    return values.sorted().joinToString(",")
}

/** 两个周次集合是否有交集（空集合 = 每周，视为与任何周次相交）。 */
internal fun weeksIntersect(a: String, b: String): Boolean {
    val setA = parseWeeks(a)
    val setB = parseWeeks(b)
    if (setA.isEmpty() || setB.isEmpty()) return true
    return setA.any { it in setB }
}

/** 课程冲突提醒（同 weekday、节次区间相交、周次有交集）。 */
internal fun courseConflictWarnings(
    candidate: AiEntity,
    others: List<AiEntity>,
    index: Int = 0,
    courseId: String? = candidate.id,
    indexOfCourse: (String) -> Int? = { null }
): List<LinkedHashMap<String, Any?>> {
    val weekday = candidate.intField("weekday", 1)
    val start = candidate.intField("startPeriod", 1)
    val end = candidate.intField("endPeriod", start)
    val weeks = candidate.stringField("weeks")
    val name = candidate.stringField("name")
    val warnings = mutableListOf<LinkedHashMap<String, Any?>>()
    for (other in others) {
        if (other.id == candidate.id) continue
        if (other.intField("weekday", 1) != weekday) continue
        val otherStart = other.intField("startPeriod", 1)
        val otherEnd = other.intField("endPeriod", otherStart)
        if (end < otherStart || otherEnd < start) continue
        if (!weeksIntersect(weeks, other.stringField("weeks"))) continue
        val weeksText = if (weeks.isBlank() || other.stringField("weeks").isBlank()) "周次重叠" else "周次有交集"
        warnings += linkedMapOf(
            "index" to index,
            "courseId" to courseId,
            "conflictWithId" to other.id,
            "conflictWithIndex" to indexOfCourse(other.id),
            "type" to "time_overlap",
            "message" to ("「$name」与「${other.stringField("name")}」在${weekdayLabel(weekday)} " +
                "第${start}-${end}节 $weeksText（已创建，仅提醒）")
        )
    }
    return warnings
}

// ---------------------------------------------------------------------------
// timetable_update
// ---------------------------------------------------------------------------

private val timetableUpdateDataSchema: Map<String, Any?> = objectSchema(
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
                    "end" to stringSchema("结束 HH:mm。"),
                    "startMinute" to integerSchema("开始（当天第几分钟）。"),
                    "endMinute" to integerSchema("结束（当天第几分钟）。"),
                    "section" to stringSchema("上午/下午/晚上。")
                )
            ),
            description = "节次时间表。"
        ),
        "today" to stringSchema("今天 yyyy-MM-dd。"),
        "currentWeek" to integerSchema("今天属于第几周。"),
        "courseCount" to integerSchema("课程数。"),
        "archiveCount" to integerSchema("归档数。"),
        "changedFields" to arraySchema(stringSchema("实际变化的设置字段。"), description = "实际变化的字段名。")
    )
)

internal class TimetableUpdateTool(
    private val writePort: AiWritePort,
    private val readPort: AiDataPort
) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "timetable_update",
        title = "修改课表设置",
        description = "修改课表设置（patch 至少一个字段）：semesterMonday（任意日期会归一到当周周一）、" +
            "totalWeeks（1–40）、showWeekends、showInactiveCourses、上午/下午/晚上节数、" +
            "periodMinutes（15–120，5 分钟一档）、breakMinutes（0–30，5 分钟一档）。" +
            "节数或时长任一变化会按 generatePeriods 重新生成节次时间；也可显式传 periods:[{start,end}]" +
            "（HH:mm，必须递增不重叠，数量等于上午+下午+晚上节数）。resetToDefaults=true 恢复默认设置（不动课程）。" +
            "设置只在本机，不会同步到其它设备。返回更新后的设置。",
        inputSchema = withKeywords(
            objectSchema(
                linkedMapOf(
                    "semesterMonday" to stringSchema("第 1 周周一（或该周任意一天），yyyy-MM-dd；会归一化到周一。", pattern = DATE_PATTERN),
                    "totalWeeks" to integerSchema("本学期总周数。", minimum = 1, maximum = 40),
                    "showWeekends" to booleanSchema("是否显示周末。"),
                    "showInactiveCourses" to booleanSchema("是否显示非本周课程。"),
                    "morningCount" to integerSchema("上午节数。", minimum = 0, maximum = 8),
                    "afternoonCount" to integerSchema("下午节数。", minimum = 0, maximum = 8),
                    "eveningCount" to integerSchema("晚上节数。", minimum = 0, maximum = 6),
                    "periodMinutes" to integerSchema("每节分钟数。", minimum = 15, maximum = 120),
                    "breakMinutes" to integerSchema("课间分钟数。", minimum = 0, maximum = 30),
                    "periods" to arraySchema(
                        objectSchema(
                            linkedMapOf(
                                "start" to stringSchema("开始 HH:mm。", pattern = "^([01]\\d|2[0-3]):[0-5]\\d$"),
                                "end" to stringSchema("结束 HH:mm。", pattern = "^([01]\\d|2[0-3]):[0-5]\\d$")
                            )
                        ),
                        description = "显式节次时间；数量必须等于上午+下午+晚上节数。",
                        maxItems = 40
                    ),
                    "resetToDefaults" to booleanSchema("恢复默认设置（不动课程）；与其它字段同时给时先重置再应用。")
                ),
                required = emptyList()
            ),
            "minProperties" to 1
        ),
        outputSchema = envelopeSchema(timetableUpdateDataSchema),
        annotations = writeAnnotations("修改课表设置", idempotent = true)
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val today = localDateOf(ctx.nowMillis, ctx.zone)
        val current = readPort.timetable()
        val reset = arguments.boolArg("resetToDefaults") == true
        var anyProvided = reset
        var settings = if (reset) {
            TimetableSettings(semesterMonday = TimetableSettings.defaultSemesterMonday(today))
        } else {
            current
        }
        var regenerate = reset

        arguments.stringArg("semesterMonday")?.let { raw ->
            anyProvided = true
            settings = settings.copy(
                semesterMonday = TimetableSettings.mondayOf(parseDateArg("semesterMonday", raw))
            )
        }
        arguments.intArg("totalWeeks")?.let { weeks ->
            anyProvided = true
            if (weeks !in 1..40) invalidArgument("totalWeeks: 必须在 1–40 之间")
            settings = settings.copy(totalWeeks = weeks)
        }
        arguments.boolArg("showWeekends")?.let { anyProvided = true; settings = settings.copy(showWeekends = it) }
        arguments.boolArg("showInactiveCourses")?.let {
            anyProvided = true
            settings = settings.copy(showInactiveCourses = it)
        }
        arguments.intArg("morningCount")?.let {
            anyProvided = true
            if (it !in 0..8) invalidArgument("morningCount: 必须在 0–8 之间")
            settings = settings.copy(morningCount = it); regenerate = true
        }
        arguments.intArg("afternoonCount")?.let {
            anyProvided = true
            if (it !in 0..8) invalidArgument("afternoonCount: 必须在 0–8 之间")
            settings = settings.copy(afternoonCount = it); regenerate = true
        }
        arguments.intArg("eveningCount")?.let {
            anyProvided = true
            if (it !in 0..8) invalidArgument("eveningCount: 必须在 0–8 之间")
            settings = settings.copy(eveningCount = it); regenerate = true
        }
        arguments.intArg("periodMinutes")?.let {
            anyProvided = true
            if (it !in TimetableSettings.MIN_PERIOD_MINUTES..TimetableSettings.MAX_PERIOD_MINUTES || it % TimetableSettings.STEP_MINUTES != 0) {
                invalidArgument(
                    "periodMinutes: 必须在 ${TimetableSettings.MIN_PERIOD_MINUTES}–" +
                        "${TimetableSettings.MAX_PERIOD_MINUTES} 之间且为 ${TimetableSettings.STEP_MINUTES} 的倍数"
                )
            }
            settings = settings.copy(periodMinutes = it); regenerate = true
        }
        arguments.intArg("breakMinutes")?.let {
            anyProvided = true
            if (it !in 0..30) {
                invalidArgument("breakMinutes: 必须在 0–30 之间")
            }
            settings = settings.copy(breakMinutes = it); regenerate = true
        }

        // 新保存统一：合计 1..24；合计 0 明确拒绝（不静默改默认）
        val countSum = settings.morningCount + settings.afternoonCount + settings.eveningCount
        if (countSum == 0) invalidArgument("至少保留1节")
        if (countSum > 24) invalidArgument("每天最多 24 节")

        val explicitPeriods: List<Pair<Int, Int>>? = when (val raw = arguments["periods"]) {
            null -> null
            is List<*> -> {
                anyProvided = true
                if (raw.isEmpty()) invalidArgument("periods: 不能为空")
                raw.mapIndexed { index, item ->
                    val map = item as? Map<*, *> ?: invalidArgument("periods[$index]: 必须是对象")
                    val start = parseClock(map["start"], "periods[$index].start")
                    val end = parseClock(map["end"], "periods[$index].end")
                    if (end <= start) invalidArgument("periods[$index]: 结束时间必须晚于开始时间")
                    start to end
                }
            }

            else -> invalidArgument("periods: 必须是数组")
        }

        if (!anyProvided) invalidArgument("至少提供一个要修改的设置字段")

        val expectedCount = settings.morningCount + settings.afternoonCount + settings.eveningCount
        if (expectedCount <= 0) invalidArgument("节数: 上午+下午+晚上至少 1 节")

        if (explicitPeriods != null) {
            if (explicitPeriods.size != expectedCount) {
                invalidArgument("periods: 数量 ${explicitPeriods.size} 与上午+下午+晚上节数 $expectedCount 不一致")
            }
            var previousEnd = -1
            explicitPeriods.forEachIndexed { index, (start, end) ->
                if (start < previousEnd) {
                    invalidArgument("periods[$index]: 必须递增且不能与上一节重叠")
                }
                previousEnd = end
            }
            settings = settings.copy(periods = explicitPeriods.map { (start, end) ->
                app.quipo.domain.PeriodTime(start, end)
            })
        } else if (regenerate) {
            settings = settings.copy(
                periods = TimetableSettings.generatePeriods(
                    morning = settings.morningCount,
                    afternoon = settings.afternoonCount,
                    evening = settings.eveningCount,
                    periodMinutes = settings.periodMinutes,
                    breakMinutes = settings.breakMinutes
                )
            )
        }

        val saved = writePort.saveTimetable(settings)
        val changedFields = changedTimetableFields(current, saved)
        return timetableMap(
            settings = saved,
            today = today,
            courseCount = 0,
            archiveCount = 0,
            zone = ctx.zone
        ).apply {
            remove("today")
            remove("currentWeek")
            remove("inSemester")
            remove("courseCount")
            remove("archiveCount")
            put("changed", changedFields.isNotEmpty())
            put("changedFields", changedFields)
            put("localOnly", false)
            put("note", "课表设置会跨设备同步；历史课表归档只保存在本机。")
        }
    }

    private fun parseClock(raw: Any?, field: String): Int {
        val text = raw as? String ?: invalidArgument("$field: 必须是 HH:mm 字符串")
        val match = Regex("^([01]\\d|2[0-3]):([0-5]\\d)$").matchEntire(text)
            ?: invalidArgument("$field: 必须是 HH:mm（如 08:00）")
        return match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
    }

    private fun changedTimetableFields(before: TimetableSettings, after: TimetableSettings): List<String> = buildList {
        if (before.semesterMonday != after.semesterMonday) add("semesterMonday")
        if (before.totalWeeks != after.totalWeeks) add("totalWeeks")
        if (before.showWeekends != after.showWeekends) add("showWeekends")
        if (before.showInactiveCourses != after.showInactiveCourses) add("showInactiveCourses")
        if (before.morningCount != after.morningCount) add("morningCount")
        if (before.afternoonCount != after.afternoonCount) add("afternoonCount")
        if (before.eveningCount != after.eveningCount) add("eveningCount")
        if (before.periodMinutes != after.periodMinutes) add("periodMinutes")
        if (before.breakMinutes != after.breakMinutes) add("breakMinutes")
        if (before.periods != after.periods) add("periods")
    }
}

// ---------------------------------------------------------------------------
// courses_create_batch
// ---------------------------------------------------------------------------

private data class ParsedCourse(
    val index: Int,
    val input: CourseCreateInput,
    val colorProvided: Boolean
)

private fun parseCourseItem(raw: Any?, index: Int, settings: TimetableSettings): ParsedCourse {
    val map = raw as? Map<*, *> ?: invalidArgument("courses[$index]: 必须是对象")
    @Suppress("UNCHECKED_CAST")
    val args = map as Map<String, Any?>
    val allowed = setOf(
        "name", "room", "teacher", "weekday", "startPeriod", "endPeriod", "weeks", "colorIndex", "note"
    )
    args.keys.forEach { key ->
        if (key !in allowed) invalidArgument("courses[$index]: 不支持字段 $key")
    }
    val name = requireCourseName(args["name"] as? String)
    val room = requireCourseText("room", args["room"] as? String)
    val teacher = requireCourseText("teacher", args["teacher"] as? String)
    val note = requireCourseText("note", args["note"] as? String, MAX_COURSE_NOTE_LENGTH)
    val weekday = (args["weekday"] as? Number)?.toInt() ?: invalidArgument("courses[$index].weekday: 必填")
    if (weekday !in 1..7) invalidArgument("courses[$index].weekday: 必须在 1–7 之间")
    val start = (args["startPeriod"] as? Number)?.toInt()
        ?: invalidArgument("courses[$index].startPeriod: 必填")
    val end = (args["endPeriod"] as? Number)?.toInt() ?: start
    if (settings.periodCount <= 0) {
        invalidArgument("courses[$index]: 课表还没有节次时间，请先 timetable_update 设置节数")
    }
    if (start !in 1..settings.periodCount || end !in 1..settings.periodCount) {
        invalidArgument(
            "courses[$index]: 节次必须在 1–${settings.periodCount} 之间（先 timetable_update 调整节数）"
        )
    }
    if (start > end) invalidArgument("courses[$index]: startPeriod 不能大于 endPeriod")
    // 新写不再落“空串=每周”：规范成显式 1..totalWeeks；旧数据读取仍兼容空串
    val weeks = normalizeWeeks(args["weeks"], settings.totalWeeks, "courses[$index].weeks")
        .ifBlank { (1..settings.totalWeeks).joinToString(",") }
    val colorIndex = requireColor((args["colorIndex"] as? Number)?.toInt())
    return ParsedCourse(
        index = index,
        input = CourseCreateInput(
            name = name,
            room = room,
            teacher = teacher,
            weekday = weekday,
            startPeriod = start,
            endPeriod = end,
            weeks = weeks,
            colorIndex = colorIndex ?: 0,
            note = note
        ),
        colorProvided = args.containsKey("colorIndex")
    )
}

private val coursesCreateBatchDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "items" to arraySchema(
            objectSchema(
                linkedMapOf(
                    "index" to integerSchema("输入下标（0-based）。"),
                    "ok" to booleanSchema("是否创建成功。"),
                    "id" to nullableStringSchema("创建成功时的课程 id。"),
                    "course" to nullableObjectSchema(courseMapSchema(), "创建成功时的课程。"),
                    "error" to linkedMapOf<String, Any?>(
                        "type" to listOf("object", "null"),
                        "description" to "失败原因 {code,message}；成功为 null。"
                    )
                )
            ),
            description = "逐项结果，顺序与输入一致。"
        ),
        "created" to integerSchema("成功创建的数量。"),
        "errors" to integerSchema("失败的数量。"),
        "warnings" to arraySchema(stringSchema("冲突提醒。"), description = "与已有/同批课程冲突的提醒（课程已创建）。"),
        "sync" to syncHintSchema
    )
)

private fun courseMapSchema(): Map<String, Any?> = objectSchema(
    linkedMapOf(
        "id" to stringSchema("课程 id。"),
        "name" to stringSchema("课程名。"),
        "room" to stringSchema("教室。"),
        "teacher" to stringSchema("老师。"),
        "weekday" to integerSchema("星期 1..7。"),
        "weekdayName" to stringSchema("中文星期。"),
        "startPeriod" to integerSchema("开始节次。"),
        "endPeriod" to integerSchema("结束节次。"),
        "weeks" to stringSchema("周次字符串；空=每周。"),
        "weeksList" to arraySchema(integerSchema("周次。"), description = "解析后的周次。"),
        "colorIndex" to integerSchema("颜色索引（按 AI prompt 的颜色表理解）。"),
        "note" to stringSchema("备注。"),
        "createdAt" to nullableIntegerSchema("创建时刻。")
    )
)

internal class CoursesCreateBatchTool(
    private val writePort: AiWritePort,
    private val readPort: AiDataPort
) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "courses_create_batch",
        title = "批量创建课程",
        description = "一次创建 1–$MAX_COURSES_PER_BATCH 门课程（单门也用它）。每项 name 必填；weekday 1–7；" +
            "startPeriod/endPeriod 在 1–当前节数内且 start<=end；weeks 接受 [1,2,3]、\"1,2,3\"、\"1-8\"、\"1,3,5-8\"" +
            "（空=每周，越界按错误提示先改设置）；colorIndex 0–18，省略时自动分配不同颜色。逐项校验/创建，" +
            "某项失败不影响其它项（不回滚）；与已有/同批课程同星期、节次相交、周次有交集时返回 warnings（仍创建）。" +
            "创建后课程会同步到其它设备。返回逐项结果、created/errors/warnings。",
        inputSchema = objectSchema(
            linkedMapOf(
                "courses" to arraySchema(
                    objectSchema(
                        linkedMapOf(
                            "name" to stringSchema("课程名；必填，≤$MAX_COURSE_NAME_LENGTH。", minLength = 1, maxLength = MAX_COURSE_NAME_LENGTH),
                            "room" to stringSchema("教室；可空。", maxLength = MAX_COURSE_TEXT_LENGTH),
                            "teacher" to stringSchema("老师；可空。", maxLength = MAX_COURSE_TEXT_LENGTH),
                            "weekday" to integerSchema("1=周一 … 7=周日。", minimum = 1, maximum = 7),
                            "startPeriod" to integerSchema("开始节次（1-based）。", minimum = 1),
                            "endPeriod" to integerSchema("结束节次（1-based，≥ startPeriod）。", minimum = 1),
                            "weeks" to linkedMapOf<String, Any?>(
                                    "type" to listOf("string", "array"),
                                    "description" to "生效周次：数组或 \"1,2,3\"/\"1-8\"/\"1,3,5-8\"；省略或空=每周。",
                                    "items" to integerSchema("周次。", minimum = 1)
                                ),
                            "colorIndex" to integerSchema(
                                "颜色索引；省略自动分配。$COLOR_INDEX_SHORT_TABLE",
                                minimum = 0,
                                maximum = 18
                            ),
                            "note" to stringSchema("备注；可空。", maxLength = MAX_COURSE_NOTE_LENGTH)
                        ),
                        required = listOf("name", "weekday", "startPeriod")
                    ),
                    description = "课程列表（1–$MAX_COURSES_PER_BATCH 项）。",
                    maxItems = MAX_COURSES_PER_BATCH
                )
            ),
            required = listOf("courses")
        ),
        outputSchema = envelopeSchema(coursesCreateBatchDataSchema),
        annotations = writeAnnotations("批量创建课程", idempotent = false)
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val raw = arguments["courses"] as? List<*> ?: invalidArgument("courses: 必须是数组")
        if (raw.isEmpty()) invalidArgument("courses: 不能为空")
        if (raw.size > MAX_COURSES_PER_BATCH) invalidArgument("courses: 最多 $MAX_COURSES_PER_BATCH 项")
        val settings = readPort.timetable()

        val existing = readPort.courses().toMutableList()
        val usedColors = existing.map { it.intField("color", 0) }.toMutableSet()
        val items = ArrayList<LinkedHashMap<String, Any?>>(raw.size)
        val warnings = mutableListOf<LinkedHashMap<String, Any?>>()
        val batchIndexById = HashMap<String, Int>()
        var created = 0
        var errors = 0

        raw.forEachIndexed { index, itemRaw ->
            try {
                val parsed = parseCourseItem(itemRaw, index, settings)
                val color = parsed.input.colorIndex.takeIf { parsed.colorProvided }
                    ?: nextFreeColor(usedColors)
                usedColors += color
                val outcome = writePort.createCourse(parsed.input.copy(colorIndex = color))
                created++
                existing += outcome.entity
                warnings += courseConflictWarnings(
                    candidate = outcome.entity,
                    others = existing,
                    index = index,
                    courseId = outcome.entity.id,
                    indexOfCourse = { batchIndexById[it] }
                )
                batchIndexById[outcome.entity.id] = index
                items += linkedMapOf(
                    "index" to index,
                    "position" to index + 1,
                    "ok" to true,
                    "id" to outcome.entity.id,
                    "course" to courseMap(outcome.entity),
                    "error" to null
                )
            } catch (e: AiToolException) {
                errors++
                items += linkedMapOf(
                    "index" to index,
                    "position" to index + 1,
                    "ok" to false,
                    "id" to null,
                    "course" to null,
                    "error" to linkedMapOf("code" to e.code, "message" to e.message)
                )
            } catch (e: Exception) {
                errors++
                items += linkedMapOf(
                    "index" to index,
                    "position" to index + 1,
                    "ok" to false,
                    "id" to null,
                    "course" to null,
                    "error" to linkedMapOf("code" to "INTERNAL", "message" to "创建失败")
                )
            }
        }

        return linkedMapOf<String, Any?>(
            "items" to items,
            "created" to created,
            "errors" to errors,
            "warnings" to warnings.take(MAX_WARNINGS),
            "sync" to syncHint(readPort.syncStatus(), SCOPE_COURSES)
        )
    }

    private fun nextFreeColor(used: Set<Int>): Int =
        (LIST_COLOR_INDEX_MIN..LIST_COLOR_INDEX_MAX).firstOrNull { it !in used } ?: (used.size % (LIST_COLOR_INDEX_MAX + 1))
}

// ---------------------------------------------------------------------------
// courses_update
// ---------------------------------------------------------------------------

private val coursesUpdateDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "course" to courseMapSchema(),
        "changed" to booleanSchema("是否有字段实际变化。"),
        "changedFields" to arraySchema(stringSchema("实际变化的字段。"), description = "实际变化的字段名。"),
        "warnings" to arraySchema(stringSchema("冲突提醒。"), description = "与其它课程冲突的提醒。"),
        "sync" to syncHintSchema
    )
)

internal class CoursesUpdateTool(
    private val writePort: AiWritePort,
    private val readPort: AiDataPort
) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "courses_update",
        title = "修改课程",
        description = "按 id 修改课程字段（至少一个）：name/room/teacher/weekday/startPeriod/endPeriod/weeks/colorIndex/note。" +
            "未传字段不变；字符串字段传空串表示清空；weeks 传空串=每周。校验同创建（节次范围、start<=end、周次越界）。" +
            "课程不存在返回 NOT_FOUND。返回更新后的课程与冲突 warnings。课程会同步到其它设备。",
        inputSchema = withKeywords(
            objectSchema(
                linkedMapOf(
                    "id" to stringSchema("课程 id（不透明，1–128）。", minLength = 1, maxLength = MAX_ID_LENGTH),
                    "name" to stringSchema("课程名；非空，≤$MAX_COURSE_NAME_LENGTH。", minLength = 1, maxLength = MAX_COURSE_NAME_LENGTH),
                    "room" to stringSchema("教室；空串清空。", maxLength = MAX_COURSE_TEXT_LENGTH),
                    "teacher" to stringSchema("老师；空串清空。", maxLength = MAX_COURSE_TEXT_LENGTH),
                    "weekday" to integerSchema("1=周一 … 7=周日。", minimum = 1, maximum = 7),
                    "startPeriod" to integerSchema("开始节次。", minimum = 1),
                    "endPeriod" to integerSchema("结束节次。", minimum = 1),
                    "weeks" to linkedMapOf<String, Any?>(
                        "type" to listOf("string", "array"),
                        "description" to "生效周次：数组或 \"1,2,3\"/\"1-8\"；空串/空数组=每周。",
                        "items" to integerSchema("周次。", minimum = 1)
                    ),
                    "colorIndex" to integerSchema(
                        "颜色索引 0–18。$COLOR_INDEX_SHORT_TABLE",
                        minimum = 0,
                        maximum = 18
                    ),
                    "note" to stringSchema("备注；空串清空。", maxLength = MAX_COURSE_NOTE_LENGTH)
                ),
                required = listOf("id")
            ),
            "minProperties" to 2
        ),
        outputSchema = envelopeSchema(coursesUpdateDataSchema),
        annotations = writeAnnotations("修改课程", idempotent = true)
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val id = requireIdArg("id", arguments.stringArg("id"))
        val current = readPort.entity("course", id) ?: notFound("id: 未找到课程")
        val settings = readPort.timetable()

        var patch = CoursePatch()
        if (arguments.containsKey("name")) {
            patch = patch.copy(name = FieldUpdate.Set(requireCourseName(arguments.stringArg("name"))))
        }
        if (arguments.containsKey("room")) {
            patch = patch.copy(room = FieldUpdate.Set(requireCourseText("room", arguments.stringArg("room"))))
        }
        if (arguments.containsKey("teacher")) {
            patch = patch.copy(teacher = FieldUpdate.Set(requireCourseText("teacher", arguments.stringArg("teacher"))))
        }
        if (arguments.containsKey("weekday")) {
            val weekday = arguments.intArg("weekday") ?: invalidArgument("weekday: 必须是整数")
            if (weekday !in 1..7) invalidArgument("weekday: 必须在 1–7 之间")
            patch = patch.copy(weekday = FieldUpdate.Set(weekday))
        }
        if (arguments.containsKey("startPeriod")) {
            patch = patch.copy(startPeriod = FieldUpdate.Set(arguments.intArg("startPeriod")!!))
        }
        if (arguments.containsKey("endPeriod")) {
            patch = patch.copy(endPeriod = FieldUpdate.Set(arguments.intArg("endPeriod")!!))
        }
        if (arguments.containsKey("weeks")) {
            patch = patch.copy(
                weeks = FieldUpdate.Set(
                    normalizeWeeks(arguments["weeks"], settings.totalWeeks)
                        .ifBlank { (1..settings.totalWeeks).joinToString(",") }
                )
            )
        }
        if (arguments.containsKey("colorIndex")) {
            patch = patch.copy(colorIndex = FieldUpdate.Set(requireColor(arguments.intArg("colorIndex"))!!))
        }
        if (arguments.containsKey("note")) {
            patch = patch.copy(
                note = FieldUpdate.Set(
                    requireCourseText("note", arguments.stringArg("note"), MAX_COURSE_NOTE_LENGTH)
                )
            )
        }
        if (patch.isEmpty) invalidArgument("至少提供一个要修改的字段")

        val finalStart = if (patch.startPeriod.isProvided) patch.startPeriod.providedValueOrNull()!! else current.intField("startPeriod", 1)
        val finalEnd = if (patch.endPeriod.isProvided) patch.endPeriod.providedValueOrNull()!! else current.intField("endPeriod", finalStart)
        if (settings.periodCount <= 0) invalidArgument("课表还没有节次时间，请先 timetable_update 设置节数")
        if (finalStart !in 1..settings.periodCount || finalEnd !in 1..settings.periodCount) {
            invalidArgument("节次必须在 1–${settings.periodCount} 之间（先 timetable_update 调整节数）")
        }
        if (finalStart > finalEnd) invalidArgument("startPeriod 不能大于 endPeriod")

        val outcome = writePort.updateCourse(id, patch) ?: notFound("id: 未找到课程")
        val others = readPort.courses().filter { it.id != outcome.entity.id }
        return linkedMapOf<String, Any?>(
            "course" to courseMap(outcome.entity, includeWeeksList = false, includeCreatedAt = false),
            "changed" to outcome.changed,
            "changedFields" to outcome.changedFields.sorted(),
            "warnings" to courseConflictWarnings(
                candidate = outcome.entity,
                others = others,
                index = 0,
                courseId = outcome.entity.id
            ),
            "sync" to syncHint(readPort.syncStatus(), SCOPE_COURSES)
        )
    }
}

// ---------------------------------------------------------------------------
// timetable_start_new
// ---------------------------------------------------------------------------

private val timetableStartNewDataSchema: Map<String, Any?> = objectSchema(
    linkedMapOf(
        "status" to linkedMapOf<String, Any?>(
            "type" to "string",
            "enum" to listOf("approved", "denied", "timeout", "cancelled", "noop", "failed"),
            "description" to "结果状态。"
        ),
        "confirmed" to booleanSchema("用户是否确认且已执行（只有 approved 为 true）。"),
        "archiveId" to nullableIntegerSchema("归档 id；未归档为 null。"),
        "archiveName" to nullableStringSchema("归档名称。"),
        "courseCount" to integerSchema("归档时的课程数。"),
        "clearedCourses" to integerSchema("清空的课程数。"),
        "errorCode" to nullableStringSchema("失败原因码（如 ARCHIVE_FAILED）。"),
        "message" to stringSchema("结果说明；拒绝/超时/取消时明确说明零改动。")
    )
)

internal class TimetableStartNewTool(
    private val writePort: AiWritePort,
    private val readPort: AiDataPort,
    private val confirm: suspend (TimetableStartConfirmRequest) -> DeleteDecision,
    private val isAllowed: (AiToolContext) -> Boolean,
    private val nowProvider: () -> Long
) : AiTool {

    override val def: AiToolDef = AiToolDef(
        name = "timetable_start_new",
        title = "开始新课表（归档并清空）",
        description = "归档当前课表设置与全部课程，然后清空课表。没有课程时直接返回 noop（不弹窗）。" +
            "有课程时先弹出确认框（默认取消，90 秒超时）：拒绝/超时/取消零改动；批准后先写本地归档，" +
            "归档成功才清空课程（清空会同步到其它设备）。只在用户明确要求「开始新课表/换新课表/清空重排」时调用，" +
            "不得擅自清空或归档。返回 archiveId/archiveName/courseCount。归档只在当前设备。",
        inputSchema = objectSchema(linkedMapOf(), required = emptyList()),
        outputSchema = envelopeSchema(timetableStartNewDataSchema),
        annotations = AiToolAnnotations(
            title = "开始新课表（归档并清空）",
            readOnlyHint = false,
            destructiveHint = true,
            idempotentHint = false,
            openWorldHint = false
        )
    )

    override suspend fun call(arguments: Map<String, Any?>, ctx: AiToolContext): Any? {
        val courses = readPort.courses()
        if (courses.isEmpty()) {
            return result(
                status = "noop",
                confirmed = false,
                courseCount = 0,
                message = "当前课表没有课程，无需归档清空。"
            )
        }
        if (!isAllowed(ctx)) {
            return result(
                status = "cancelled",
                confirmed = false,
                courseCount = courses.size,
                errorCode = "PERMISSION_DENIED",
                message = "权限不足，未做任何改动。"
            )
        }

        val settings = readPort.timetable()
        val requestedAt = nowProvider()
        val archiveName = "%d 学期 · %d 周".format(settings.semesterMonday.year, settings.totalWeeks)
        val request = TimetableStartConfirmRequest(
            batchId = UUID.randomUUID().toString(),
            courseCount = courses.size,
            archiveName = archiveName,
            requestedAt = requestedAt,
            expiresAt = requestedAt + DeleteCoordinator.CONFIRM_TIMEOUT_MS_DEFAULT
        )

        val decision = try {
            confirm(request)
        } catch (_: Exception) {
            DeleteDecision.CANCELLED
        }

        if (decision != DeleteDecision.APPROVED) {
            val (status, message) = when (decision) {
                DeleteDecision.DENIED -> "denied" to "用户拒绝了开始新课表，未做任何改动。"
                DeleteDecision.TIMEOUT -> "timeout" to "等待确认超时，未做任何改动。"
                else -> "cancelled" to "确认已取消，未做任何改动。"
            }
            return result(
                status = status,
                confirmed = false,
                courseCount = courses.size,
                batchId = request.batchId,
                message = message
            )
        }
        if (!isAllowed(ctx)) {
            return result(
                status = "cancelled",
                confirmed = false,
                courseCount = courses.size,
                batchId = request.batchId,
                errorCode = "PERMISSION_DENIED",
                message = "权限已失效，未做任何改动。"
            )
        }

        val outcome = writePort.archiveAndResetTimetable()
        return if (!outcome.archived) {
            result(
                status = "failed",
                confirmed = false,
                courseCount = outcome.courseCount,
                batchId = request.batchId,
                errorCode = outcome.errorCode ?: "ARCHIVE_FAILED",
                message = outcome.errorMessage ?: "归档失败，课表未清空。"
            )
        } else if (outcome.errorCode != null || outcome.clearedCourses != outcome.courseCount) {
            // 归档成功但清空失败：不能报 approved/confirmed。
            result(
                status = "failed",
                confirmed = false,
                courseCount = outcome.courseCount,
                archiveId = outcome.archiveId,
                archiveName = outcome.archiveName,
                batchId = request.batchId,
                clearedCourses = outcome.clearedCourses,
                errorCode = outcome.errorCode ?: "CLEAR_FAILED",
                message = outcome.errorMessage
                    ?: "已归档但清空课表失败（已清空 ${outcome.clearedCourses}/${outcome.courseCount}）。"
            )
        } else {
            result(
                status = "approved",
                confirmed = true,
                courseCount = outcome.courseCount,
                archiveId = outcome.archiveId,
                archiveName = outcome.archiveName,
                batchId = request.batchId,
                clearedCourses = outcome.clearedCourses,
                message = "已归档 ${outcome.courseCount} 门课程并清空课表；归档可在「课表设置 → 历史课表」查看。"
            )
        }
    }

    private fun result(
        status: String,
        confirmed: Boolean,
        courseCount: Int,
        archiveId: Long? = null,
        archiveName: String? = null,
        batchId: String? = null,
        clearedCourses: Int = 0,
        errorCode: String? = null,
        message: String
    ): LinkedHashMap<String, Any?> = linkedMapOf(
        "status" to status,
        "confirmed" to confirmed,
        "archiveId" to archiveId,
        "archiveName" to archiveName,
        "courseCount" to courseCount,
        "clearedCourses" to clearedCourses,
        "batchId" to batchId,
        "deletedCount" to clearedCourses,
        "localOnlyArchive" to true,
        "sync" to syncHint(readPort.syncStatus(), SCOPE_COURSES),
        "errorCode" to errorCode,
        "message" to message
    )
}
