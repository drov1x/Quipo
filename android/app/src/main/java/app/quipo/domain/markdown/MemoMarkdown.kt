package app.quipo.domain.markdown

/**
 * 备忘录的轻量 Markdown 模型、解析与序列化。
 *
 * 设计目标：
 * - **纯数据 + 纯函数**：不依赖 Compose / Android，编辑器和卡片预览共用，方便单测；
 * - `Memo.text` 仍存 Markdown 源码，旧纯文本本身就是合法 Markdown；
 * - 编辑器里的块是「已剥掉标记」的可见文本 + 行内样式区间，用户永远看不到 `#`、`**` 等源码；
 * - 不认识的语法不丢原文：按普通段落文本保留。
 */

/** 编辑器/预览支持的块类型。标题保留 H1~H6 级别。 */
enum class MemoBlockKind {
    PARAGRAPH,
    HEADING1,
    HEADING2,
    HEADING3,
    HEADING4,
    HEADING5,
    HEADING6,
    BULLET,
    ORDERED,
    QUOTE,
    CODE,
    TABLE,
    DIVIDER
}

/** 行内样式。多个样式可以叠加在一个区间上。 */
enum class MemoInlineMark { BOLD, ITALIC, CODE }

/**
 * 一段带样式的可见文本区间，`[start, end)` 是字符下标。
 *
 * 一个块的 spans 始终是**有序、互不重叠**的（见 [normalizeInlineSpans]）；
 * 没有样式的区间不存 span，渲染时按普通文本处理。
 */
data class MemoInlineSpan(
    val start: Int,
    val end: Int,
    val marks: Set<MemoInlineMark>
)

/** 一个可见块。[text] 不含 Markdown 标记；[number] 只对有序列表有意义。 */
data class MemoBlock(
    val kind: MemoBlockKind,
    val text: String = "",
    val spans: List<MemoInlineSpan> = emptyList(),
    val number: Int = 1,
    /** 仅 [MemoBlockKind.CODE] 使用：围栏后的语言/信息串，原样保留。 */
    val language: String = "",
    /** 仅 [MemoBlockKind.TABLE] 使用；单元格是纯文本，不解析行内 Markdown。 */
    val table: MemoTable? = null
) {
    val isList: Boolean get() = kind == MemoBlockKind.BULLET || kind == MemoBlockKind.ORDERED
    val isHeading: Boolean
        get() = kind == MemoBlockKind.HEADING1 ||
            kind == MemoBlockKind.HEADING2 ||
            kind == MemoBlockKind.HEADING3 ||
            kind == MemoBlockKind.HEADING4 ||
            kind == MemoBlockKind.HEADING5 ||
            kind == MemoBlockKind.HEADING6
}

// ---------------------------------------------------------------------------
// 解析
// ---------------------------------------------------------------------------

/**
 * Markdown 源码 → 可见块。
 *
 * 支持：段落、H1~H6、无序/有序列表、引用、围栏代码块（保留语言）、分隔线；
 * 行内支持加粗、斜体、行内代码。其它语法（表格、图片、链接、任务列表……）原样作为段落文本。
 */
