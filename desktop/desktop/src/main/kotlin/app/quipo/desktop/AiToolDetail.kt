package app.quipo.desktop

import app.quipo.sync.Json
import app.quipo.core.parseWeeks
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// ---------------------------------------------------------------------------
// AI 工具详情：把工具返回的 resultJson 解析成可渲染的中文详情模型。
//
// 纯逻辑、不依赖 Compose：AiPage 只负责展示（右侧 overlay 对话框），
// 这里负责「解析 / 课程字段格式化 / 通用 JSON 扁平化 / 按 id 查找引用条目」，
// 因此可以单独单测，也方便以后换 UI。
// ---------------------------------------------------------------------------

/** 详情里的一行「字段：值」。 */
data class AiDetailRow(val label: String, val value: String)

/** 详情里的一个分组（一门课程 / 一条工具结果 / 一段文本）。 */
data class AiDetailSection(
    val title: String? = null,
    val rows: List<AiDetailRow> = emptyList(),
    val text: String? = null,
    /** 有颜色语义的分组（课程等）显示色点。 */
    val colorIndex: Int? = null
)

/** 右侧详情对话框的完整内容。 */
data class AiDetailUi(
    val title: String,
    val subtitle: String? = null,
    val sections: List<AiDetailSection> = emptyList(),
    /** 原始 JSON（已尽量格式化）；解析失败时保留原文。 */
    val rawJson: String? = null,
    /** 右栏 PanelBar 标题：课程详情 / 工具详情 / 备忘详情 / 习惯详情 / 详情。 */
    val panelTitle: String = "详情"
)

private const val MAX_RAW_JSON = 100_000
private const val MAX_TEXT = 1_000
private const val MAX_SECTIONS = 300

// ---------------------------------------------------------------------------
// 解析
// ---------------------------------------------------------------------------

/** 解析工具返回的 JSON；null/空白/非法 JSON 返回 null（调用方回退到摘要）。 */
fun parseToolResult(resultJson: String?): Any? =
    resultJson?.takeIf { it.isNotBlank() }?.let { runCatching { Json.parse(it) }.getOrNull() }

/** 工具结果常见的 `{ok, data}` 信封：有 data 就展示 data，否则展示整个对象。 */
private fun payloadOf(root: Any?): Any? {
    val map = root as? Map<*, *> ?: return root
    return map["data"] ?: root
}

@Suppress("UNCHECKED_CAST")
private fun Map<*, *>.stringKeyed(): Map<String, Any?> =
    entries.associate { it.key.toString() to it.value }

// ---------------------------------------------------------------------------
// 入口：工具卡片 / 引用 chip
// ---------------------------------------------------------------------------

/** 点击工具步骤卡：展示该次工具返回的具体内容（课程类结构化，其它通用可读）。 */
fun toolDetailUi(step: AiToolStepUi): AiDetailUi {
    val parsed = parseToolResult(step.resultJson)
    val pretty = step.resultJson?.let(::prettyJsonOrRaw)
    if (parsed == null) {
        return AiDetailUi(
            title = step.label,
            subtitle = step.summary ?: toolNameLabel(step.name),
            sections = listOf(
                AiDetailSection(
                    rows = listOfNotNull(
                        AiDetailRow("工具", step.name),
                        step.summary?.let { AiDetailRow("摘要", it) },
                        step.detail?.let { AiDetailRow("说明", it) },
                        AiDetailRow("状态", step.status.name)
                    ),
                    text = if (step.resultJson.isNullOrBlank()) "本次调用没有可展示的返回内容。" else null
                )
            ),
            rawJson = step.resultJson?.takeIf { it.isNotBlank() }?.take(MAX_RAW_JSON),
            panelTitle = "工具详情"
        )
    }

    val payload = payloadOf(parsed)
    val courses = collectCourses(payload)
    val courseTool = isCourseTool(step.name)
    val sections = if (courseTool && courses.isNotEmpty()) {
        courses.map(::courseSection)
    } else {
        detailSections(payload)
    }
    return AiDetailUi(
        title = if (courseTool && courses.isNotEmpty()) "课程 · ${courses.size} 门" else step.label,
        subtitle = step.summary ?: toolNameLabel(step.name),
        sections = sections.ifEmpty {
            listOf(AiDetailSection(text = "本次调用没有可展示的结构化内容，可查看下方原始 JSON。"))
        },
        rawJson = pretty,
        panelTitle = if (courseTool && courses.isNotEmpty()) "课程详情" else "工具详情"
    )
}

