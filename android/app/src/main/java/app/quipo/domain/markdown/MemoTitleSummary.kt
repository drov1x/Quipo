package app.quipo.domain.markdown

// 备忘标题/概要的共享纯函数（Q1-C），与 Desktop core/MemoSummary.kt 同规则同向量。
// 显示标题 = 用户 title 去空白后非空 ? 自定义 title : 派生标题。
// 上限按 Unicode code point（emoji 计 1）：title 200 / 派生 60 / 概要 160。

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

private sealed interface SummaryBlock {
    data class Heading(val text: String) : SummaryBlock
    data class Paragraph(val lines: List<String>) : SummaryBlock
    data class Item(val text: String) : SummaryBlock
    data class Quote(val lines: List<String>) : SummaryBlock
    data class Code(val lines: List<String>) : SummaryBlock
    object Table : SummaryBlock
    object Divider : SummaryBlock
}

private fun parseSummaryBlocks(markdown: String): List<SummaryBlock> {
    val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    val blocks = ArrayList<SummaryBlock>()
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
            blocks += SummaryBlock.Code(body)
            continue
        }
        val heading = HEADING_RE.find(line)
        if (heading != null) {
            blocks += SummaryBlock.Heading(heading.groupValues[2].trim())
            i++
            continue
        }
        if (DIVIDER_RE.matches(line)) {
            blocks += SummaryBlock.Divider
            i++
            continue
        }
        if (line.contains('|') && i + 1 < lines.size && TABLE_DELIM_RE.matches(lines[i + 1])) {
            i += 2
            while (i < lines.size && lines[i].isNotBlank() && lines[i].contains('|')) i++
            blocks += SummaryBlock.Table
            continue
        }
        if (QUOTE_RE.containsMatchIn(line)) {
            val body = ArrayList<String>()
            while (i < lines.size && QUOTE_RE.containsMatchIn(lines[i])) {
                body += QUOTE_RE.find(lines[i])?.groupValues?.get(1).orEmpty()
                i++
            }
            blocks += SummaryBlock.Quote(body)
            continue
        }
        val bullet = BULLET_RE.find(line)
        if (bullet != null) {
            blocks += SummaryBlock.Item(bullet.groupValues[1].trim())
            i++
            continue
        }
        val ordered = ORDERED_RE.find(line)
        if (ordered != null) {
            blocks += SummaryBlock.Item(ordered.groupValues[1].trim())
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
        if (body.isEmpty()) i++ else blocks += SummaryBlock.Paragraph(body)
    }
    return blocks
}

/** 派生标题（不写库、不由用户设置）。 */
fun memoDerivedTitle(markdown: String, max: Int = MEMO_DERIVED_TITLE_MAX): String {
    for (block in parseSummaryBlocks(markdown)) {
        val raw = when (block) {
            is SummaryBlock.Heading -> block.text
            is SummaryBlock.Paragraph -> block.lines.firstOrNull().orEmpty()
            is SummaryBlock.Item -> block.text
            is SummaryBlock.Quote -> block.lines.firstOrNull().orEmpty()
            is SummaryBlock.Code -> block.lines.firstOrNull { it.isNotBlank() } ?: continue
            SummaryBlock.Table -> "[表格]"
            SummaryBlock.Divider -> continue
        }
        val text = when (block) {
            is SummaryBlock.Code -> raw.trim()
            else -> collapseWhitespace(memoStripInline(raw))
        }
        if (text.isNotEmpty()) return truncateCodePoints(text, max)
    }
    return ""
}

/** 概要：正文纯文本，上限 160 code point。 */
fun memoSummary(markdown: String, max: Int = MEMO_SUMMARY_MAX): String {
    val parts = ArrayList<String>()
    parseSummaryBlocks(markdown).forEach { block ->
        when (block) {
            is SummaryBlock.Heading -> parts += memoStripInline(block.text)
            is SummaryBlock.Paragraph -> parts += memoStripInline(block.lines.joinToString(" "))
            is SummaryBlock.Item -> parts += memoStripInline(block.text)
            is SummaryBlock.Quote -> parts += memoStripInline(block.lines.joinToString(" "))
            is SummaryBlock.Code -> parts += block.lines.joinToString(" ")
            SummaryBlock.Table -> parts += "[表格]"
            SummaryBlock.Divider -> Unit
        }
    }
    return truncateCodePoints(collapseWhitespace(parts.joinToString(" ")), max)
}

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