fun parseMemoMarkdown(source: String): List<MemoBlock> {
    if (source.isEmpty()) return emptyList()
    val lines = source.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val blocks = ArrayList<MemoBlock>()
    val paragraph = ArrayList<String>()
    var i = 0

    fun flushParagraph() {
        if (paragraph.isEmpty()) return
        val parsed = parseMemoInlineParsed(paragraph.joinToString("\n"))
        paragraph.clear()
        blocks += MemoBlock(
            kind = MemoBlockKind.PARAGRAPH,
            text = parsed.text,
            spans = parsed.spans
        )
    }

    while (i < lines.size) {
        val raw = lines[i]
        val trimmedEnd = raw.trimEnd()
        val start = trimmedEnd.trimStart()
        val indent = trimmedEnd.length - start.length

        // 围栏代码块：``` / ~~~，开围栏长度至少 3，闭围栏同字符且不短于开围栏。
        val fence = fenceAt(start)
        if (fence != null && indent <= 3) {
            flushParagraph()
            val code = ArrayList<String>()
            val language = start.dropWhile { it == fence.first }.trim()
            i++
            while (i < lines.size) {
                val closingIndent = lines[i].length - lines[i].trimStart().length
                val closing = lines[i].trimStart()
                val closeFence = fenceAt(closing)
                if (closingIndent <= 3 && closeFence != null &&
                    closeFence.first == fence.first &&
                    closeFence.second >= fence.second
                ) {
                    i++
                    break
                }
                code += lines[i]
                i++
            }
            blocks += MemoBlock(MemoBlockKind.CODE, text = code.joinToString("\n"), language = language)
            continue
        }

        if (trimmedEnd.isBlank()) {
            flushParagraph()
            i++
            continue
        }

        // 分隔线要在列表之前判断：`- - -` 也符合分隔线。
        if (isDivider(start)) {
            flushParagraph()
            blocks += MemoBlock(MemoBlockKind.DIVIDER)
            i++
            continue
        }

        val heading = headingLevel(start)
        if (heading > 0 && indent <= 3) {
            flushParagraph()
            val content = start.drop(heading).trimStart()
            val kind = when (heading) {
                1 -> MemoBlockKind.HEADING1
                2 -> MemoBlockKind.HEADING2
                3 -> MemoBlockKind.HEADING3
                4 -> MemoBlockKind.HEADING4
                5 -> MemoBlockKind.HEADING5
                else -> MemoBlockKind.HEADING6
            }
            val parsed = parseMemoInlineParsed(content)
            blocks += MemoBlock(kind, parsed.text, parsed.spans)
            i++
            continue
        }

        if (start.startsWith(">")) {
            flushParagraph()
            val content = start.drop(1).let { if (it.startsWith(" ")) it.drop(1) else it }
            val parsed = parseMemoInlineParsed(content)
            blocks += MemoBlock(MemoBlockKind.QUOTE, parsed.text, parsed.spans)
            i++
            continue
        }

        val bullet = BULLET_LINE.matchEntire(start)
        if (bullet != null && indent <= 3) {
            flushParagraph()
            val content = bullet.groupValues[1]
            val parsed = parseMemoInlineParsed(content)
            blocks += MemoBlock(MemoBlockKind.BULLET, parsed.text, parsed.spans)
            i++
            continue
        }

        val ordered = ORDERED_LINE.matchEntire(start)
        if (ordered != null && indent <= 3) {
            flushParagraph()
            val number = ordered.groupValues[1].toIntOrNull()?.coerceAtLeast(1) ?: 1
            val content = ordered.groupValues[2]
            val parsed = parseMemoInlineParsed(content)
            blocks += MemoBlock(
                kind = MemoBlockKind.ORDERED,
                text = parsed.text,
                spans = parsed.spans,
                number = number
            )
            i++
            continue
        }

        // GFM 表格：当前行含 |，且下一行是分隔行。要在普通段落之前判断。
        val table = parseMemoTableAt(lines, i)
        if (table != null) {
            flushParagraph()
            blocks += MemoBlock(MemoBlockKind.TABLE, table = table.first)
            i = table.second
            continue
        }

        // 普通段落（未知语法也走这里，原文保留）。
        paragraph += trimmedEnd
        i++
    }
    flushParagraph()
    return blocks
}

private val BULLET_LINE = Regex("^[-*+][ \\t]+(.*)$")
private val ORDERED_LINE = Regex("^(\\d{1,9})[.)][ \\t]+(.*)$")
private val DIVIDER_LINE = Regex("^([-*_])(?:[ \\t]*\\1){2,}[ \\t]*$")

private fun isDivider(line: String): Boolean = DIVIDER_LINE.matches(line)

/** 返回 (围栏字符, 围栏长度)，不是围栏返回 null。 */
private fun fenceAt(line: String): Pair<Char, Int>? {
    val ch = line.firstOrNull() ?: return null
    if (ch != '`' && ch != '~') return null
    val run = line.takeWhile { it == ch }.length
    if (run < 3) return null
    return ch to run
}

