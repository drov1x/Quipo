package app.quipo.ui.ai

import app.quipo.ai.model.AiSessionSummary
import app.quipo.ai.model.AiEntry
import app.quipo.ai.provider.TokenUsage
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * AI 页的纯展示逻辑（不依赖 Compose / Android，可单测）。
 *
 * 这里只做「数据 → 文案/结构」的转换：会话分组、问候语、相对时间、轻量 Markdown 分块。
 * 真正的渲染在 [AiMarkdown] / [AiScreen] 里。
 */

// ---------------------------------------------------------------------------
// 会话列表
// ---------------------------------------------------------------------------

/** 会话列表的一个分组（今天 / 近 7 天 / 更早）。 */
data class AiSessionGroup(val title: String, val sessions: List<AiSessionSummary>)

/**
 * 按「今天 / 近 7 天 / 更早」分组，组内按更新时间倒序。
 *
 * 空组不返回；输入为空时返回空列表（UI 显示「还没有对话」）。
 */
fun groupSessions(
    sessions: List<AiSessionSummary>,
    now: Long,
    zone: ZoneId = ZoneId.systemDefault()
): List<AiSessionGroup> {
    if (sessions.isEmpty()) return emptyList()
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val weekAgo = today.minusDays(6)
    val sorted = sessions.sortedByDescending { it.updatedAt }
    val todayItems = ArrayList<AiSessionSummary>()
    val weekItems = ArrayList<AiSessionSummary>()
    val olderItems = ArrayList<AiSessionSummary>()
    sorted.forEach { session ->
        val day = Instant.ofEpochMilli(session.updatedAt).atZone(zone).toLocalDate()
        when {
            day == today -> todayItems += session
            !day.isBefore(weekAgo) -> weekItems += session
            else -> olderItems += session
        }
    }
    return buildList {
        if (todayItems.isNotEmpty()) add(AiSessionGroup("今天", todayItems))
        if (weekItems.isNotEmpty()) add(AiSessionGroup("近 7 天", weekItems))
        if (olderItems.isNotEmpty()) add(AiSessionGroup("更早", olderItems))
    }
}

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")
private val monthDayFormat = DateTimeFormatter.ofPattern("M月d日")

/** 会话行右侧的时间：今天显示时刻，今年显示月日，更早显示年月。 */
fun sessionTimeLabel(updatedAt: Long, now: Long, zone: ZoneId = ZoneId.systemDefault()): String {
    val at = Instant.ofEpochMilli(updatedAt).atZone(zone)
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val day = at.toLocalDate()
    return when {
        day == today -> clockFormat.format(at)
        day.year == today.year -> monthDayFormat.format(at)
        else -> "${day.year}/${day.monthValue}/${day.dayOfMonth}"
    }
}

// ---------------------------------------------------------------------------
// 欢迎空态
// ---------------------------------------------------------------------------

/** 按时段的问候语（与 PC 一致：「下午好，我是 Quipo 的 AI 助手」）。 */
fun greetingFor(hour: Int): String = when {
    hour in 5..8 -> "早上好"
    hour in 9..11 -> "上午好"
    hour in 12..13 -> "中午好"
    hour in 14..17 -> "下午好"
    hour in 18..22 -> "晚上好"
    else -> "夜深了"
}

/** 右滑 dock 打开 AI 快捷输入的阈值（约 64–72dp，取中间值 68dp）。 */
const val AI_QUICK_OPEN_THRESHOLD_DP: Float = 68f

/** 拖动距离是否已经过阈值（释放时展开；未过回弹）。 */
fun shouldOpenAiQuickBar(dragDp: Float, thresholdDp: Float = AI_QUICK_OPEN_THRESHOLD_DP): Boolean =
    dragDp >= thresholdDp

private val weekdayNames = listOf("星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")

/** 空态标题下的日期行：「12月17日 星期三」。 */
fun dateLine(date: LocalDate): String =
    "${date.monthValue}月${date.dayOfMonth}日 ${weekdayNames[date.dayOfWeek.value - 1]}"

// ---------------------------------------------------------------------------
// 思考 / 流式 / 输入
// ---------------------------------------------------------------------------

/**
 * 思考折叠条的文案：生成中「思考中…」，结束后尽量带上真实秒数。
 *
 * 秒数只在本次运行时有数据；重新打开会话后没有耗时记录，就退化为「已深度思考」，
 * 不按消息时间差编造。
 */
