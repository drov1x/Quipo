package app.quipo.domain.markdown

/**
 * 块编辑器的纯逻辑：回车拆块、块首退格合并/降级、块格式切换、有序列表重编号。
 *
 * UI 只负责把光标/选区喂进来，并按 [MemoEditResult] 恢复焦点。这样可以单测
 * 「回车/退格/列表编号」这些最容易出边界 bug 的行为，不依赖 Compose。
 */

/** 编辑操作后的文档、应聚焦的块下标、块内光标位置。 */
data class MemoEditResult(
    val blocks: List<MemoBlock>,
    val focusIndex: Int,
    val cursor: Int
)

/** 空文档至少保留一个可输入的段落。 */
fun normalizeMemoBlocks(blocks: List<MemoBlock>): List<MemoBlock> =
    if (blocks.isEmpty()) listOf(MemoBlock(MemoBlockKind.PARAGRAPH)) else blocks

/**
 * 回车：在 [offset] 处拆块。
 *
 * - 段落/标题/引用：标题与引用拆出的新块是普通段落；段落拆成两个段落；
 * - 列表：新块仍是同类列表项，有序列表自动编号；
 * - 空列表项/空标题/空引用：回车直接变回普通段落（“退出列表”）；
 * - 代码块：只插入换行，不拆块。
 */
fun splitMemoBlock(blocks: List<MemoBlock>, index: Int, offset: Int): MemoEditResult {
    if (index !in blocks.indices) return MemoEditResult(blocks, 0, 0)
    val block = blocks[index]
    val at = offset.coerceIn(0, block.text.length)

    if (block.kind == MemoBlockKind.TABLE) {
        val next = blocks.toMutableList().also {
            it.add(index + 1, MemoBlock(MemoBlockKind.PARAGRAPH))
        }
        return MemoEditResult(next, index + 1, 0)
    }

    if (block.kind == MemoBlockKind.CODE) {
        val newText = block.text.substring(0, at) + "\n" + block.text.substring(at)
        val diff = MemoTextDiff(at, 0, 1)
        val newSpans = applyTextDiffToSpans(
            block.text.length, block.spans, diff, marksAtCursor(block.spans, at, block.text.length)
        )
        val next = blocks.toMutableList().also {
            it[index] = block.copy(text = newText, spans = newSpans)
        }
        return MemoEditResult(next, index, at + 1)
    }

    // 空列表项 / 空标题 / 空引用：回车退出成普通段落。
    if (block.text.isEmpty() && (
        block.isList || block.kind == MemoBlockKind.QUOTE || block.isHeading
        )
    ) {
        val next = blocks.toMutableList().also {
            it[index] = block.copy(kind = MemoBlockKind.PARAGRAPH, number = 1)
        }
        return MemoEditResult(renumberOrderedRuns(next), index, 0)
    }

    if (block.kind == MemoBlockKind.DIVIDER) {
        val next = blocks.toMutableList().also {
            it.add(index + 1, MemoBlock(MemoBlockKind.PARAGRAPH))
        }
        return MemoEditResult(next, index + 1, 0)
    }

    val leftText = block.text.substring(0, at)
    val rightText = block.text.substring(at)
    val leftSpans = sliceInlineSpans(block.spans, 0, at)
    val rightSpans = sliceInlineSpans(block.spans, at, block.text.length)

    val newKind = when (block.kind) {
        MemoBlockKind.HEADING1, MemoBlockKind.HEADING2, MemoBlockKind.HEADING3,
        MemoBlockKind.QUOTE -> MemoBlockKind.PARAGRAPH

        MemoBlockKind.BULLET -> MemoBlockKind.BULLET
        MemoBlockKind.ORDERED -> MemoBlockKind.ORDERED
        else -> MemoBlockKind.PARAGRAPH
    }
    val newNumber = if (newKind == MemoBlockKind.ORDERED) block.number + 1 else 1
    // 标题/引用在行首回车：左边空标题没有意义，降成段落。
    val leftKind = if (leftText.isEmpty() &&
        (block.isHeading || block.kind == MemoBlockKind.QUOTE)
    ) MemoBlockKind.PARAGRAPH else block.kind

    val next = blocks.toMutableList()
    next[index] = block.copy(kind = leftKind, text = leftText, spans = leftSpans)
    next.add(
        index + 1,
        MemoBlock(kind = newKind, text = rightText, spans = rightSpans, number = newNumber)
    )
    return MemoEditResult(renumberOrderedRuns(next), index + 1, 0)
}