private fun headingLevel(line: String): Int {
    val hashes = line.takeWhile { it == '#' }.length
    if (hashes !in 1..6) return 0
    // `#hashtag` 不是标题；`#` 单独一行是空标题。
    if (line.length > hashes && line[hashes] != ' ' && line[hashes] != '\t') return 0
    return hashes
}

// ---------------------------------------------------------------------------
// 行内解析
// ---------------------------------------------------------------------------

private data class RawInline(val text: String, val marks: Set<MemoInlineMark>)

/**
 * 解析行内标记，返回规范化后的样式区间。
 *
 * 支持嵌套（如 `**粗体里有 *斜体***`）、`**` / `__` 加粗、`*` / `_` 斜体、
 * 任意长度的反引号行内代码；未闭合的标记按普通文本保留。
 */
fun parseMemoInline(text: String): List<MemoInlineSpan> = parseMemoInlineParsed(text).spans

/** 行内解析结果：去掉标记后的可见文本 + 样式区间。 */
data class MemoInlineParsed(
    val text: String,
    val spans: List<MemoInlineSpan>
)

/**
 * 解析行内标记并返回**可见文本**（标记被吃掉，转义被还原）。
 *
 * 块的 `text` 一律用这个结果；绝不能保留 `**`、`#` 等源码标记，否则编辑器会把原文显示出来。
 */
fun parseMemoInlineParsed(text: String): MemoInlineParsed {
    if (text.isEmpty()) return MemoInlineParsed("", emptyList())
    val raw = ArrayList<RawInline>()
    parseInlineRange(text, 0, text.length, emptySet(), raw)
    val visible = raw.joinToString("") { it.text }
    val spans = ArrayList<MemoInlineSpan>()
    var offset = 0
    raw.forEach { segment ->
        if (segment.text.isNotEmpty()) {
            if (segment.marks.isNotEmpty()) {
                spans += MemoInlineSpan(offset, offset + segment.text.length, segment.marks)
            }
            offset += segment.text.length
        }
    }
    return MemoInlineParsed(visible, normalizeInlineSpans(visible.length, spans))
}

private fun parseInlineRange(
    text: String,
    from: Int,
    to: Int,
    base: Set<MemoInlineMark>,
    out: MutableList<RawInline>
) {
    var i = from
    val buffer = StringBuilder()

    fun flush() {
        if (buffer.isNotEmpty()) {
            out += RawInline(buffer.toString(), base)
            buffer.clear()
        }
    }

    fun literal(value: String) {
        buffer.append(value)
    }

    while (i < to) {
        // 反斜杠转义：只吞掉标点，避免把普通路径里的 \ 吃掉。
        if (text[i] == '\\' && i + 1 < to && text[i + 1] in ESCAPABLE) {
            literal(text[i + 1].toString())
            i += 2
            continue
        }

        // 行内代码优先级最高；支持任意长度的反引号围栏。
        if (text[i] == '`') {
            val run = runLength(text, i, to, '`')
            val close = findBacktickRun(text, i + run, to, run)
            if (close >= 0) {
                flush()
                var content = text.substring(i + run, close)
                // CommonMark：两侧各有一个空格且内容不是全空格时，去掉各一个空格（用于容纳首尾反引号）。
                if (content.length >= 2 && content.first() == ' ' && content.last() == ' ' &&
                    content.any { it != ' ' }
                ) {
                    content = content.substring(1, content.length - 1)
                }
                out += RawInline(content, base + MemoInlineMark.CODE)
                i = close + run
            } else {
                literal("`".repeat(run))
                i += run
            }
            continue
        }

        // *** / ___：加粗 + 斜体
        if (i + 2 < to && (text.startsWith("***", i) || text.startsWith("___", i))) {
            val token = text.substring(i, i + 3)
            val close = findToken(text, token, i + 3, to)
            if (close >= 0) {
                flush()
                parseInlineRange(
                    text, i + 3, close,
                    base + MemoInlineMark.BOLD + MemoInlineMark.ITALIC, out
                )
                i = close + 3
                continue
            }
        }

        // ** / __：加粗
        if (i + 1 < to && (text.startsWith("**", i) || text.startsWith("__", i))) {
            val token = text.substring(i, i + 2)
            val close = findToken(text, token, i + 2, to)
            if (close >= 0) {
                flush()
                parseInlineRange(text, i + 2, close, base + MemoInlineMark.BOLD, out)
                i = close + 2
                continue
            }
        }

        // * / _：斜体（跳过成对的 ** / __）
        if (text[i] == '*' || text[i] == '_') {
            val marker = text[i]
            val close = findSingleMarker(text, marker, i + 1, to)
            if (close >= 0) {
                flush()
                parseInlineRange(text, i + 1, close, base + MemoInlineMark.ITALIC, out)
                i = close + 1
                continue
            }
        }

        literal(text[i].toString())
        i++
    }
    flush()
}

