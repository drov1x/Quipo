package app.quipo.core

// ---------------------------------------------------------------------------
// 备忘标题/概要的共享纯函数（Q1-C）。
//
// 显示标题 = 用户 title 去空白后非空 ? 自定义 title : 派生标题。
// 派生标题：跳过空白与分隔线，取第一个有内容的块：
//   标题 → 标题纯文字；段落/列表/引用 → 首行去块前缀与行内标记；
//   代码 → 第一行非空代码；表格 → "[表格]"。
// 概要：正文转纯文本（表格 [表格]、分隔线省略、代码保留内容），折叠空白。
// 上限按 Unicode code point（emoji 计 1）：title 200 / 派生 60 / 概要 160。
// ---------------------------------------------------------------------------

const val MEMO_TITLE_MAX = 200
const val MEMO_DERIVED_TITLE_MAX = 60
const val MEMO_SUMMARY_MAX = 160

fun codePointLength(text: String): Int = text.codePointCount(0, text.length)

/** 按 code point 截断，超出时加 "…"（省略号也算在返回串里）。 */
fun truncateCodePoints(text: String, max: Int): String {
    if (max <= 0) return ""
    if (codePointLength(text) <= max) return text
    val end = text.offsetByCodePoints(0, max)
    return text.substring(0, end) + "…"
}

private fun collapseWhitespace(text: String): String = text.replace(Regex("\\s+"), " ").trim()

/** 去行内标记（粗体/斜体/行内代码）；不支持的行内语法（链接等）按普通文本保留。 */
fun memoStripInline(text: String): String = text
    .replace(Regex("`([^`]*)`"), "$1")
    .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
    .replace(Regex("__(.+?)__"), "$1")
    .replace(Regex("\\*(.+?)\\*"), "$1")
    .replace(Regex("_(.+?)_"), "$1")

private val HEADING_RE = Regex("^ {0,3}(#{1,6})\\s+(.*)$")
private val FENCE_RE = Regex("^ {0,3}(`{3,}|~{3,})(.*)$")
private val DIVIDER_RE = Regex("^ {0,3}((-\\s*){3,}|(\\*\\s*){3,}|(_\\s*){3,})$")
private val QUOTE_RE = Regex("^ {0,3}>\\s?(.*)$")
private val BULLET_RE = Regex("^\\s*[-*+]\\s+(.*)$")
private val ORDERED_RE = Regex("^\\s*\\d+[.)]\\s+(.*)$")
private val TABLE_DELIM_RE = Regex("^\\s*\\|?\\s*:?-{1,}:?\\s*(\\|\\s*:?-{1,}:?\\s*)+\\|?\\s*$")

private sealed interface MemoBlock {
    data class Heading(val text: String) : MemoBlock
    data class Paragraph(val lines: List<String>) : MemoBlock
    data class Item(val text: String) : MemoBlock
    data class Quote(val lines: List<String>) : MemoBlock
    data class Code(val lines: List<String>) : MemoBlock
    object Table : MemoBlock
    object Divider : MemoBlock
}