/** 点击引用 chip：从父步骤的 resultJson 中按 id 找到条目并展示详情。 */
fun refDetailUi(step: AiToolStepUi, ref: AiEntityRefUi): AiDetailUi {
    val kind = ref.kind.lowercase()
    val parsed = parseToolResult(step.resultJson)
    val payload = payloadOf(parsed)
    val found = findEntityByRef(payload, ref.id)
    val pretty = step.resultJson?.let(::prettyJsonOrRaw)

    if (found != null) {
        return when (kind) {
            "course", "courses" -> courseDetailUi(found)
            "memo", "memos" -> entityDetailUi("备忘", found, pretty, "备忘详情")
            "habit", "habits" -> entityDetailUi("习惯", found, pretty, "习惯详情")
            else -> entityDetailUi(refKindLabel(kind), found, pretty)
        }
    }
    return AiDetailUi(
        title = ref.title.trim().ifBlank { ref.id },
        subtitle = "未找到该条目（可能已更新或已删除）",
        sections = listOf(
            AiDetailSection(
                rows = listOf(
                    AiDetailRow("类型", refKindLabel(kind)),
                    AiDetailRow("ID", ref.id)
                )
            )
        ),
        rawJson = pretty,
        panelTitle = when (kind) {
            "course", "courses" -> "课程详情"
            "memo", "memos" -> "备忘详情"
            "habit", "habits" -> "习惯详情"
            else -> "详情"
        }
    )
}

// ---------------------------------------------------------------------------
// 课程
// ---------------------------------------------------------------------------

private fun isCourseTool(name: String): Boolean =
    name.startsWith("courses_") || name == "timetable_archive_get"

/** 课程对象：有 name，且有课表字段（避免把清单/任务也当课程）。 */
private fun isCourseLike(map: Map<String, Any?>): Boolean =
    map["name"] is String &&
        (map.containsKey("weekday") || map.containsKey("startPeriod") || map.containsKey("endPeriod"))

/** 递归收集结果里所有课程对象（按 id 去重，保留出现顺序）。 */
fun collectCourses(value: Any?): List<Map<String, Any?>> {
    val out = LinkedHashMap<String, Map<String, Any?>>()
    fun visit(node: Any?, depth: Int) {
        if (depth > 6) return
        when (node) {
            is Map<*, *> -> {
                val map = node.stringKeyed()
                if (isCourseLike(map)) {
                    val key = map["id"]?.toString() ?: Json.write(map)
                    out.putIfAbsent(key, map)
                }
                map.values.forEach { visit(it, depth + 1) }
            }

            is List<*> -> node.forEach { visit(it, depth + 1) }
            else -> Unit
        }
    }
    visit(value, 0)
    return out.values.toList()
}

/** 单个课程的详情（也用于课程列表里的每一门）。 */
fun courseDetailUi(course: Map<String, Any?>): AiDetailUi {
    val name = str(course["name"]).ifBlank { "课程" }
    val weekday = intOf(course["weekday"])
    val start = intOf(course["startPeriod"])
    val end = intOf(course["endPeriod"]) ?: start
    val room = str(course["room"])
    val teacher = str(course["teacher"])
    val weeks = str(course["weeks"])
    val note = str(course["note"])
    val active = course["active"] as? Boolean

    val time = listOfNotNull(
        weekday?.let(::weekdayLabel),
        if (start != null) periodLabel(start, end ?: start) else null
    ).joinToString(" ")
    val subtitle = listOfNotNull(
        time.takeIf { it.isNotBlank() },
        room.takeIf { it.isNotBlank() },
        teacher.takeIf { it.isNotBlank() }
    ).joinToString(" · ")

    val rows = mutableListOf<AiDetailRow>()
    rows += AiDetailRow("课程", name)
    if (teacher.isNotBlank()) rows += AiDetailRow("教师", teacher)
    if (room.isNotBlank()) rows += AiDetailRow("教室", room)
    if (time.isNotBlank()) rows += AiDetailRow("时间", time)
    rows += AiDetailRow("周次", weeksLabel(weeks))
    rows += AiDetailRow("颜色", colorLabel(intOf(course["colorIndex"]) ?: intOf(course["color"])))
    if (active != null) rows += AiDetailRow("本周生效", if (active) "是" else "否")
    if (note.isNotBlank()) rows += AiDetailRow("备注", note)

    return AiDetailUi(
        title = name,
        subtitle = subtitle.ifBlank { "课程详情" },
        sections = listOf(
            AiDetailSection(
                rows = rows,
                colorIndex = intOf(course["colorIndex"]) ?: intOf(course["color"])
            )
        ),
        panelTitle = "课程详情"
    )
}

