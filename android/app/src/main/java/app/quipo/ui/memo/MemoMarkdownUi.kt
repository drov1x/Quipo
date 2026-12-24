package app.quipo.ui.memo

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import app.quipo.domain.markdown.MemoInlineMark
import app.quipo.domain.markdown.MemoInlineSpan
import app.quipo.domain.markdown.memoPreviewText
import app.quipo.domain.markdown.parseMemoMarkdown

/**
 * 把一个块的行内样式转成 AnnotatedString。
 *
 * 编辑器里显示行内样式用；文本本身已经是「去掉 Markdown 标记」的可见文本。
 */
fun memoInlineAnnotatedString(
    text: String,
    spans: List<MemoInlineSpan>,
    codeBackground: Color,
    codeForeground: Color? = null
): AnnotatedString = buildAnnotatedString {
    append(text)
    spans.forEach { span ->
        if (span.start >= span.end) return@forEach
        val start = span.start.coerceIn(0, text.length)
        val end = span.end.coerceIn(0, text.length)
        if (start >= end) return@forEach
        addStyle(
            SpanStyle(
                fontWeight = if (MemoInlineMark.BOLD in span.marks) FontWeight.Bold else null,
                fontStyle = if (MemoInlineMark.ITALIC in span.marks) FontStyle.Italic else null,
                fontFamily = if (MemoInlineMark.CODE in span.marks) FontFamily.Monospace else null,
                background = if (MemoInlineMark.CODE in span.marks) codeBackground else Color.Unspecified,
                color = if (MemoInlineMark.CODE in span.marks && codeForeground != null) {
                    codeForeground
                } else {
                    Color.Unspecified
                }
            ),
            start,
            end
        )
    }
}

/**
 * 备忘卡片用的只读紧凑预览：块结构压成纯文本摘要，最多 [maxLines] 行。
 *
 * 不套用任何富文本样式（标题字号、加粗、代码底框、引用条都不做），
 * 标题/列表/引用/代码块只留文字，表格显示为 `[表格]`。
 */
@Composable
fun MemoMarkdownPreview(
    text: String,
    ink: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = 6
) {
    val blocks = remember(text) { parseMemoMarkdown(text) }
    val preview = remember(blocks) { memoPreviewText(blocks) }
    Text(
        text = preview.ifEmpty { "（空备忘）" },
        style = MaterialTheme.typography.bodyMedium.copy(
            lineHeight = 23.sp,
            letterSpacing = 0.2.sp
        ),
        color = ink,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.fillMaxWidth()
    )
}
