package app.quipo.desktop

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation

// ---------------------------------------------------------------------------
// 备忘 Markdown：块级读写 + 行内 WYSIWYG 映射
//
// 存储仍是 Markdown 原文（memo.text）。这里只做「原文 <-> 块/样式」的纯逻辑，
// 不依赖 Compose UI 状态，方便单测。
//
// canonical 口径见 tmp/F05-markdown-contract.md（F05 Q2）：
//   canonicalMemoMarkdown(x) = serializeMemoBlocks(parseMemoBlocks(x))，必须幂等。
// ---------------------------------------------------------------------------

/** 备忘编辑器里的一个块。 */
sealed interface MemoBlock {
    data class Paragraph(val text: String) : MemoBlock
    data class Heading(val level: Int, val text: String) : MemoBlock
    data class Bullet(val text: String) : MemoBlock
    data class Ordered(val number: Int, val text: String) : MemoBlock
    data class Quote(val text: String) : MemoBlock
    data class Code(val language: String, val text: String) : MemoBlock
    data class Table(val header: List<String>, val rows: List<List<String>>) : MemoBlock
    data object Divider : MemoBlock
}

private val HEADING = Regex("^ {0,3}(#{1,6})\\s+(.*)$")
private val ORDERED = Regex("^ {0,3}(\\d{1,9})[.)]\\s+(.*)$")
private val BULLET = Regex("^ {0,3}[-*+]\\s+(.*)$")
private val QUOTE = Regex("^\\s*>\\s?(.*)$")
private val DIVIDER = Regex("^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
private val FENCE = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")
private val TABLE_SEPARATOR_CELL = Regex("^:?-{1,}:?$")

// ---------------------------------------------------------------------------
// 解析
// ---------------------------------------------------------------------------

/**
 * 按块解析 Markdown；不认识的语法一律作为普通段落保留原文。
 *
 * 标题/列表/围栏要求前导缩进 ≤3（4 空格是段落）；引用/分隔线忽略缩进；
 * 围栏支持 ``` 与 ~~~，闭合围栏缩进 ≤3 且长度不小于开启围栏。
 */
fun parseMemoBlocks(markdown: String): List<MemoBlock> {
    val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val blocks = mutableListOf<MemoBlock>()
    val paragraph = mutableListOf<String>()
    var i = 0

    fun flushParagraph() {
        if (paragraph.isNotEmpty()) {
            blocks += MemoBlock.Paragraph(paragraph.joinToString("\n"))
            paragraph.clear()
        }
    }

    while (i < lines.size) {
        val line = lines[i]

        val fence = FENCE.matchEntire(line)
        if (fence != null) {
            flushParagraph()
            val marker = fence.groupValues[1]
            val language = fence.groupValues[2].trim()
            val code = mutableListOf<String>()
            i++
            while (i < lines.size) {
                val close = FENCE.matchEntire(lines[i])
                if (close != null && close.groupValues[1].first() == marker.first() &&
                    close.groupValues[1].length >= marker.length && close.groupValues[2].isBlank()
                ) {
                    i++
                    break
                }
                code += lines[i]
                i++
            }
            blocks += MemoBlock.Code(language, code.joinToString("\n"))
            continue
        }

        if (line.isBlank()) {
            flushParagraph()
            i++
            continue
        }

        val heading = HEADING.matchEntire(line)
        if (heading != null) {
            flushParagraph()
            blocks += MemoBlock.Heading(heading.groupValues[1].length, heading.groupValues[2])
            i++
            continue
        }
        if (DIVIDER.matches(line)) {
            flushParagraph()
            blocks += MemoBlock.Divider
            i++
            continue
        }
        val bullet = BULLET.matchEntire(line)
        if (bullet != null) {
            flushParagraph()
            blocks += MemoBlock.Bullet(bullet.groupValues[1])
            i++
            continue
        }
        val ordered = ORDERED.matchEntire(line)
        if (ordered != null) {
            flushParagraph()
            blocks += MemoBlock.Ordered(
                ordered.groupValues[1].toIntOrNull() ?: 1,
                ordered.groupValues[2]
            )
            i++
            continue
        }
        val quote = QUOTE.matchEntire(line)
        if (quote != null) {
            flushParagraph()
            blocks += MemoBlock.Quote(quote.groupValues[1])
            i++
            continue
        }
        // 表格优先级最低（围栏>空白>标题>分隔线>引用>无序>有序>表格>段落）：
        // 当前行含未转义 | 且下一行是分隔行（外框竖线可选）。
        if (memoIsTableRow(line) && i + 1 < lines.size && memoIsTableSeparator(lines[i + 1])) {
            flushParagraph()
            val separator = memoSplitTableRow(lines[i + 1])
            val header = memoSplitTableRow(line).let { cells ->
                (0 until maxOf(cells.size, separator.size)).map { cells.getOrElse(it) { "" } }
            }
            val rows = mutableListOf<List<String>>()
            i += 2
            // 表体里再来一行看起来像对齐行的内容也按数据行保留（否则整行会被吞掉）。
            while (i < lines.size && memoIsTableRow(lines[i])) {
                rows += memoSplitTableRow(lines[i])
                i++
            }
            blocks += MemoBlock.Table(header, rows)
            continue
        }
        paragraph += line
        i++
    }
    flushParagraph()
    return blocks.ifEmpty { listOf(MemoBlock.Paragraph("")) }
}

// ---------------------------------------------------------------------------
// Canonical 序列化
// ---------------------------------------------------------------------------

/** 共享 canonical：解析后按契约 C 重新输出（幂等）。 */
fun canonicalMemoMarkdown(source: String): String = serializeMemoBlocks(parseMemoBlocks(source))

/** 把块序列化回 Markdown 原文；空块不产生垃圾，连续同类列表/引用用单换行。 */
fun serializeMemoBlocks(blocks: List<MemoBlock>): String {
    val sb = StringBuilder()
    var previousKind: String? = null
    var orderedCounter = 0
    blocks.forEach { block ->
        val kind = when (block) {
            is MemoBlock.Bullet -> "bullet"
            is MemoBlock.Ordered -> "ordered"
            is MemoBlock.Quote -> "quote"
            else -> null
        }
        val number = if (block is MemoBlock.Ordered) {
            if (previousKind == "ordered") orderedCounter + 1 else 1
        } else {
            null
        }
        val rendered = renderBlock(block, number) ?: return@forEach
        if (block is MemoBlock.Ordered) orderedCounter = number!! else orderedCounter = 0
        if (sb.isNotEmpty()) {
            val tight = kind != null && previousKind == kind
            sb.append(if (tight) '\n' else "\n\n")
        }
        sb.append(rendered)
        previousKind = kind
    }
    return sb.toString()
}

private fun renderBlock(block: MemoBlock, orderedNumber: Int?): String? = when (block) {
    is MemoBlock.Paragraph -> block.text.split('\n')
        .map { escapeParagraphLine(canonicalInline(it)) }
        .joinToString("\n")
        .ifBlank { null }

    is MemoBlock.Heading -> {
        val text = canonicalInline(block.text).trim()
        if (text.isEmpty()) null else "${"#".repeat(block.level.coerceIn(1, 6))} $text"
    }

    is MemoBlock.Bullet -> {
        val text = canonicalInline(block.text).trim()
        if (text.isEmpty()) null else "- $text"
    }

    is MemoBlock.Ordered -> {
        val text = canonicalInline(block.text).trim()
        if (text.isEmpty()) null else "${orderedNumber ?: block.number}. $text"
    }

    is MemoBlock.Quote -> {
        val lines = block.text.split('\n')
            .map { canonicalInline(it) }
            .filter { it.isNotBlank() }
        if (lines.isEmpty()) null else lines.joinToString("\n") { "> $it" }
    }

    is MemoBlock.Code -> {
        val language = block.language.trim()
        if (language.isEmpty() && block.text.isEmpty()) null
        else {
            val fence = "`".repeat(maxOf(3, longestLineStartBacktickRun(block.text) + 1))
            "$fence$language\n${block.text}\n$fence"
        }
    }

    is MemoBlock.Table -> memoTableMarkdown(block.header, block.rows)
    MemoBlock.Divider -> "---"
}

/** 代码内容里行首最长反引号串（围栏必须更长）。 */
private fun longestLineStartBacktickRun(text: String): Int =
    text.split('\n').maxOfOrNull { line -> line.takeWhile { it == '`' }.length } ?: 0

/**
 * 段落行首块标记的必要转义（4 空格缩进也是段落）：
 * `- x` → `\- x`、`# x` → `\# x`、`1. x` → `1\. x`、```` ``` ```` → ``\``` ``、`---` → `\---`。
 */
private fun escapeParagraphLine(line: String): String {
    val indent = line.takeWhile { it == ' ' || it == '\t' }
    val rest = line.drop(indent.length)
    if (rest.isEmpty() || rest.startsWith("\\")) return line
    // 只有行首真的会被解析成块标记时才转义（V12）。
    if (DIVIDER.matches(line)) return indent + "\\" + rest
    if (Regex("^#{1,6}\\s").containsMatchIn(rest)) return indent + "\\" + rest
    if (rest.startsWith(">")) return indent + "\\" + rest
    if (Regex("^[-*+]\\s").containsMatchIn(rest)) return indent + "\\" + rest
    val ordered = Regex("^(\\d{1,9})([.)])\\s").find(rest)
    if (ordered != null) {
        val digits = ordered.groupValues[1]
        val punct = ordered.groupValues[2]
        return indent + digits + "\\" + punct + rest.substring(digits.length + 1)
    }
    if (rest.startsWith("```") || rest.startsWith("~~~")) return indent + "\\" + rest
    return line
}

// ---------------------------------------------------------------------------
// 行内 canonical（与 Android 同规则；表格单元格除外）
// ---------------------------------------------------------------------------

private fun escapeInlinePlain(text: String): String = buildString {
    text.forEach { ch ->
        when (ch) {
            '\\', '*', '_', '`' -> append('\\').append(ch)
            else -> append(ch)
        }
    }
}

private fun runLength(source: String, index: Int, ch: Char): Int {
    var end = index
    while (end < source.length && source[end] == ch) end++
    return end - index
}

private fun findBacktickRun(source: String, from: Int, length: Int): Int {
    var i = from
    while (i < source.length) {
        if (source[i] == '`') {
            val run = runLength(source, i, '`')
            if (run == length) return i
            i += run
        } else {
            i++
        }
    }
    return -1
}

private fun renderInlineCode(content: String): String {
    val longest = Regex("`+").findAll(content).maxOfOrNull { it.value.length } ?: 0
    val fence = "`".repeat(longest + 1)
    val pad = content.startsWith('`') || content.endsWith('`') ||
        content.startsWith(' ') || content.endsWith(' ')
    val inner = if (pad) " $content " else content
    return "$fence$inner$fence"
}

/**
 * 行内 canonical：粗体 `**x**`、斜体 `_x_`、粗斜 `***x***`、行内码按最长反引号+1，
 * 普通文本转义 `\ * _ \``；未闭合标记按字面文本；不支持的标记（~ [ ] < 等）不改写。
 */
fun canonicalInline(source: String): String {
    val sb = StringBuilder()
    var i = 0
    while (i < source.length) {
        val ch = source[i]
        if (ch == '\\' && i + 1 < source.length) {
            val next = source[i + 1]
            // Markdown 反斜杠转义：标点被转义为字面量；字母/空白前的反斜杠按字面保留。
            if (next == '\\' || (!next.isLetterOrDigit() && !next.isWhitespace())) {
                sb.append(escapeInlinePlain(next.toString()))
                i += 2
                continue
            }
        }
        if (ch == '`') {
            val run = runLength(source, i, '`')
            val close = findBacktickRun(source, i + run, run)
            if (close >= 0) {
                sb.append(renderInlineCode(source.substring(i + run, close)))
                i = close + run
                continue
            }
            repeat(run) { sb.append("\\`") }
            i += run
            continue
        }
        val triple = when {
            source.startsWith("***", i) -> "***"
            source.startsWith("___", i) -> "___"
            else -> null
        }
        if (triple != null) {
            val close = source.indexOf(triple, i + 3)
            if (close > i + 3) {
                // 粗斜唯一 token = 粗体包斜体（V11 裁定）。
                sb.append("**_").append(canonicalInline(source.substring(i + 3, close))).append("_**")
                i = close + 3
                continue
            }
        }
        val double = when {
            source.startsWith("**", i) -> "**"
            source.startsWith("__", i) -> "__"
            else -> null
        }
        if (double != null) {
            val close = source.indexOf(double, i + 2)
            if (close > i + 2) {
                sb.append("**").append(canonicalInline(source.substring(i + 2, close))).append("**")
                i = close + 2
                continue
            }
        }
        if (ch == '*' || ch == '_') {
            val close = source.indexOf(ch, i + 1)
            if (close > i + 1) {
                sb.append('_').append(canonicalInline(source.substring(i + 1, close))).append('_')
                i = close + 1
                continue
            }
        }
        sb.append(escapeInlinePlain(ch.toString()))
        i++
    }
    return sb.toString()
}

// ---------------------------------------------------------------------------
// 表格
// ---------------------------------------------------------------------------

private fun hasUnescapedPipe(line: String): Boolean {
    var i = 0
    while (i < line.length) {
        if (line[i] == '\\') {
            i += 2
            continue
        }
        if (line[i] == '|') return true
        i++
    }
    return false
}

private fun isEscapedAt(text: String, index: Int): Boolean {
    var count = 0
    var i = index - 1
    while (i >= 0 && text[i] == '\\') {
        count++
        i--
    }
    return count % 2 == 1
}

fun memoIsTableRow(line: String): Boolean {
    val trimmed = line.trim()
    return trimmed.isNotEmpty() && hasUnescapedPipe(trimmed)
}

fun memoIsTableSeparator(line: String): Boolean {
    if (!memoIsTableRow(line)) return false
    val cells = memoSplitTableRow(line)
    return cells.isNotEmpty() && cells.all { TABLE_SEPARATOR_CELL.matches(it.trim()) }
}

/** 按未转义的 `|` 切分表格行（外框竖线可选），并还原 `\|` / `\\`。 */
fun memoSplitTableRow(line: String): List<String> {
    var trimmed = line.trim()
    if (trimmed.startsWith("|")) trimmed = trimmed.substring(1)
    if (trimmed.endsWith("|") && !isEscapedAt(trimmed, trimmed.length - 1)) {
        trimmed = trimmed.dropLast(1)
    }
    val cells = mutableListOf<String>()
    val current = StringBuilder()
    var escaped = false
    trimmed.forEach { ch ->
        when {
            escaped -> {
                // 只还原 \| 和 \\；其余（如 Windows 路径的 \t）按字面保留反斜杠。
                if (ch != '|' && ch != '\\') current.append('\\')
                current.append(ch)
                escaped = false
            }

            ch == '\\' -> escaped = true
            ch == '|' -> {
                cells += current.toString().trim()
                current.clear()
            }

            else -> current.append(ch)
        }
    }
    if (escaped) current.append('\\')
    cells += current.toString().trim()
    return cells
}

private fun escapeTableCell(cell: String): String =
    // 反斜杠要一起转义：解析端把 \x 当转义，只转义 | 会让单元格末尾的 \ 吃掉分隔符。
    cell.replace("\\", "\\\\").replace("|", "\\|").replace("\n", " ")

/** 标准 GFM 表格：表头、分隔行、数据行；列宽取表头/分隔/数据最大值，总有首尾竖线。 */
fun memoTableMarkdown(header: List<String>, rows: List<List<String>>): String {
    val width = (listOf(header.size) + rows.map { it.size }).maxOrNull()?.coerceAtLeast(1) ?: 1
    fun normalize(cells: List<String>): List<String> =
        (0 until width).map { cells.getOrElse(it) { "" } }
    val sb = StringBuilder()
    sb.append('|').append(normalize(header).joinToString("|") { " ${escapeTableCell(it)} " }).append("|\n")
    sb.append('|').append((0 until width).joinToString("|") { " --- " }).append("|\n")
    rows.forEach { row ->
        sb.append('|').append(normalize(row).joinToString("|") { " ${escapeTableCell(it)} " }).append('|')
        sb.append('\n')
    }
    return sb.toString().trimEnd('\n')
}

// ---------------------------------------------------------------------------
// 行内 WYSIWYG：隐藏 ** * _ ` 标记并样式化，附带 offset 映射
// ---------------------------------------------------------------------------

data class MemoInline(val text: AnnotatedString, val mapping: OffsetMapping)

class MemoOffsetMapping(
    private val originalToTransformedArray: IntArray,
    private val transformedToOriginalArray: IntArray
) : OffsetMapping {
    override fun originalToTransformed(offset: Int): Int =
        originalToTransformedArray[offset.coerceIn(0, originalToTransformedArray.lastIndex)]

    override fun transformedToOriginal(offset: Int): Int =
        transformedToOriginalArray[offset.coerceIn(0, transformedToOriginalArray.lastIndex)]
}

private data class InlineMarker(val open: String, val close: String, val style: SpanStyle)

private fun markerAt(source: String, index: Int): InlineMarker? = when {
    source.startsWith("**", index) ->
        InlineMarker("**", "**", SpanStyle(fontWeight = FontWeight.Bold))

    source[index] == '`' -> {
        val run = runLength(source, index, '`')
        InlineMarker("`".repeat(run), "`".repeat(run), SpanStyle(fontFamily = FontFamily.Monospace))
    }

    source[index] == '*' -> InlineMarker("*", "*", SpanStyle(fontStyle = FontStyle.Italic))
    source[index] == '_' -> InlineMarker("_", "_", SpanStyle(fontStyle = FontStyle.Italic))
    else -> null
}

/**
 * 把一段 Markdown 行内文本转成可见文本：
 * `**b**` → b（加粗）、`*i*`/`_i_` → i（斜体）、`` `c` `` → c（等宽）、`\*` → *。
 * 标记本身不显示；offset 映射保证光标/选区仍落在原始 Markdown 上。
 */
fun memoInline(source: String): MemoInline {
    val visible = StringBuilder()
    val spans = mutableListOf<Triple<Int, Int, SpanStyle>>()
    val originalToVisible = IntArray(source.length + 1)
    val visibleToOriginal = IntArray(source.length + 1) { -1 }

    fun setBoundary(visibleIndex: Int, originalIndex: Int) {
        if (visibleIndex in visibleToOriginal.indices && visibleToOriginal[visibleIndex] < 0) {
            visibleToOriginal[visibleIndex] = originalIndex
        }
    }

    var i = 0
    while (i < source.length) {
        originalToVisible[i] = visible.length
        // 反斜杠转义：显示被转义的字符本身。
        if (source[i] == '\\' && i + 1 < source.length && source[i + 1] in "\\*_`") {
            originalToVisible[i] = visible.length
            setBoundary(visible.length, i)
            visible.append(source[i + 1])
            i += 2
            originalToVisible[i - 1] = visible.length - 1
            originalToVisible[i] = visible.length
            setBoundary(visible.length, i)
            continue
        }
        val marker = markerAt(source, i)
        if (marker != null) {
            val contentStart = i + marker.open.length
            val close = source.indexOf(marker.close, contentStart)
            if (close > contentStart) {
                // 开标记隐藏
                for (k in i until contentStart) originalToVisible[k] = visible.length
                val visibleStart = visible.length
                for (j in contentStart until close) {
                    originalToVisible[j] = visible.length
                    setBoundary(visible.length, j)
                    visible.append(source[j])
                }
                // 关标记隐藏；边界优先映射到关标记之前（继续输入仍是该样式）
                for (k in close until close + marker.close.length) {
                    originalToVisible[k] = visible.length
                }
                setBoundary(visible.length, close)
                if (visible.length > visibleStart) {
                    spans += Triple(visibleStart, visible.length, marker.style)
                }
                i = close + marker.close.length
                continue
            }
        }
        setBoundary(visible.length, i)
        visible.append(source[i])
        i++
        originalToVisible[i] = visible.length
    }
    originalToVisible[source.length] = visible.length
    visibleToOriginal[visible.length] = source.length

    // 补齐映射空洞（隐藏标记之间的边界），保证单调可用。
    for (index in visibleToOriginal.indices) {
        if (visibleToOriginal[index] < 0) {
            visibleToOriginal[index] = visibleToOriginal.getOrElse(index - 1) { 0 }
                .coerceAtLeast(0)
        }
    }

    val annotated = buildAnnotatedString {
        append(visible.toString())
        spans.forEach { (start, end, style) -> addStyle(style, start, end) }
    }
    return MemoInline(
        annotated,
        MemoOffsetMapping(originalToVisible, visibleToOriginal.copyOf(visible.length + 1))
    )
}

val MemoInlineVisualTransformation = VisualTransformation { text ->
    val inline = memoInline(text.text)
    TransformedText(inline.text, inline.mapping)
}

/** 去掉行内标记的纯文本。 */
fun stripInlineMarkdown(text: String): String = memoInline(text).text.text

// ---------------------------------------------------------------------------
// 卡片预览
// ---------------------------------------------------------------------------

/** 粘贴内容是否像「块级 Markdown」：多行且含标题/列表/引用/代码围栏/表格/分隔线。 */
fun memoIsBlockMarkdown(text: String): Boolean {
    val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    if (lines.size < 2) return false
    return lines.indices.any { index ->
        val line = lines[index]
        val trimmed = line.trim()
        trimmed.startsWith("```") || trimmed.startsWith("~~~") ||
            HEADING.matches(line) ||
            DIVIDER.matches(line) ||
            BULLET.matches(line) ||
            ORDERED.matches(line) ||
            QUOTE.matches(line) ||
            (memoIsTableRow(line) && index + 1 < lines.size && memoIsTableSeparator(lines[index + 1]))
    }
}

/**
 * Enter 拆分块时清理落在成对标记中间的切分点：
 * `` `代码` `` 在占位文字两侧回车，不应留下两个孤立的反引号。
 */
fun memoCleanSplitMarkers(before: String, after: String): Pair<String, String> {
    listOf("**" to "**", "`" to "`", "*" to "*", "_" to "_").forEach { (open, close) ->
        if (before.endsWith(open) && after.startsWith(close)) {
            val opens = Regex(Regex.escape(open)).findAll(before).count()
            if (opens % 2 == 1) {
                return before.dropLast(open.length) to after.drop(close.length)
            }
        }
    }
    return before to after
}

/**
 * 备忘卡片用的纯文本预览：只留可读文字，不显示 Markdown 格式符号。
 *
 * - 标题/段落/列表/引用：去掉块前缀（#、-、1.、>）和行内标记（** * _ `）；
 * - 代码块：只留代码内容（去掉围栏和语言名），保留换行；
 * - 分隔线：直接省略；
 * - 表格：整块只占一行 `[表格]`，不展示列名/单元格/竖线。
 *
 * 行与行用 `\n` 连接，空文档或全空块返回空串（卡片自己显示「（空）」）。
 */
fun memoPlainPreview(markdown: String): String {
    val lines = mutableListOf<String>()
    parseMemoBlocks(markdown).forEach { block ->
        when (block) {
            is MemoBlock.Paragraph -> lines += stripInlineMarkdown(block.text)
            is MemoBlock.Heading -> lines += stripInlineMarkdown(block.text)
            is MemoBlock.Bullet -> lines += stripInlineMarkdown(block.text)
            is MemoBlock.Ordered -> lines += stripInlineMarkdown(block.text)
            is MemoBlock.Quote -> lines += stripInlineMarkdown(block.text)
            is MemoBlock.Code -> lines += block.text
            is MemoBlock.Divider -> Unit
            is MemoBlock.Table -> lines += "[表格]"
        }
    }
    return lines.joinToString("\n").trim()
}
