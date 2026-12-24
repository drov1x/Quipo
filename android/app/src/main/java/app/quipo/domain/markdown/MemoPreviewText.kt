package app.quipo.domain.markdown

/**
 * 备忘卡片预览的纯文本摘要。
 *
 * 规则：
 * - 只取每个块的可见文字（[MemoBlock.text] 里已经没有 `#`、`>`、列表符号、`**`、反引号等标记），
 *   忽略所有行内样式，标题/列表/引用/代码块一视同仁；
 * - 表格整块替换成 `[表格]` 占位（不拼接单元格）；
 * - 分隔线不显示；
 * - 空白（含换行）压成单个空格，块与块之间用空格拼成一个普通文本串。
 */
fun memoPreviewText(blocks: List<MemoBlock>): String =
    blocks.mapNotNull { block ->
        when (block.kind) {
            MemoBlockKind.TABLE -> "[表格]"
            MemoBlockKind.DIVIDER -> null
            else -> block.text.replace(WHITESPACE, " ").trim().ifEmpty { null }
        }
    }.joinToString(" ")

private val WHITESPACE = Regex("\\s+")