private val ESCAPABLE: Set<Char> =
    setOf('\\', '`', '*', '_', '#', '>', '-', '+', '.', '!', '[', ']', '(', ')', '|', '~')

private fun runLength(text: String, from: Int, to: Int, ch: Char): Int {
    var i = from
    while (i < to && text[i] == ch) i++
    return i - from
}

/** 从 [from] 起找长度恰好为 [run] 的反引号串（前后不能再接反引号）。 */
private fun findBacktickRun(text: String, from: Int, to: Int, run: Int): Int {
    var i = from
    while (i < to) {
        if (text[i] != '`') {
            i++
            continue
        }
        val start = i
        val length = runLength(text, i, to, '`')
        if (length == run && (start == 0 || text[start - 1] != '`')) return start
        i += length
    }
    return -1
}

private fun findToken(text: String, token: String, from: Int, to: Int): Int {
    var i = from
    while (i + token.length <= to) {
        if (text[i] == '\\') {
            i += 2
            continue
        }
        if (text.startsWith(token, i)) return i
        i++
    }
    return -1
}

/** 找单个斜体标记：跳过连续的 `**` / `__`，也跳过转义。 */
private fun findSingleMarker(text: String, marker: Char, from: Int, to: Int): Int {
    var i = from
    while (i < to) {
        if (text[i] == '\\') {
            i += 2
            continue
        }
        if (text[i] == marker) {
            val prevSame = i > from && text[i - 1] == marker
            val nextSame = i + 1 < to && text[i + 1] == marker
            if (!prevSame && !nextSame) return i
            while (i < to && text[i] == marker) i++
            continue
        }
        i++
    }
    return -1
}

// ---------------------------------------------------------------------------
// 序列化
// ---------------------------------------------------------------------------

/**
 * 可见块 → canonical Markdown（契约 C）。
 *
 * - 连续同类列表项 / 连续引用行用单个 `\n`，其它块之间空行；
 * - 连续有序块从 1 重排（非有序块打断；块模型里没有空行）；
 * - 空段落/空标题/空列表项/空引用/无语言空代码块被省略。
 */
fun serializeMemoMarkdown(blocks: List<MemoBlock>): String {
    val rendered = ArrayList<Pair<MemoBlockKind, String>>()
    var ordered = 0
    blocks.forEach { block ->
        val source = if (block.kind == MemoBlockKind.ORDERED) {
            ordered += 1
            block.copy(number = ordered)
        } else {
            ordered = 0
            block
        }
        val text = serializeMemoBlock(source) ?: return@forEach
        if (text.isEmpty()) return@forEach
        rendered += block.kind to text
    }
    val sb = StringBuilder()
    var previous: MemoBlockKind? = null
    rendered.forEach { (kind, text) ->
        if (sb.isNotEmpty()) {
            val tight = when {
                kind == MemoBlockKind.BULLET && previous == MemoBlockKind.BULLET -> true
                kind == MemoBlockKind.ORDERED && previous == MemoBlockKind.ORDERED -> true
                kind == MemoBlockKind.QUOTE && previous == MemoBlockKind.QUOTE -> true
                else -> false
            }
            sb.append(if (tight) '\n' else "\n\n")
        }
        sb.append(text)
        previous = kind
    }
    return sb.toString()
}