private fun courseSection(course: Map<String, Any?>): AiDetailSection {
    val name = str(course["name"]).ifBlank { "课程" }
    val weekday = intOf(course["weekday"])
    val start = intOf(course["startPeriod"])
    val end = intOf(course["endPeriod"]) ?: start
    val rows = mutableListOf<AiDetailRow>()
    str(course["teacher"]).takeIf { it.isNotBlank() }?.let { rows += AiDetailRow("教师", it) }
    str(course["room"]).takeIf { it.isNotBlank() }?.let { rows += AiDetailRow("教室", it) }
    val time = listOfNotNull(
        weekday?.let(::weekdayLabel),
        if (start != null) periodLabel(start, end ?: start) else null
    ).joinToString(" ")
    if (time.isNotBlank()) rows += AiDetailRow("时间", time)
    rows += AiDetailRow("周次", weeksLabel(str(course["weeks"])))
    str(course["note"]).takeIf { it.isNotBlank() }?.let { rows += AiDetailRow("备注", it) }
    return AiDetailSection(
        title = name,
        rows = rows,
        colorIndex = intOf(course["colorIndex"]) ?: intOf(course["color"])
    )
}

/** 周次可读化：空=每周；"1,2,3,5" → 第 1–3、5 周。 */
fun weeksLabel(raw: String): String {
    val weeks = parseWeeks(raw).sorted()
    if (weeks.isEmpty()) return "每周"
    val ranges = mutableListOf<IntRange>()
    var start = weeks.first()
    var prev = start
    for (week in weeks.drop(1)) {
        if (week == prev + 1) {
            prev = week
        } else {
            ranges += start..prev
            start = week
            prev = week
        }
    }
    ranges += start..prev
    val body = ranges.joinToString("、") {
        if (it.first == it.last) "${it.first}" else "${it.first}–${it.last}"
    }
    return "第 $body 周"
}

fun weekdayLabel(weekday: Int): String = when (weekday) {
    1 -> "周一"; 2 -> "周二"; 3 -> "周三"; 4 -> "周四"
    5 -> "周五"; 6 -> "周六"; 7 -> "周日"
    else -> "星期$weekday"
}

fun periodLabel(start: Int, end: Int): String =
    if (start == end) "第 $start 节" else "第 $start–$end 节"

fun colorLabel(index: Int?): String = when {
    index == null -> "默认"
    index in 0..18 -> "颜色 $index"
    else -> "颜色 $index"
}

// ---------------------------------------------------------------------------
// 通用详情
// ---------------------------------------------------------------------------

/** 通用工具结果：把 JSON 扁平化成可读分组（列表里的对象按名称/标题分节）。 */
fun detailSections(payload: Any?): List<AiDetailSection> {
    val sections = mutableListOf<AiDetailSection>()
    fun visit(node: Any?, label: String?, depth: Int) {
        if (depth > 5 || sections.size >= MAX_SECTIONS) return
        when (node) {
            is Map<*, *> -> {
                val map = node.stringKeyed()
                val rows = mutableListOf<AiDetailRow>()
                val nested = mutableListOf<Pair<String, Any?>>()
                map.forEach { (key, value) ->
                    // 已经有时间戳本体时不再重复展示 ISO 字符串（如 dueAt + dueAtIso）。
                    if (key.endsWith("Iso") && map.containsKey(key.removeSuffix("Iso"))) return@forEach
                    when (value) {
                        is Map<*, *>, is List<*> -> nested += key to value
                        else -> rows += AiDetailRow(fieldLabel(key), valueText(key, value))
                    }
                }
                val heading = label ?: entityHeading(map)
                if (rows.isNotEmpty()) {
                    sections += AiDetailSection(
                        title = heading,
                        rows = rows,
                        colorIndex = intOf(map["colorIndex"]) ?: intOf(map["color"])
                    )
                }
                nested.forEach { (key, value) ->
                    val childLabel = listOfNotNull(heading, fieldLabel(key)).joinToString(" · ")
                    visit(value, childLabel, depth + 1)
                }
            }

            is List<*> -> {
                if (node.isEmpty()) {
                    sections += AiDetailSection(title = label, text = "（空列表）")
                    return
                }
                node.forEachIndexed { index, item ->
                    val itemLabel = when {
                        label == null -> null
                        node.size == 1 -> label
                        else -> "$label ${index + 1}"
                    }
                    visit(item, itemLabel, depth + 1)
                }
            }

            else -> sections += AiDetailSection(
                title = label,
                text = valueText(label.orEmpty(), node)
            )
        }
    }
    visit(payload, null, 0)
    return sections
}