fun reasoningLabel(streaming: Boolean, seconds: Int?): String = when {
    seconds != null && seconds > 0 -> "已深度思考 $seconds 秒"
    streaming -> "思考中…"
    else -> "已深度思考"
}

/** 软件键盘的发送键只在「可发送且确实有内容」时真正发送，避免空消息。 */
fun imeSendEnabled(canSend: Boolean, hasContent: Boolean): Boolean = canSend && hasContent

/** 删除单个会话的确认文案（本机删除、不同步、不可恢复）。 */
fun sessionDeleteMessage(title: String): String =
    "「${title.ifBlank { "新对话" }}」及其图片会从本机删除（不会同步到其它设备），且不可恢复。"

// ---------------------------------------------------------------------------
// 错误恢复 / 引用 chip
// ---------------------------------------------------------------------------

/**
 * 这个错误是否应该给「检查 Key」入口。
 *
 * 只按错误文案做粗分类（Key/401/鉴权/认证），不改变错误合同本身。
 */
fun errorNeedsKeyCheck(message: String): Boolean {
    val lower = message.lowercase()
    return "401" in lower ||
        "403" in lower ||
        "unauthorized" in lower ||
        "forbidden" in lower ||
        "api key" in lower ||
        "api_key" in lower ||
        "apikey" in lower ||
        "密钥" in message ||
        "鉴权" in message ||
        "认证" in message
}

/** 引用 chip 能做的动作；NONE 表示该类型在 Android 没有对应详情路由，只展示不跳转。 */
enum class AiRefChipAction { OPEN_TASK, OPEN_LIST, NONE }

/** 引用 chip 的纯展示映射（类型 → 文案/动作/类型标签）。 */
data class AiRefChipUi(
    val label: String,
    val typeLabel: String,
    val action: AiRefChipAction
)

/**
 * 所有引用类型都要有 chip，不能静默丢弃：
 * 任务/清单可跳转；备忘/习惯/课程等 Android 暂无详情路由时保留禁用态说明。
 */
fun refChipUi(type: String, title: String): AiRefChipUi {
    val safeTitle = title.ifBlank { "未命名" }
    return when (type.lowercase()) {
        "task", "tasks" -> AiRefChipUi("查看「$safeTitle」", "日程", AiRefChipAction.OPEN_TASK)
        "list", "lists" -> AiRefChipUi("打开清单「$safeTitle」", "清单", AiRefChipAction.OPEN_LIST)
        "memo", "memos" -> AiRefChipUi("备忘「$safeTitle」", "备忘", AiRefChipAction.NONE)
        "habit", "habits" -> AiRefChipUi("习惯「$safeTitle」", "习惯", AiRefChipAction.NONE)
        "course", "courses" -> AiRefChipUi("课程「$safeTitle」", "课程", AiRefChipAction.NONE)
        else -> {
            val typeLabel = type.ifBlank { "引用" }
            AiRefChipUi("引用（$typeLabel）「$safeTitle」", typeLabel, AiRefChipAction.NONE)
        }
    }
}

// ---------------------------------------------------------------------------
// 用量 / 工具详情
// ---------------------------------------------------------------------------

/** 回答下方小气泡的文案：有 usage 显示输入/输出，没有就说明只有本轮信息。 */
fun usageChipLabel(usage: TokenUsage?): String =
    usage?.let { "tokens ${it.promptTokens}/${it.completionTokens}" } ?: "本轮信息"

/** 用量弹层的字段行（统一命名与单位；调用方只在有 usage 时展示）。 */
fun usageRows(usage: TokenUsage): List<Pair<String, String>> = listOf(
    "输入" to "${usage.promptTokens} tokens",
    "缓存命中" to "${usage.cacheHitTokens} tokens",
    "输出" to "${usage.completionTokens} tokens",
    "合计" to "${usage.totalTokens} tokens"
)

/**
 * 工具详情里可安全展示的字段白名单。
 *
 * 只取顶层标量，并明确排除 id/uuid/路径/堆栈/原始 JSON；没有命中时返回空列表，
 * 由 UI 继续只显示摘要与错误码。
 */