/**
 * 规范 Markdown：解析后再序列化。
 *
 * 用来比较「内容是否真的变了」：旧备忘的源码里可能有多余空行或非规范写法，
 * 直接和原文比较会把「打开没改」误判成有修改。
 */
fun canonicalMemoMarkdown(source: String): String =
    // 只去掉外层换行；首行前导空格属于内容（V12：4 空格行是段落文本，不是列表）。
    serializeMemoMarkdown(parseMemoMarkdown(source)).trim('\n', '\r')

/**
 * 编辑器是否有未保存的修改：内容（canonical Markdown）或提醒时间与保存基线不同。
 *
 * 内容为空的新建备忘不算修改；提醒从 null 改成 null 不算。
 */
fun memoHasUnsavedChanges(
    currentMarkdown: String,
    baselineMarkdown: String,
    currentRemindAt: Long?,
    baselineRemindAt: Long?
): Boolean =
    currentMarkdown.trim() != baselineMarkdown.trim() || currentRemindAt != baselineRemindAt

private fun serializeMemoBlock(block: MemoBlock): String? = when (block.kind) {
    MemoBlockKind.PARAGRAPH -> {
        if (block.text.isEmpty()) null
        else escapeParagraphLineStarts(serializeMemoInline(block.text, block.spans))
    }

    MemoBlockKind.HEADING1 -> headingLine(1, block)
    MemoBlockKind.HEADING2 -> headingLine(2, block)
    MemoBlockKind.HEADING3 -> headingLine(3, block)
    MemoBlockKind.HEADING4 -> headingLine(4, block)
    MemoBlockKind.HEADING5 -> headingLine(5, block)
    MemoBlockKind.HEADING6 -> headingLine(6, block)

    MemoBlockKind.BULLET -> {
        if (block.text.isEmpty()) null
        else "- " + serializeMemoInline(block.text, block.spans)
    }

    MemoBlockKind.ORDERED -> {
        if (block.text.isEmpty()) null
        else "${block.number.coerceAtLeast(1)}. " + serializeMemoInline(block.text, block.spans)
    }

    MemoBlockKind.QUOTE -> {
        if (block.text.isEmpty()) {
            null
        } else {
            var offset = 0
            block.text.split('\n').joinToString("\n") { line ->
                val start = offset
                offset += line.length + 1
                val body = serializeMemoInlineForLine(block, line, start)
                if (body.isEmpty()) ">" else "> $body"
            }
        }
    }

    MemoBlockKind.CODE -> {
        if (block.text.isEmpty() && block.language.isBlank()) {
            null
        } else {
        val fenceLength = maxOf(3, longestBacktickLineRun(block.text) + 1)
        val fence = "`".repeat(fenceLength)
        val info = block.language.trim()
        "$fence$info\n${block.text}\n$fence"
        }
    }

    MemoBlockKind.DIVIDER -> "---"

    MemoBlockKind.TABLE -> block.table?.let(::serializeMemoTable)
}

private fun headingLine(level: Int, block: MemoBlock): String? {
    if (block.text.isEmpty()) return null
    // 标题只占一行；编辑器保证标题块不会有换行，这里兜底把换行变空格。
    val text = block.text.replace('\n', ' ')
    return "#".repeat(level) + " " + serializeMemoInline(text, block.spans)
}

/**
 * 引用里每一行单独序列化行内样式。
 *
 * 这里的简化是：按行切分 text 后，spans 用同一套区间映射；只在行边界切断 span。
 * 编辑器里引用通常只有一行，旧数据多行引用也能稳定读出。
 */
private fun serializeMemoInlineForLine(block: MemoBlock, line: String, start: Int): String {
    val end = start + line.length
    val local = block.spans.mapNotNull { span ->
        val s = maxOf(span.start, start)
        val e = minOf(span.end, end)
        if (s >= e) null else MemoInlineSpan(s - start, e - start, span.marks)
    }
    return serializeMemoInline(line, normalizeInlineSpans(line.length, local))
}