private fun entityDetailUi(
    kindLabel: String,
    entity: Map<String, Any?>,
    rawJson: String?,
    panelTitle: String = "详情"
): AiDetailUi = AiDetailUi(
    title = entityHeading(entity) ?: kindLabel,
    subtitle = kindLabel,
    sections = detailSections(entity),
    rawJson = rawJson,
    panelTitle = panelTitle
)

/** 列表里一条记录的标题：名称/标题/正文优先，其次 id。 */
private fun entityHeading(map: Map<String, Any?>): String? {
    val raw = listOf("name", "title", "text", "label")
        .firstNotNullOfOrNull { key -> (map[key] as? String)?.takeIf { it.isNotBlank() } }
        ?: map["id"]?.toString()?.takeIf { it.isNotBlank() }
        ?: return null
    return raw.lineSequence().first().trim().take(60).ifBlank { null }
}

private fun refKindLabel(kind: String): String = when (kind) {
    "course", "courses" -> "课程"
    "memo", "memos" -> "备忘"
    "habit", "habits" -> "习惯"
    "list", "lists" -> "清单"
    "task", "tasks" -> "任务"
    else -> kind.ifBlank { "条目" }
}

private fun toolNameLabel(name: String): String = name

// ---------------------------------------------------------------------------
// 按 id 查找引用条目
// ---------------------------------------------------------------------------

/**
 * 在工具结果里递归查找 id 匹配的对象。
 *
 * 兼容常见形状：`data.items[]`（id 在对象上）、`data.entity`、`courses_update` 的
 * `data.course`、`courses_create_batch` 的 `items[].course`（id 在父项、课程在子对象）。
 * 找到多个时优先字段更完整的对象。
 */
fun findEntityByRef(root: Any?, id: String): Map<String, Any?>? {
    if (id.isBlank()) return null
    var best: Map<String, Any?>? = null
    fun consider(candidate: Map<String, Any?>) {
        val current = best
        if (current == null || candidate.size > current.size) best = candidate
    }

    fun visit(node: Any?, depth: Int) {
        if (depth > 8) return
        when (node) {
            is Map<*, *> -> {
                val map = node.stringKeyed()
                if (map["id"]?.toString() == id) consider(map)
                // items[].course 这类：id 在父项，真正的实体在子对象。
                (map["course"] as? Map<*, *>)?.let { nested ->
                    val course = nested.stringKeyed()
                    if (map["id"]?.toString() == id && isCourseLike(course)) {
                        consider(if (course["id"] != null) course else course + ("id" to id))
                    }
                }
                map.values.forEach { visit(it, depth + 1) }
            }

            is List<*> -> node.forEach { visit(it, depth + 1) }
            else -> Unit
        }
    }
    visit(root, 0)
    return best
}

// ---------------------------------------------------------------------------
// 字段/JSON 辅助
// ---------------------------------------------------------------------------

private val FIELD_LABELS: Map<String, String> = linkedMapOf(
    "id" to "ID",
    "name" to "名称",
    "title" to "标题",
    "text" to "内容",
    "body" to "正文",
    "room" to "教室",
    "teacher" to "教师",
    "weekday" to "星期",
    "weekdayName" to "星期",
    "startPeriod" to "开始节次",
    "endPeriod" to "结束节次",
    "weeks" to "周次",
    "colorIndex" to "颜色",
    "color" to "颜色",
    "note" to "备注",
    "notes" to "备注",
    "done" to "已完成",
    "dueAt" to "到期",
    "dueAtIso" to "到期(ISO)",
    "startAt" to "开始",
    "startAtIso" to "开始(ISO)",
    "endAt" to "结束",
    "endAtIso" to "结束(ISO)",
    "listName" to "清单",
    "listUuid" to "清单 ID",
    "listId" to "清单 ID",
    "createdAt" to "创建时间",
    "updatedAt" to "更新时间",
    "minutes" to "分钟",
    "startedAt" to "开始时间",
    "taskId" to "任务",
    "taskUuid" to "任务",
    "repeatMode" to "重复方式",
    "repeatWeekdays" to "重复星期",
    "repeatIntervalDays" to "重复间隔(天)",
    "repeatEndEpochDay" to "重复截止",
    "repeatEffectiveEpochDay" to "重复生效日",
    "repeatAutoSkipOverdue" to "自动跳过逾期",
    "repeatPendingCount" to "待完成次数",
    "repeatOverdueCount" to "逾期次数",
    "repeatBacklogAction" to "积压处理",
    "overdueOthers" to "其它逾期",
    "skippedBacklog" to "已跳过积压",
    "keptOccurrenceEpochDay" to "保留期",
    "alreadyStopped" to "此前已停止",
    "pendingCount" to "待完成数",
    "completedOccurrence" to "本次完成",
    "activeOccurrence" to "当前活动期",
    "courseCount" to "课程数",
    "active" to "本周生效",
    "archived" to "已归档",
    "remindAt" to "提醒",
    "important" to "重要",
    "urgent" to "紧急",
    "epochDay" to "日期",
    "doneAt" to "完成时间",
    "status" to "状态",
    "message" to "说明",
    "enabled" to "已启用",
    "lastSyncAt" to "最近同步",
    "lastSyncOk" to "最近同步成功",
    "pending" to "待同步",
    "ops" to "操作数",
    "entities" to "实体数",
    "tombstones" to "墓碑数",
    "today" to "今天",
    "now" to "当前时间",
    "zone" to "时区",
    "counts" to "统计",
    "dueToday" to "今天到期",
    "currentWeek" to "当前周",
    "periodCount" to "节次数",
    "semesterMonday" to "学期开始",
    "totalWeeks" to "总周数",
    "showWeekends" to "显示周末",
    "showInactiveCourses" to "灰显非本周",
    "morning" to "上午节数",
    "afternoon" to "下午节数",
    "evening" to "晚上节数",
    "periodMinutes" to "每节分钟",
    "breakMinutes" to "课间分钟",
    "periods" to "节次时间",
    "course" to "课程",
    "items" to "条目",
    "created" to "已创建",
    "errors" to "失败",
    "warnings" to "提醒",
    "ok" to "成功",
    "code" to "错误码",
    "retryable" to "可重试"
)