fun safeToolDetail(resultJson: String?): List<Pair<String, String>> {
    if (resultJson.isNullOrBlank()) return emptyList()
    val root = runCatching { app.quipo.sync.Json.parse(resultJson) as? Map<*, *> }.getOrNull()
        ?: return emptyList()
    val data = (root["data"] as? Map<*, *>) ?: root
    val labels = mapOf(
        "title" to "标题",
        "name" to "名称",
        "subject" to "名称",
        "status" to "状态",
        "count" to "数量",
        "created" to "新建",
        "updated" to "更新",
        "deleted" to "删除",
        "skipped" to "跳过",
        "total" to "合计",
        "week" to "周次",
        "courseCount" to "课程数"
    )
    return labels.mapNotNull { (key, label) ->
        val value = data[key] ?: return@mapNotNull null
        val text = when (value) {
            is String -> value.takeIf { it.isNotBlank() }?.take(120)
            is Number, is Boolean -> value.toString()
            else -> null
        } ?: return@mapNotNull null
        label to text
    }
}

// ---------------------------------------------------------------------------
// 删除确认
// ---------------------------------------------------------------------------

/** 删除确认弹窗剩余的秒数（向上取整，最小 0）。 */
fun remainingSeconds(expiresAt: Long, now: Long): Int {
    val left = expiresAt - now
    if (left <= 0L) return 0
    return ((left + 999) / 1000).toInt()
}

private val dueFormat = DateTimeFormatter.ofPattern("M月d日 HH:mm")

/** 到期时间的展示；null 表示「未安排」。 */
fun dueLabel(epochMillis: Long?, zone: ZoneId = ZoneId.systemDefault()): String =
    epochMillis?.let { dueFormat.format(Instant.ofEpochMilli(it).atZone(zone)) } ?: "未安排"

// ---------------------------------------------------------------------------
// 本轮统计（用量气泡）
// ---------------------------------------------------------------------------

/** 某一轮里的工具调用与写入计数。 */
data class AiTurnStats(val toolCalls: Int = 0, val written: Int = 0)

/**
 * 有副作用的工具（写入/动作），用于「已写入 N 条」。
 *
 * 删除入队工具（`*_delete`）与 `delete_finish` 不算写入：它们只是排队/确认，
 * 真正的删除结果由确认流程负责，这里不重复计数。
 */
private val WRITE_TOOL_NAMES = setOf(
    "tasks_create", "tasks_update", "tasks_set_done", "tasks_move_to_list",
    "lists_create", "lists_update", "memos_create", "memos_update", "habits_check_in",
    "sync_trigger", "timetable_update", "courses_create_batch", "courses_update"
)

/**
 * 统计某条助手回复所在「本轮」的工具调用次数与成功写入条数。
 *
 * 一轮从最近一条用户消息之后算起，到 [assistantId] 对应的助手条目为止；
 * 工具条目按 `ok` 判断是否写入成功。
 */
fun turnStats(entries: List<AiEntry>, assistantId: String): AiTurnStats {
    val end = entries.indexOfFirst { it.id == assistantId }
    if (end < 0) return AiTurnStats()
    var start = -1
    for (i in end downTo 0) {
        if (entries[i] is AiEntry.User) {
            start = i
            break
        }
    }
    var calls = 0
    var written = 0
    for (i in start + 1..end) {
        val tool = entries[i] as? AiEntry.Tool ?: continue
        calls++
        if (tool.ok && tool.name in WRITE_TOOL_NAMES) written++
    }
    return AiTurnStats(toolCalls = calls, written = written)
}

// ---------------------------------------------------------------------------
// 轻量 Markdown
// ---------------------------------------------------------------------------

/** 行内片段：纯文本 + 加粗/行内代码/斜体标记（渲染时再转成 AnnotatedString）。 */
data class AiInline(
    val text: String,
    val bold: Boolean = false,
    val code: Boolean = false,
    val italic: Boolean = false
)

/** Markdown 块级结构（只支持聊天回答里常见的那些，不执行 HTML）。 */
sealed interface AiMarkdownBlock {
    data class Heading(val level: Int, val segments: List<AiInline>) : AiMarkdownBlock
    data class Paragraph(val segments: List<AiInline>) : AiMarkdownBlock
    data class Bullet(val ordered: Boolean, val index: Int, val segments: List<AiInline>) : AiMarkdownBlock
    data class Quote(val segments: List<AiInline>) : AiMarkdownBlock
    data class Code(val text: String) : AiMarkdownBlock
    data class Table(val header: List<List<AiInline>>, val rows: List<List<List<AiInline>>>) : AiMarkdownBlock
    data object Divider : AiMarkdownBlock
}