/**
 * 行内序列化：普通文本做转义，带样式的区间包上标记。
 *
 * 斜体统一用 `_`（普通文本里的 `_` 会被转义），避免 `**a***b*` 这种三连星号歧义。
 */
fun serializeMemoInline(text: String, spans: List<MemoInlineSpan>): String {
    val normalized = normalizeInlineSpans(text.length, spans)
    val sb = StringBuilder()
    var pos = 0
    normalized.forEach { span ->
        if (span.start > pos) sb.append(escapeInlineText(text.substring(pos, span.start)))
        appendStyled(sb, text.substring(span.start, span.end), span.marks)
        pos = span.end
    }
    if (pos < text.length) sb.append(escapeInlineText(text.substring(pos)))
    return sb.toString()
}

private fun appendStyled(sb: StringBuilder, content: String, marks: Set<MemoInlineMark>) {
    val bold = MemoInlineMark.BOLD in marks
    val italic = MemoInlineMark.ITALIC in marks
    val code = MemoInlineMark.CODE in marks
    if (bold) sb.append("**")
    if (italic) sb.append('_')
    if (code) appendCodeSpan(sb, content) else sb.append(escapeInlineText(content))
    if (italic) sb.append('_')
    if (bold) sb.append("**")
}

private fun appendCodeSpan(sb: StringBuilder, content: String) {
    val maxRun = longestRun(content, '`')
    val fence = "`".repeat(maxRun + 1)
    val pad = content.isNotEmpty() &&
        (content.first() == '`' || content.last() == '`' ||
            content.first() == ' ' || content.last() == ' ')
    sb.append(fence)
    if (pad) sb.append(' ')
    sb.append(content)
    if (pad) sb.append(' ')
    sb.append(fence)
}

private fun escapeInlineText(text: String): String {
    if (text.isEmpty()) return text
    val sb = StringBuilder(text.length)
    text.forEach { ch ->
        if (ch == '\\' || ch == '*' || ch == '_' || ch == '`') sb.append('\\')
        sb.append(ch)
    }
    return sb.toString()
}

/**
 * 段落每一行如果以块标记开头，就转义，避免保存后重新解析成标题/列表/引用/代码块。
 * 只在段落上做；列表/引用内容本身不会被当成块解析。
 */
private fun escapeParagraphLineStarts(text: String): String =
    text.split('\n').joinToString("\n") { line ->
        val leading = line.takeWhile { it == ' ' || it == '\t' }
        val body = line.drop(leading.length)
        if (body.isEmpty()) {
            line
        } else {
            val escaped = when {
                body.startsWith("```") || body.startsWith("~~~") -> "\\" + body
                headingLevel(body) > 0 -> "\\" + body
                body.startsWith(">") -> "\\" + body
                body.startsWith("- ") || body.startsWith("* ") || body.startsWith("+ ") ->
                    "\\" + body
                ORDERED_LINE.containsMatchIn(body) -> {
                    val match = ORDERED_LINE.find(body)!!
                    val markerEnd = match.groupValues[1].length
                    body.substring(0, markerEnd) + "\\" + body.substring(markerEnd)
                }
                isDivider(body) -> "\\" + body
                else -> body
            }
            leading + escaped
        }
    }

private fun longestRun(text: String, ch: Char): Int {
    var best = 0
    var run = 0
    text.forEach {
        if (it == ch) {
            run++
            if (run > best) best = run
        } else {
            run = 0
        }
    }
    return best
}

/** 代码块里以行首反引号开头的最大连续长度，用来选一个不会提前闭合的围栏。 */
private fun longestBacktickLineRun(text: String): Int {
    var best = 0
    text.split('\n').forEach { line ->
        val trimmed = line.trimStart()
        val run = trimmed.takeWhile { it == '`' }.length
        if (run > best) best = run
    }
    return best
}

// ---------------------------------------------------------------------------
// 公共区间工具（编辑器也会用）
// ---------------------------------------------------------------------------

/**
 * 把 spans 夹到 `[0, textLength]`、去掉空区间、合并重叠（重叠部分取样式并集）、
 * 合并相邻同样式区间。返回有序且互不重叠的区间。
 */