private fun parseBlocks(markdown: String): List<MemoBlock> {
    val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val blocks = ArrayList<MemoBlock>()
    var i = 0
    while (i < lines.size) {
        val line = lines[i]
        if (line.isBlank()) {
            i++
            continue
        }
        val fence = FENCE_RE.find(line)
        if (fence != null) {
            val marker = fence.groupValues[1]
            val body = ArrayList<String>()
            i++
            while (i < lines.size) {
                val candidate = lines[i]
                val close = FENCE_RE.find(candidate)
                if (close != null && close.groupValues[1].first() == marker.first() &&
                    close.groupValues[1].length >= marker.length && close.groupValues[2].isBlank()
                ) {
                    i++
                    break
                }
                body += candidate
                i++
            }
            blocks += MemoBlock.Code(body)
            continue
        }
        val heading = HEADING_RE.find(line)
        if (heading != null) {
            blocks += MemoBlock.Heading(heading.groupValues[2].trim())
            i++
            continue
        }
        if (DIVIDER_RE.matches(line)) {
            blocks += MemoBlock.Divider
            i++
            continue
        }
        if (line.contains('|') && i + 1 < lines.size && TABLE_DELIM_RE.matches(lines[i + 1])) {
            i += 2
            while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) i++
            blocks += MemoBlock.Table
            continue
        }
        if (QUOTE_RE.containsMatchIn(line)) {
            val body = ArrayList<String>()
            while (i < lines.size && QUOTE_RE.containsMatchIn(lines[i])) {
                body += QUOTE_RE.find(lines[i])?.groupValues?.get(1).orEmpty()
                i++
            }
            blocks += MemoBlock.Quote(body)
            continue
        }
        val bullet = BULLET_RE.find(line)
        if (bullet != null) {
            blocks += MemoBlock.Item(bullet.groupValues[1].trim())
            i++
            continue
        }
        val ordered = ORDERED_RE.find(line)
        if (ordered != null) {
            blocks += MemoBlock.Item(ordered.groupValues[1].trim())
            i++
            continue
        }
        val body = ArrayList<String>()
        while (i < lines.size && lines[i].isNotBlank() &&
            HEADING_RE.find(lines[i]) == null && FENCE_RE.find(lines[i]) == null &&
            !DIVIDER_RE.matches(lines[i]) && QUOTE_RE.find(lines[i]) == null &&
            BULLET_RE.find(lines[i]) == null && ORDERED_RE.find(lines[i]) == null
        ) {
            body += lines[i]
            i++
        }
        if (body.isEmpty()) i++ else blocks += MemoBlock.Paragraph(body)
    }
    return blocks
}

/** 派生标题（不写库、不由用户设置）。 */
fun memoDerivedTitle(markdown: String, max: Int = MEMO_DERIVED_TITLE_MAX): String {
    for (block in parseBlocks(markdown)) {
        val raw = when (block) {
            is MemoBlock.Heading -> block.text
            is MemoBlock.Paragraph -> block.lines.firstOrNull().orEmpty()
            is MemoBlock.Item -> block.text
            is MemoBlock.Quote -> block.lines.firstOrNull().orEmpty()
            is MemoBlock.Code -> block.lines.firstOrNull { it.isNotBlank() } ?: continue
            MemoBlock.Table -> "[表格]"
            MemoBlock.Divider -> continue
        }
        val text = when (block) {
            is MemoBlock.Code -> raw.trim()
            else -> collapseWhitespace(memoStripInline(raw))
        }
        if (text.isNotEmpty()) return truncateCodePoints(text, max)
    }
    return ""
}

/** 概要：正文纯文本，上限 160 code point。 */
fun memoSummary(markdown: String, max: Int = MEMO_SUMMARY_MAX): String {
    val parts = ArrayList<String>()
    parseBlocks(markdown).forEach { block ->
        when (block) {
            is MemoBlock.Heading -> parts += memoStripInline(block.text)
            is MemoBlock.Paragraph -> parts += memoStripInline(block.lines.joinToString(" "))
            is MemoBlock.Item -> parts += memoStripInline(block.text)
            is MemoBlock.Quote -> parts += memoStripInline(block.lines.joinToString(" "))
            is MemoBlock.Code -> parts += block.lines.joinToString(" ")
            MemoBlock.Table -> parts += "[表格]"
            MemoBlock.Divider -> Unit
        }
    }
    return truncateCodePoints(collapseWhitespace(parts.joinToString(" ")), max)
}

/** 用户 title 的展示值（去空白，≤200 码点由保存校验保证）。 */
fun memoExplicitTitle(memo: Merger.Entity): String = memo.data["title"]?.toString()?.trim().orEmpty()

/** 显示标题：自定义 title 优先，否则派生。 */
fun memoDisplayTitle(title: String, markdown: String): String =
    title.trim().ifEmpty { memoDerivedTitle(markdown) }

/** 保存前 title 校验：单行、无控制字符、≤200 code point；允许空。 */
fun memoTitleError(title: String): String? {
    if (codePointLength(title) > MEMO_TITLE_MAX) return "标题不能超过 $MEMO_TITLE_MAX 个字符"
    if (title.any { it == '\n' || it == '\r' || it == '\t' }) return "标题只能是单行文本"
    if (title.any { it.isISOControl() }) return "标题不能包含控制字符"
    return null
}
