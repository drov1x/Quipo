package app.quipo.domain.markdown

/**
 * 粘贴 Markdown 的纯逻辑。
 *
 * 只有剪贴板文本看起来像 Markdown 时才调用；普通文本仍走输入框自己的插入逻辑。
 * 这样用户在编辑器里手动输入 `#`、`**` 不会被自动吃掉，只有粘贴会转换。
 */

/** 粘贴结果：新文档、聚焦块、块内光标、是否真的做了 Markdown 转换。 */
data class MemoPasteResult(
    val blocks: List<MemoBlock>,
    val focusIndex: Int,
    val cursor: Int,
    val converted: Boolean
)

/**
 * 剪贴板文本是否值得按 Markdown 解析。
 *
 * 单行纯文本返回 false；`## 标题`、列表、引用、代码块、表格、闭合的行内标记返回 true；
 * 未闭合标记（如 `**未闭合`）按普通文本处理，返回 false。
 */
fun looksLikeMemoMarkdown(text: String): Boolean {
    if (text.isEmpty()) return false
    val blocks = parseMemoMarkdown(text)
    if (blocks.isEmpty()) return false
    if (blocks.size > 1) return true
    val block = blocks.single()
    if (block.kind != MemoBlockKind.PARAGRAPH) return true
    if (block.spans.isNotEmpty()) return true
    // 空行分段是块级结构；普通的多行纯文本仍按普通粘贴。
    return text.contains("\n\n")
}

/**
 * 在 [index] 块的 `[start, end)` 处粘贴 [pastedText]。
 *
 * - 单行且解析为普通段落（只有行内样式）→ 替换选区，保留前后文本；
 * - 块级 Markdown → 在光标处拆开当前块，插入解析出的块；
 * - 表格/分隔线块上粘贴 → 插到它后面。
 */
fun pasteMemoMarkdown(
    blocks: List<MemoBlock>,
    index: Int,
    start: Int,
    end: Int,
    pastedText: String
): MemoPasteResult {
    if (index !in blocks.indices || pastedText.isEmpty()) {
        return MemoPasteResult(blocks, index.coerceIn(0, blocks.lastIndex.coerceAtLeast(0)), 0, false)
    }
    val parsed = parseMemoMarkdown(pastedText)
    if (parsed.isEmpty()) {
        return MemoPasteResult(blocks, index, start, false)
    }

    val block = blocks[index]
    val s = minOf(start, end).coerceIn(0, block.text.length)
    val e = maxOf(start, end).coerceIn(0, block.text.length)
    val inlineOnly = parsed.size == 1 &&
        parsed[0].kind == MemoBlockKind.PARAGRAPH &&
        !pastedText.contains('\n')

    // 表格/分隔线没有可编辑文本：插到后面。
    if (block.kind == MemoBlockKind.TABLE || block.kind == MemoBlockKind.DIVIDER) {
        val next = blocks.toMutableList()
        next.addAll(index + 1, parsed)
        val (focus, cursor) = focusAfterPaste(next, index + 1, index + parsed.size)
        return MemoPasteResult(renumberOrderedRuns(next), focus, cursor, true)
    }

    // 代码块里粘贴保持代码原文，不做块转换（由 UI 决定是否调用；这里兜底按行内处理）。
    if (block.kind == MemoBlockKind.CODE) {
        val inserted = parsed.joinToString("\n") { it.text }
        val diff = MemoTextDiff(s, e - s, inserted.length)
        val spans = applyTextDiffToSpans(
            block.text.length, block.spans, diff, emptySet()
        )
        val newText = block.text.substring(0, s) + inserted + block.text.substring(e)
        val next = blocks.toMutableList().also {
            it[index] = block.copy(text = newText, spans = spans)
        }
        return MemoPasteResult(next, index, s + inserted.length, true)
    }

    if (inlineOnly) {
        val insertedBlock = parsed[0]
        val newText = block.text.substring(0, s) + insertedBlock.text + block.text.substring(e)
        val diff = MemoTextDiff(s, e - s, insertedBlock.text.length)
        val base = applyTextDiffToSpans(
            block.text.length, block.spans, diff, emptySet()
        )
        val shifted = insertedBlock.spans.map {
            it.copy(start = it.start + s, end = it.end + s)
        }
        val spans = normalizeInlineSpans(newText.length, base + shifted)
        val next = blocks.toMutableList().also {
            it[index] = block.copy(text = newText, spans = spans)
        }
        return MemoPasteResult(next, index, s + insertedBlock.text.length, true)
    }

    // 块级粘贴：当前块在光标处拆成前后两块。
    val headText = block.text.substring(0, s)
    val tailText = block.text.substring(e)
    val headSpans = sliceInlineSpans(block.spans, 0, s)
    val tailSpans = sliceInlineSpans(block.spans, e, block.text.length)

    val headKind = block.kind
    val tailKind = when (block.kind) {
        MemoBlockKind.HEADING1, MemoBlockKind.HEADING2, MemoBlockKind.HEADING3,
        MemoBlockKind.QUOTE -> MemoBlockKind.PARAGRAPH

        MemoBlockKind.BULLET -> MemoBlockKind.BULLET
        MemoBlockKind.ORDERED -> MemoBlockKind.ORDERED
        else -> MemoBlockKind.PARAGRAPH
    }

    val assembled = ArrayList<MemoBlock>()
    if (headText.isNotEmpty()) {
        assembled += block.copy(text = headText, spans = headSpans)
    }
    val pastedStart = assembled.size
    assembled += parsed
    val pastedEnd = assembled.size
    if (tailText.isNotEmpty()) {
        assembled += MemoBlock(
            kind = tailKind,
            text = tailText,
            spans = tailSpans,
            number = if (tailKind == MemoBlockKind.ORDERED) block.number + 1 else 1
        )
    }

    val next = blocks.toMutableList()
    next.removeAt(index)
    next.addAll(index, assembled)
    val (focus, cursor) = focusAfterPaste(next, index + pastedStart, index + pastedEnd - 1)
    return MemoPasteResult(renumberOrderedRuns(next), focus, cursor, true)
}

/**
 * 粘贴后给一个可聚焦位置：优先最后一个有文本光标的粘贴块；
 * 若粘贴内容以表格/分隔线结尾，则在其后补一个空段落并聚焦。
 */
private fun focusAfterPaste(
    blocks: MutableList<MemoBlock>,
    pastedStart: Int,
    pastedEnd: Int
): Pair<Int, Int> {
    val last = pastedEnd.coerceIn(0, blocks.lastIndex)
    if (blocks[last].kind == MemoBlockKind.TABLE || blocks[last].kind == MemoBlockKind.DIVIDER) {
        // 粘贴内容以不可编辑块结尾：有后文就聚焦后文，否则补一个空段落。
        if (last + 1 <= blocks.lastIndex) return (last + 1) to 0
        blocks.add(MemoBlock(MemoBlockKind.PARAGRAPH))
        return blocks.lastIndex to 0
    }
    return last to blocks[last].text.length
}