/**
 * 把模型回答解析成块。
 *
 * 支持：标题（#~######）、段落、无序/有序列表、引用、围栏代码块、表格、分隔线；
 * 其余（HTML、图片、链接语法等）都按普通文本处理，不做任何执行。
 */
fun parseMarkdown(text: String): List<AiMarkdownBlock> {
    val blocks = ArrayList<AiMarkdownBlock>()
    val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    var i = 0
    val paragraph = ArrayList<String>()

    fun flushParagraph() {
        if (paragraph.isEmpty()) return
        blocks += AiMarkdownBlock.Paragraph(parseInline(paragraph.joinToString("\n")))
        paragraph.clear()
    }

    while (i < lines.size) {
        val raw = lines[i]
        val line = raw.trimEnd()
        val trimmed = line.trim()

        // 围栏代码块
        if (trimmed.startsWith("```")) {
            flushParagraph()
            val code = ArrayList<String>()
            i++
            while (i < lines.size && !lines[i].trim().startsWith("```")) {
                code += lines[i]
                i++
            }
            if (i < lines.size) i++ // 跳过结束围栏
            blocks += AiMarkdownBlock.Code(code.joinToString("\n"))
            continue
        }

        when {
            trimmed.isEmpty() -> {
                flushParagraph()
                i++
            }

            // 分隔线（--- / *** / ___，至少三个）
            trimmed.matches(Regex("^([-*_])\\1{2,}$")) -> {
                flushParagraph()
                blocks += AiMarkdownBlock.Divider
                i++
            }

            headingLevel(trimmed) > 0 -> {
                flushParagraph()
                val level = headingLevel(trimmed)
                blocks += AiMarkdownBlock.Heading(level, parseInline(trimmed.drop(level).trim()))
                i++
            }

            // 表格：连续以 | 开头的行；第二行是全部分隔符时作为对齐行丢弃
            trimmed.startsWith("|") -> {
                flushParagraph()
                val rows = ArrayList<String>()
                while (i < lines.size && lines[i].trim().startsWith("|")) {
                    rows += lines[i].trim()
                    i++
                }
                val cells = rows.map(::splitTableRow)
                if (cells.size >= 2 && cells[1].all { it.trim().matches(Regex("^:?-{1,}:?$")) }) {
                    blocks += AiMarkdownBlock.Table(
                        header = cells.first().map(::parseInline),
                        rows = cells.drop(2).map { row -> row.map(::parseInline) }
                    )
                } else {
                    // 不是标准表格（没有分隔行）：按普通段落显示
                    rows.forEach { paragraph += it }
                }
            }

            trimmed.startsWith(">") -> {
                flushParagraph()
                blocks += AiMarkdownBlock.Quote(parseInline(trimmed.trimStart('>').trim()))
                i++
            }

            bulletMatch(trimmed) != null -> {
                flushParagraph()
                val match = bulletMatch(trimmed)!!
                val ordered = match.ordered
                val index = if (ordered) match.index else 0
                blocks += AiMarkdownBlock.Bullet(ordered, index, parseInline(match.content))
                i++
            }

            else -> {
                paragraph += line
                i++
            }
        }
    }
    flushParagraph()
    return blocks
}

/** 流式正文的显示光标；只参与渲染，绝不写回持久化正文。 */
const val STREAMING_CURSOR = "▍"

/**
 * 把流式光标追加到已解析的 Markdown 块上（纯函数）。
 *
 * 光标在 [parseMarkdown] **之后**追加，不参与 Markdown 语法：
 * - 正文以表格分隔行结尾时，`|---|▍` 不会被当成新的表格行，表格不会瞬时退化成段落；
 * - 正文以结束代码围栏结尾时，` ```▍` 不会被当成新围栏，光标仍显示在代码块里；
 * - 只改渲染用的块，不碰持久化正文。
 */