fun normalizeInlineSpans(textLength: Int, spans: List<MemoInlineSpan>): List<MemoInlineSpan> {
    if (textLength <= 0 || spans.isEmpty()) return emptyList()
    val clamped = spans.mapNotNull { span ->
        val start = span.start.coerceIn(0, textLength)
        val end = span.end.coerceIn(0, textLength)
        if (start >= end || span.marks.isEmpty()) null
        else MemoInlineSpan(start, end, span.marks)
    }
    if (clamped.isEmpty()) return emptyList()

    val boundaries = (clamped.flatMap { listOf(it.start, it.end) } + listOf(0, textLength))
        .distinct()
        .sorted()
    val result = ArrayList<MemoInlineSpan>()
    for (index in 0 until boundaries.lastIndex) {
        val start = boundaries[index]
        val end = boundaries[index + 1]
        if (start >= end) continue
        val marks = clamped
            .filter { it.start < end && it.end > start }
            .flatMap { it.marks }
            .toSet()
        if (marks.isEmpty()) continue
        val last = result.lastOrNull()
        if (last != null && last.end == start && last.marks == marks) {
            result[result.lastIndex] = last.copy(end = end)
        } else {
            result += MemoInlineSpan(start, end, marks)
        }
    }
    return result
}

/** 光标处「继续输入」应继承的样式：优先取光标前一个字符，行首取后一个字符。 */
fun marksAtCursor(spans: List<MemoInlineSpan>, cursor: Int, textLength: Int): Set<MemoInlineMark> {
    if (textLength <= 0 || spans.isEmpty()) return emptySet()
    val at = cursor.coerceIn(0, textLength)
    val probe = when {
        at > 0 -> at - 1
        at < textLength -> at
        else -> return emptySet()
    }
    return spans
        .filter { probe >= it.start && probe < it.end }
        .flatMap { it.marks }
        .toSet()
}

/** 选区 `[start, end)` 内每个字符都带的样式（交集）；空选区按光标样式。 */
fun commonMarksInRange(
    spans: List<MemoInlineSpan>,
    start: Int,
    end: Int,
    textLength: Int
): Set<MemoInlineMark> {
    val s = start.coerceIn(0, textLength)
    val e = end.coerceIn(0, textLength)
    if (s >= e) return marksAtCursor(spans, s, textLength)
    val normalized = normalizeInlineSpans(textLength, spans)
    if (normalized.isEmpty()) return emptySet()
    var common: Set<MemoInlineMark>? = null
    val boundaries = (listOf(s, e) + normalized.flatMap { listOf(it.start, it.end) })
        .filter { it in s..e }
        .distinct()
        .sorted()
    for (index in 0 until boundaries.lastIndex) {
        val start = boundaries[index]
        val end = boundaries[index + 1]
        if (start >= end) continue
        val marks = normalized
            .filter { it.start < end && it.end > start }
            .flatMap { it.marks }
            .toSet()
        common = if (common == null) marks else common.intersect(marks)
    }
    return common ?: emptySet()
}

/** 给区间加上/去掉一个行内样式；选区为空时原样返回（由编辑器处理连续输入态）。 */
fun toggleInlineMark(
    text: String,
    spans: List<MemoInlineSpan>,
    start: Int,
    end: Int,
    mark: MemoInlineMark
): List<MemoInlineSpan> {
    val s = minOf(start, end).coerceIn(0, text.length)
    val e = maxOf(start, end).coerceIn(0, text.length)
    if (s >= e) return normalizeInlineSpans(text.length, spans)
    val normalized = normalizeInlineSpans(text.length, spans)
    val hasEverywhere = commonMarksInRange(normalized, s, e, text.length).contains(mark)
    return if (!hasEverywhere) {
        normalizeInlineSpans(
            text.length,
            normalized + MemoInlineSpan(s, e, setOf(mark))
        )
    } else {
        removeMark(normalized, s, e, mark)
    }
}