private fun fieldLabel(key: String): String = FIELD_LABELS[key] ?: key

private fun valueText(key: String, value: Any?): String = when (value) {
    null -> "—"
    is Boolean -> if (value) "是" else "否"
    is Number -> numberText(key, value)
    is String -> truncate(value)
    is List<*> -> value.joinToString("、") { scalarText(it) }.ifBlank { "（空）" }
    is Map<*, *> -> Json.write(value).let(::truncate)
    else -> value.toString()
}

private fun numberText(key: String, value: Number): String {
    val long = value.toLong()
    val looksTime = key.endsWith("At") || key in setOf("startedAt", "createdAt", "updatedAt", "dueAt")
    return if (looksTime && long > 100_000_000_000L) {
        Instant.ofEpochMilli(long).atZone(ZoneId.systemDefault())
            .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"))
    } else if (value.toDouble() == long.toDouble()) {
        long.toString()
    } else {
        value.toString()
    }
}

private fun scalarText(value: Any?): String = when (value) {
    null -> "—"
    is Boolean -> if (value) "是" else "否"
    is String -> value
    else -> value.toString()
}

private fun truncate(text: String): String {
    val single = text.replace("\r\n", "\n")
    return if (single.length <= MAX_TEXT) single else single.take(MAX_TEXT) + "…"
}

private fun str(value: Any?): String = when (value) {
    null -> ""
    is String -> value
    is Number -> if (value.toDouble() == value.toLong().toDouble()) value.toLong().toString() else value.toString()
    else -> value.toString()
}

private fun intOf(value: Any?): Int? = when (value) {
    is Number -> value.toInt()
    is String -> value.trim().toIntOrNull()
    else -> null
}

/** 尽量格式化 JSON；解析失败或过长时退回原文。 */
fun prettyJsonOrRaw(raw: String): String {
    val text = raw.trim()
    if (text.isEmpty()) return raw
    val parsed = runCatching { Json.parse(text) }.getOrNull() ?: return raw.take(MAX_RAW_JSON)
    return prettyJson(parsed).take(MAX_RAW_JSON)
}

/** 两空格缩进的 JSON 输出（项目没有现成的 pretty printer）。 */
fun prettyJson(value: Any?, indent: Int = 0): String {
    val pad = "  ".repeat(indent)
    val childPad = "  ".repeat(indent + 1)
    return when (value) {
        is Map<*, *> -> {
            if (value.isEmpty()) "{}" else value.entries.joinToString(
                separator = ",\n",
                prefix = "{\n",
                postfix = "\n$pad}"
            ) { (key, item) ->
                "$childPad${Json.write(key.toString())}: ${prettyJson(item, indent + 1)}"
            }
        }

        is List<*> -> {
            if (value.isEmpty()) "[]" else value.joinToString(
                separator = ",\n",
                prefix = "[\n",
                postfix = "\n$pad]"
            ) { item -> "$childPad${prettyJson(item, indent + 1)}" }
        }

        else -> Json.write(value)
    }
}