fun withStreamingCursor(blocks: List<AiMarkdownBlock>): List<AiMarkdownBlock> {
    val cursor = AiInline(STREAMING_CURSOR)
    if (blocks.isEmpty()) return listOf(AiMarkdownBlock.Paragraph(listOf(cursor)))
    val last = blocks.last()
    val updated: AiMarkdownBlock = when (last) {
        is AiMarkdownBlock.Heading -> last.copy(segments = last.segments + cursor)
        is AiMarkdownBlock.Paragraph -> last.copy(segments = last.segments + cursor)
        is AiMarkdownBlock.Bullet -> last.copy(segments = last.segments + cursor)
        is AiMarkdownBlock.Quote -> last.copy(segments = last.segments + cursor)
        is AiMarkdownBlock.Code -> last.copy(text = last.text + STREAMING_CURSOR)
        is AiMarkdownBlock.Table -> when {
            last.rows.isNotEmpty() -> {
                val rows = last.rows.toMutableList()
                val lastRow = rows.last().toMutableList()
                if (lastRow.isEmpty()) {
                    lastRow += listOf(cursor)
                } else {
                    lastRow[lastRow.lastIndex] = lastRow.last() + cursor
                }
                rows[rows.lastIndex] = lastRow
                last.copy(rows = rows)
            }

            last.header.isNotEmpty() -> {
                val header = last.header.toMutableList()
                header[header.lastIndex] = header.last() + cursor
                last.copy(header = header)
            }

            else -> AiMarkdownBlock.Paragraph(listOf(cursor))
        }

        AiMarkdownBlock.Divider -> AiMarkdownBlock.Paragraph(listOf(cursor))
    }
    return blocks.dropLast(1) + updated
}

private fun headingLevel(line: String): Int {
    val hashes = line.takeWhile { it == '#' }.length
    if (hashes !in 1..6) return 0
    // "#hashtag"（# 后没有空格）不当标题，避免把话题标签渲染成大标题
    if (line.length > hashes && line[hashes] != ' ') return 0
    return hashes
}

private data class BulletMatch(val ordered: Boolean, val index: Int, val content: String)

private fun bulletMatch(line: String): BulletMatch? {
    val unordered = Regex("^[-*+]\\s+(.*)$").find(line)
    if (unordered != null) return BulletMatch(false, 0, unordered.groupValues[1])
    val ordered = Regex("^(\\d{1,3})[.)]\\s+(.*)$").find(line)
    if (ordered != null) {
        return BulletMatch(true, ordered.groupValues[1].toIntOrNull() ?: 1, ordered.groupValues[2])
    }
    return null
}

/** 表格行 → 单元格文本；首尾的 | 去掉，中间的 | 分隔（不支持转义，够用）。 */
private fun splitTableRow(row: String): List<String> {
    var body = row.trim()
    if (body.startsWith("|")) body = body.drop(1)
    if (body.endsWith("|")) body = body.dropLast(1)
    return body.split('|').map { it.trim() }
}

/**
 * 行内标记：`**加粗**`、`` `代码` ``、`*斜体*` / `_斜体_`。
 *
 * 未闭合的标记按普通文本保留；不解析链接/HTML。
 */
fun parseInline(text: String): List<AiInline> {
    val out = ArrayList<AiInline>()
    val buffer = StringBuilder()
    var i = 0

    fun flush() {
        if (buffer.isNotEmpty()) {
            out += AiInline(buffer.toString())
            buffer.clear()
        }
    }

    while (i < text.length) {
        val rest = text.substring(i)
        when {
            rest.startsWith("**") -> {
                val end = text.indexOf("**", i + 2)
                if (end > i + 2) {
                    flush()
                    out += AiInline(text.substring(i + 2, end), bold = true)
                    i = end + 2
                } else {
                    buffer.append("**")
                    i += 2
                }
            }

            rest.startsWith("`") -> {
                val end = text.indexOf('`', i + 1)
                if (end > i + 1) {
                    flush()
                    out += AiInline(text.substring(i + 1, end), code = true)
                    i = end + 1
                } else {
                    buffer.append('`')
                    i++
                }
            }

            rest.startsWith("*") || rest.startsWith("_") -> {
                val marker = text[i]
                val end = text.indexOf(marker, i + 1)
                if (end > i + 1) {
                    flush()
                    out += AiInline(text.substring(i + 1, end), italic = true)
                    i = end + 1
                } else {
                    buffer.append(marker)
                    i++
                }
            }

            else -> {
                buffer.append(text[i])
                i++
            }
        }
    }
    flush()
    return out
}