private fun removeMark(
    spans: List<MemoInlineSpan>,
    start: Int,
    end: Int,
    mark: MemoInlineMark
): List<MemoInlineSpan> {
    val out = ArrayList<MemoInlineSpan>()
    spans.forEach { span ->
        if (span.end <= start || span.start >= end) {
            out += span
            return@forEach
        }
        if (span.start < start) out += span.copy(end = start)
        val overlapStart = maxOf(span.start, start)
        val overlapEnd = minOf(span.end, end)
        val reduced = span.marks - mark
        if (reduced.isNotEmpty() && overlapStart < overlapEnd) {
            out += MemoInlineSpan(overlapStart, overlapEnd, reduced)
        }
        if (span.end > end) out += span.copy(start = end)
    }
    return normalizeInlineSpans(spans.maxOfOrNull { it.end } ?: 0, out)
}

/** 文本编辑的差异：删掉 `[start, start+removed)`，插入 `inserted` 个字符。 */
data class MemoTextDiff(val start: Int, val removed: Int, val inserted: Int)

/** 用公共前后缀求最小差异；IME 组合态下也能安全映射样式。 */
fun memoTextDiff(old: String, new: String): MemoTextDiff {
    var prefix = 0
    val maxPrefix = minOf(old.length, new.length)
    while (prefix < maxPrefix && old[prefix] == new[prefix]) prefix++

    var suffix = 0
    val maxSuffix = minOf(old.length - prefix, new.length - prefix)
    while (suffix < maxSuffix &&
        old[old.length - 1 - suffix] == new[new.length - 1 - suffix]
    ) {
        suffix++
    }
    return MemoTextDiff(
        start = prefix,
        removed = old.length - prefix - suffix,
        inserted = new.length - prefix - suffix
    )
}

/**
 * 把一次文本替换映射到 spans：删除区间内的样式被裁掉，插入的文字继承 [insertedMarks]。
 */
fun applyTextDiffToSpans(
    textLength: Int,
    spans: List<MemoInlineSpan>,
    diff: MemoTextDiff,
    insertedMarks: Set<MemoInlineMark>
): List<MemoInlineSpan> {
    val start = diff.start.coerceIn(0, textLength)
    val removedEnd = (start + diff.removed).coerceIn(start, textLength)
    val delta = diff.inserted - (removedEnd - start)
    val out = ArrayList<MemoInlineSpan>()

    normalizeInlineSpans(textLength, spans).forEach { span ->
        // 完全在删除区间之前
        if (span.end <= start) {
            out += span
            return@forEach
        }
        // 完全在删除区间之后：整体平移
        if (span.start >= removedEnd) {
            out += span.copy(
                start = span.start + delta,
                end = span.end + delta
            )
            return@forEach
        }
        // 左侧剩余
        if (span.start < start) out += span.copy(end = start)
        // 右侧剩余
        if (span.end > removedEnd) {
            out += span.copy(
                start = removedEnd + delta,
                end = span.end + delta
            )
        }
    }

    if (diff.inserted > 0 && insertedMarks.isNotEmpty()) {
        out += MemoInlineSpan(start, start + diff.inserted, insertedMarks)
    }
    return normalizeInlineSpans(textLength + delta, out)
}

/** 截取 `[from, to)` 内的 spans，并平移到 0 起点。 */
fun sliceInlineSpans(spans: List<MemoInlineSpan>, from: Int, to: Int): List<MemoInlineSpan> {
    if (from >= to) return emptyList()
    return normalizeInlineSpans(
        to - from,
        spans.mapNotNull { span ->
            val s = maxOf(span.start, from)
            val e = minOf(span.end, to)
            if (s >= e) null else MemoInlineSpan(s - from, e - from, span.marks)
        }
    )
}

/** 拼接两个块的行内样式（右半部分整体右移 [leftLength]）。 */
fun concatInlineSpans(
    leftLength: Int,
    left: List<MemoInlineSpan>,
    rightLength: Int,
    right: List<MemoInlineSpan>
): List<MemoInlineSpan> = normalizeInlineSpans(
    leftLength + rightLength,
    left + right.map { it.copy(start = it.start + leftLength, end = it.end + leftLength) }
)