/**
 * 块首退格：
 * - 标题/引用/列表首退格先降级成普通段落；
 * - 空块则删除并合并到上一块（上一块是分隔线时一并删掉分隔线）；
 * - 普通段落块首退格与上一块合并，光标停在拼接处。
 */
fun backspaceMemoBlock(blocks: List<MemoBlock>, index: Int): MemoEditResult {
    if (index !in blocks.indices) return MemoEditResult(blocks, 0, 0)
    val block = blocks[index]

    // 代码块保持多行结构，块首退格不拆块（交给文本编辑器自己处理）。
    if (block.kind == MemoBlockKind.CODE) return MemoEditResult(blocks, index, 0)

    if (block.text.isNotEmpty() &&
        (block.isHeading || block.isList || block.kind == MemoBlockKind.QUOTE)
    ) {
        val next = blocks.toMutableList().also {
            it[index] = block.copy(kind = MemoBlockKind.PARAGRAPH, number = 1)
        }
        return MemoEditResult(renumberOrderedRuns(next), index, 0)
    }

    if (block.text.isNotEmpty()) {
        // 普通段落非空：不该走结构退格，返回原位由文本编辑处理。
        return MemoEditResult(blocks, index, 0)
    }

    if (index == 0) {
        val next = if (block.kind == MemoBlockKind.PARAGRAPH) blocks else {
            blocks.toMutableList().also {
                it[0] = block.copy(kind = MemoBlockKind.PARAGRAPH, number = 1)
            }
        }
        return MemoEditResult(next, 0, 0)
    }

    val prev = blocks[index - 1]
    if (prev.kind == MemoBlockKind.TABLE) {
        // 表格不可合并：块首退格删掉表格，当前块保留。
        val next = blocks.toMutableList().also { it.removeAt(index - 1) }
        return MemoEditResult(next, (index - 1).coerceIn(0, next.lastIndex), 0)
    }
    if (prev.kind == MemoBlockKind.DIVIDER) {
        // 分隔线 + 当前空块一起删掉，回到分隔线前一块的末尾。
        val next = blocks.toMutableList().also {
            it.removeAt(index)
            it.removeAt(index - 1)
        }
        if (next.isEmpty()) return MemoEditResult(
            listOf(MemoBlock(MemoBlockKind.PARAGRAPH)), 0, 0
        )
        val focus = (index - 2).coerceIn(0, next.lastIndex)
        return MemoEditResult(next, focus, next[focus].text.length)
    }

    val mergedText = prev.text + block.text
    val mergedSpans = concatInlineSpans(
        prev.text.length, prev.spans, block.text.length, block.spans
    )
    val next = blocks.toMutableList().also {
        it[index - 1] = prev.copy(text = mergedText, spans = mergedSpans)
        it.removeAt(index)
    }
    return MemoEditResult(renumberOrderedRuns(next), index - 1, prev.text.length)
}

/** 块尾 Delete：把下一块并进来（下一块是分隔线就删掉它）。 */
fun deleteForwardMemoBlock(blocks: List<MemoBlock>, index: Int): MemoEditResult {
    if (index !in blocks.indices || index == blocks.lastIndex) {
        return MemoEditResult(blocks, index.coerceIn(0, blocks.lastIndex.coerceAtLeast(0)), 0)
    }
    val block = blocks[index]
    if (block.kind == MemoBlockKind.DIVIDER) {
        val next = blocks.toMutableList().also { it.removeAt(index) }
        return MemoEditResult(next, index.coerceIn(0, next.lastIndex), 0)
    }
    val following = blocks[index + 1]
    if (following.kind == MemoBlockKind.TABLE) {
        val next = blocks.toMutableList().also { it.removeAt(index + 1) }
        return MemoEditResult(next, index, block.text.length)
    }
    if (following.kind == MemoBlockKind.DIVIDER) {
        val next = blocks.toMutableList().also { it.removeAt(index + 1) }
        return MemoEditResult(next, index, block.text.length)
    }
    val mergedText = block.text + following.text
    val mergedSpans = concatInlineSpans(
        block.text.length, block.spans, following.text.length, following.spans
    )
    val next = blocks.toMutableList().also {
        it[index] = block.copy(text = mergedText, spans = mergedSpans)
        it.removeAt(index + 1)
    }
    return MemoEditResult(renumberOrderedRuns(next), index, block.text.length)
}

