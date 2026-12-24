package app.quipo.ui.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import app.quipo.ui.theme.Space

/**
 * 轻量 Markdown 渲染：只用 Compose 的 Text / 基础布局，不解析 HTML、不执行任何内容。
 *
 * 支持标题、段落、列表、引用、代码块、表格与分隔线（解析见 [parseMarkdown]）。
 */
@Composable
fun AiMarkdownText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    streamingCursor: Boolean = false
) {
    val blocks = remember(text, streamingCursor) {
        val parsed = parseMarkdown(text)
        if (streamingCursor) withStreamingCursor(parsed) else parsed
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Space.s)) {
        blocks.forEach { block -> MarkdownBlock(block, color) }
    }
}

@Composable
private fun MarkdownBlock(block: AiMarkdownBlock, color: Color) {
    when (block) {
        is AiMarkdownBlock.Heading -> Text(
            text = inlineText(block.segments),
            style = when (block.level) {
                1 -> MaterialTheme.typography.titleLarge
                2 -> MaterialTheme.typography.titleMedium
                else -> MaterialTheme.typography.titleSmall
            },
            color = color,
            modifier = Modifier.padding(top = if (block.level == 1) Space.xs else 0.dp)
        )

        is AiMarkdownBlock.Paragraph -> Text(
            text = inlineText(block.segments),
            style = MaterialTheme.typography.bodyMedium,
            color = color
        )

        is AiMarkdownBlock.Bullet -> Row(Modifier.fillMaxWidth()) {
            Text(
                text = if (block.ordered) "${block.index}." else "•",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.width(22.dp)
            )
            Text(
                text = inlineText(block.segments),
                style = MaterialTheme.typography.bodyMedium,
                color = color,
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
            Spacer(Modifier.width(Space.s))
            Text(
                text = inlineText(block.segments),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
        }

        is AiMarkdownBlock.Code -> Surface(
            shape = RoundedCornerShape(12.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = block.text,
                style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                color = color,
                modifier = Modifier
                    .horizontalScroll(rememberScrollState())
                    .padding(Space.m)
            )
        }

        /*
         * 表格：先按可用宽度均分列；放不下（列多/手机窄）时给每列一个最小宽度并横向滚动。
         *
         * 注意不能直接「horizontalScroll 里放 fillMaxWidth 的 Row + weight」：滚动容器给的是
         * 无限宽约束，weight 会退化成极窄，文字就被逐字换行成竖排。这里用 BoxWithConstraints
         * 拿到有限宽度，给每一行/每个单元格明确的 dp 宽度。
         */
        is AiMarkdownBlock.Table -> BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columnCount = maxOf(block.header.size, block.rows.maxOfOrNull { it.size } ?: 0)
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
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                ) {
                    TableRow(block.header, columnCount, columnWidth, header = true, color = color)
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    block.rows.forEachIndexed { index, row ->
                        TableRow(row, columnCount, columnWidth, header = false, color = color)
                        if (index != block.rows.lastIndex) {
                            HorizontalDivider(
                                thickness = 1.dp,
                                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
                            )
                        }
                    }
                }
            }
        }

        AiMarkdownBlock.Divider -> HorizontalDivider(
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant
        )
    }
}

@Composable
private fun TableRow(
    cells: List<List<AiInline>>,
    columnCount: Int,
    columnWidth: androidx.compose.ui.unit.Dp,
    header: Boolean,
    color: Color
) {
    Row(verticalAlignment = Alignment.Top) {
        repeat(columnCount) { index ->
            val cell = cells.getOrNull(index)
            Text(
                text = if (cell == null) AnnotatedString("") else inlineText(cell),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = if (header) FontWeight.SemiBold else null,
                color = if (header) color else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .width(columnWidth)
                    .padding(vertical = Space.xs, horizontal = Space.s)
            )
        }
    }
}

/** 行内片段 → AnnotatedString（加粗 / 行内代码 / 斜体）。 */
fun inlineText(segments: List<AiInline>): AnnotatedString = buildAnnotatedString {
    segments.forEach { segment ->
        withStyle(
            SpanStyle(
                fontWeight = if (segment.bold) FontWeight.Bold else null,
                fontStyle = if (segment.italic) FontStyle.Italic else null,
                fontFamily = if (segment.code) FontFamily.Monospace else null,
                background = if (segment.code) Color.Unspecified else Color.Unspecified
            )
        ) {
            append(segment.text)
        }
    }
}
