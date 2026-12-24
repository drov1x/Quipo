package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// ---------------------------------------------------------------------------
// 轻量 Markdown（与 Android 端 AiFormatting.kt / AiMarkdown.kt 严格对齐）
//
// 只做展示，不执行 HTML；支持标题、段落、列表、引用、围栏代码块、表格与分隔线，
// 行内支持 **加粗**、`代码`、*斜体* / _斜体_。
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

        // 围栏代码块：保留原始行（含行尾空白），不做行内解析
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

            // 分隔线（--- / *** / ___，同字符至少三个，无空格）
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

/** 标题级别：1~6 个 #，且 # 后必须是空格（`#标签` 不算标题）。 */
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

/** 表格行 → 单元格文本；首尾的 | 去掉，中间的 | 分隔（不支持转义）。 */
private fun splitTableRow(row: String): List<String> {
    var body = row.trim()
    if (body.startsWith("|")) body = body.drop(1)
    if (body.endsWith("|")) body = body.dropLast(1)
    return body.split('|').map { it.trim() }
}

/**
 * 行内标记：`**加粗**`、`` `代码` ``、`*斜体*` / `_斜体_`。
 *
 * 未闭合的标记按普通文本保留；不支持嵌套组合、链接/HTML、删除线与转义。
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

/** 行内片段 → AnnotatedString（加粗 / 斜体 / 行内代码，无背景色）。 */
fun inlineText(segments: List<AiInline>): AnnotatedString = buildAnnotatedString {
    segments.forEach { segment ->
        withStyle(
            SpanStyle(
                fontWeight = if (segment.bold) FontWeight.Bold else null,
                fontStyle = if (segment.italic) FontStyle.Italic else null,
                fontFamily = if (segment.code) FontFamily.Monospace else null
            )
        ) {
            append(segment.text)
        }
    }
}

// ---------------------------------------------------------------------------
// 渲染
// ---------------------------------------------------------------------------

/**
 * 轻量 Markdown 渲染：只用 Compose 的 Text / 基础布局，不解析 HTML、不执行任何内容。
 *
 * 支持标题、段落、列表、引用、代码块、表格与分隔线（解析见 [parseMarkdown]）。
 */
@Composable
fun AiMarkdownText(text: String, modifier: Modifier = Modifier) {
    val blocks = remember(text) { parseMarkdown(text) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block -> MarkdownBlock(block) }
    }
}

@Composable
private fun MarkdownBlock(block: AiMarkdownBlock) {
    when (block) {
        is AiMarkdownBlock.Heading -> Text(
            text = inlineText(block.segments),
            style = when (block.level) {
                1 -> AppType.title
                2 -> AppType.section
                else -> AppType.body.copy(fontWeight = FontWeight.SemiBold)
            },
            color = Ink.ink,
            modifier = Modifier.padding(top = if (block.level == 1) 4.dp else 0.dp)
        )

        is AiMarkdownBlock.Paragraph -> Text(
            text = inlineText(block.segments),
            style = AppType.body,
            color = Ink.ink
        )

        is AiMarkdownBlock.Bullet -> Row(Modifier.fillMaxWidth()) {
            Text(
                text = if (block.ordered) "${block.index}. " else "•",
                style = AppType.body,
                color = Ink.muted,
                modifier = Modifier.width(22.dp)
            )
            Text(
                text = inlineText(block.segments),
                style = AppType.body,
                color = Ink.ink,
                modifier = Modifier.weight(1f)
            )
        }

        is AiMarkdownBlock.Quote -> Row(Modifier.fillMaxWidth()) {
            Box(
                Modifier
                    .width(3.dp)
                    .height(20.dp)
                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.5f), RoundedCornerShape(2.dp))
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = inlineText(block.segments),
                style = AppType.body,
                color = Ink.muted,
                modifier = Modifier.weight(1f)
            )
        }

        is AiMarkdownBlock.Code -> Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Ink.surfaceHigh)
        ) {
            // 显式「复制代码」：成功/失败都显示真实反馈，不假装已复制。
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, top = 6.dp),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                CopyCodeAction(code = block.text)
            }
            Text(
                text = block.text,
                style = AppType.body.copy(fontFamily = FontFamily.Monospace),
                color = Ink.ink,
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(start = 12.dp, end = 12.dp, bottom = 12.dp)
            )
        }

        /*
         * 表格：先按可用宽度均分列；放不下（列多/窗口窄）时给每列一个最小宽度并横向滚动。
         *
         * 不能直接「horizontalScroll 里放 fillMaxWidth 的 Row + weight」：滚动容器给的是
         * 无限宽约束，weight 会退化成极窄。这里用 BoxWithConstraints 拿到有限宽度，
         * 给每一行/每个单元格明确的 dp 宽度。
         */
        is AiMarkdownBlock.Table -> BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columnCount = maxOf(1, block.header.size, block.rows.maxOfOrNull { it.size } ?: 0)
            val minColumnWidth = 84.dp
            val totalWidth = maxOf(maxWidth, minColumnWidth * columnCount)
            val columnWidth = totalWidth / columnCount
            Column(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
            ) {
                Column(
                    Modifier
                        .width(totalWidth)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Ink.surfaceHigh)
                ) {
                    TableRow(block.header, columnCount, columnWidth, header = true)
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline))
                    block.rows.forEachIndexed { index, row ->
                        TableRow(row, columnCount, columnWidth, header = false)
                        if (index != block.rows.lastIndex) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(Ink.outline.copy(alpha = 0.5f))
                            )
                        }
                    }
                }
            }
        }

        AiMarkdownBlock.Divider -> Box(
            Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(Ink.outline)
        )
    }
}

/**
 * 代码块右上角的复制按钮：点击写系统剪贴板，成功显示「已复制代码」，
 * 失败显示降级说明（绝不显示成功）。
 */
@Composable
private fun CopyCodeAction(code: String) {
    var feedback by remember(code) { mutableStateOf<String?>(null) }
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    LaunchedEffect(feedback) {
        if (feedback != null) {
            delay(2_000)
            feedback = null
        }
    }
    val failed = feedback == COPY_CODE_FAILED
    Text(
        text = feedback ?: "复制代码",
        style = AppType.micro,
        color = when {
            failed -> MaterialTheme.colorScheme.error
            feedback != null -> Ink.success
            else -> Ink.muted
        },
        modifier = Modifier
            .focusRing(
                focused,
                MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                6.dp,
                1.dp,
                1.dp
            )
            .clip(RoundedCornerShape(6.dp))
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button
            ) {
                feedback = copyCodeFeedback(code, ::copyTextToClipboard)
            }
            .semantics { contentDescription = "复制代码块" }
            .padding(horizontal = 6.dp, vertical = 3.dp)
    )
}

@Composable
private fun TableRow(
    cells: List<List<AiInline>>,
    columnCount: Int,
    columnWidth: Dp,
    header: Boolean
) {
    Row(verticalAlignment = Alignment.Top) {
        repeat(columnCount) { index ->
            val cell = cells.getOrNull(index)
            Text(
                text = if (cell == null) AnnotatedString("") else inlineText(cell),
                style = AppType.meta,
                fontWeight = if (header) FontWeight.SemiBold else null,
                color = if (header) Ink.ink else Ink.muted,
                modifier = Modifier
                    .width(columnWidth)
                    .padding(vertical = 4.dp, horizontal = 8.dp)
            )
        }
    }
}