/**
 * 工具栏块格式：点同一个类型取消回段落；标题互斥；列表/引用/代码直接切换。
 * 文本与行内样式保留。
 */
fun toggleMemoBlockKind(
    blocks: List<MemoBlock>,
    index: Int,
    kind: MemoBlockKind
): MemoEditResult {
    if (index !in blocks.indices) return MemoEditResult(blocks, 0, 0)
    val block = blocks[index]
    if (kind == MemoBlockKind.DIVIDER) {
        return insertMemoDivider(blocks, index)
    }
    val target = if (block.kind == kind) MemoBlockKind.PARAGRAPH else kind
    val number = when {
        target != MemoBlockKind.ORDERED -> 1
        block.kind == MemoBlockKind.ORDERED -> block.number
        else -> orderedNumberAfter(blocks, index)
    }
    val next = blocks.toMutableList().also {
        it[index] = block.copy(
            kind = target,
            number = number,
            table = if (target == MemoBlockKind.TABLE) block.table else null
        )
    }
    return MemoEditResult(renumberOrderedRuns(next), index, block.text.length)
}

/**
 * 分隔线：当前空块直接变成分隔线；有内容则在当前块后插入分隔线并给一个新段落聚焦。
 * 当前块已经是分隔线时，点按钮把它变回空段落。
 */
fun insertMemoDivider(blocks: List<MemoBlock>, index: Int): MemoEditResult {
    if (index !in blocks.indices) return MemoEditResult(blocks, 0, 0)
    val block = blocks[index]
    if (block.kind == MemoBlockKind.DIVIDER) {
        val next = blocks.toMutableList().also {
            it[index] = MemoBlock(MemoBlockKind.PARAGRAPH)
        }
        return MemoEditResult(next, index, 0)
    }
    if (block.text.isEmpty() &&
        block.kind != MemoBlockKind.TABLE &&
        block.kind != MemoBlockKind.CODE
    ) {
        val next = blocks.toMutableList().also {
            it[index] = block.copy(kind = MemoBlockKind.DIVIDER, spans = emptyList(), number = 1)
            if (index == it.lastIndex) it.add(MemoBlock(MemoBlockKind.PARAGRAPH))
        }
        return MemoEditResult(next, (index + 1).coerceAtMost(next.lastIndex), 0)
    }
    val next = blocks.toMutableList().also {
        it.add(index + 1, MemoBlock(MemoBlockKind.DIVIDER))
        it.add(index + 2, MemoBlock(MemoBlockKind.PARAGRAPH))
    }
    return MemoEditResult(next, index + 2, 0)
}

/** 有序列表自动编号：每段连续 ORDERED 从 1 开始（编辑后 canonical 且可预期）。 */
fun renumberOrderedRuns(blocks: List<MemoBlock>): List<MemoBlock> {
    var number = 1
    var inRun = false
    return blocks.map { block ->
        if (block.kind == MemoBlockKind.ORDERED) {
            if (!inRun) {
                inRun = true
                number = 1
            }
            block.copy(number = number++)
        } else {
            inRun = false
            block
        }
    }
}

private fun orderedNumberAfter(blocks: List<MemoBlock>, index: Int): Int {
    val prev = blocks.getOrNull(index - 1)
    return if (prev?.kind == MemoBlockKind.ORDERED) prev.number + 1 else 1
}
