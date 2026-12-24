package app.quipo.ui.memo

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.quipo.domain.markdown.MemoTable
import app.quipo.ui.theme.Space

/**
 * 表格编辑二级页：全屏 Dialog 覆盖在备忘录编辑页上，不新增路由。
 *
 * 用 Dialog 而不是新路由的原因：备忘录草稿只存在 MemoEditorScreen 的本地状态里，
 * 弹层关闭后草稿/滚动/焦点都还在，不必把整篇草稿搬到 ViewModel。
 *
 * 网格做成 Excel 风格：左侧行号、顶部列字母、表头行可开关、单元格聚焦描边。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoTableEditor(
    table: MemoTable,
    onDone: (MemoTable) -> Unit,
    onCancel: () -> Unit
) {
    val original = remember(table) { table.normalized() }
    var draft by remember(table) { mutableStateOf(original) }
    var confirmDiscard by remember { mutableStateOf(false) }
    val dirty = draft != original

    fun requestCancel() {
        if (dirty) confirmDiscard = true else onCancel()
    }

    BackHandler { requestCancel() }

    Dialog(
        onDismissRequest = ::requestCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier.fillMaxSize()
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .imePadding()
            ) {
                // ---------- 顶栏 ----------
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = Space.s, end = Space.s, top = Space.pageTop),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(onClick = ::requestCancel) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            "编辑表格",
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            "${draft.normalized().columns} 列 · ${draft.normalized().rows.size} 行" +
                                if (draft.normalized().hasHeader) " · 有表头" else " · 无表头",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { onDone(draft.normalized()) }) { Text("完成") }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                // ---------- 网格 ----------
                TableGrid(
                    draft = draft,
                    onChange = { draft = it },
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                )

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                // ---------- 底部操作 ----------
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Space.s, vertical = Space.xs),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { draft = draft.addRow() }) { Text("＋ 行") }
                    TextButton(onClick = { draft = draft.addColumn() }) { Text("＋ 列") }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { draft = draft.toggleHeader() }) {
                        Text(if (draft.hasHeader) "关闭表头" else "打开表头")
                    }
                }
            }
        }
    }

    if (confirmDiscard) {
        AlertDialog(
            onDismissRequest = { confirmDiscard = false },
            title = { Text("放弃表格修改？") },
            text = { Text("还有未保存的单元格内容。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDiscard = false
                    onCancel()
                }) { Text("放弃", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDiscard = false }) { Text("继续编辑") }
            }
        )
    }
}

@Composable
private fun TableGrid(
    draft: MemoTable,
    onChange: (MemoTable) -> Unit,
    modifier: Modifier = Modifier
) {
    val normalized = draft.normalized()
    val horizontal = rememberScrollState()
    val vertical = rememberScrollState()
    val cellWidth = 156.dp
    val gutterWidth = 48.dp
    val rowActionWidth = 40.dp
    var focusedCell by remember { mutableStateOf<Pair<Int, Int>?>(null) }

    Box(modifier) {
        Row(
            Modifier
                .fillMaxSize()
                .horizontalScroll(horizontal)
        ) {
            Column(
                Modifier
                    .fillMaxHeight()
                    .verticalScroll(vertical)
            ) {
                // 顶部列字母 + 删列
                Row(Modifier.height(38.dp)) {
                    GutterCell("", gutterWidth, headerLike = true)
                    repeat(normalized.columns) { column ->
                        Row(
                            Modifier
                                .width(cellWidth)
                                .fillMaxHeight()
                                .border(
                                    0.5.dp,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                                )
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                .padding(start = Space.s),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                columnLetter(column),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            if (normalized.columns > 1) {
                                TextButton(
                                    onClick = { onChange(normalized.removeColumn(column)) },
                                    contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
                                ) {
                                    Text(
                                        "×",
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }
                    }
                    Spacer(Modifier.width(rowActionWidth))
                }

                // 表头行（可关）
                if (normalized.hasHeader) {
                    Row(Modifier.height(48.dp)) {
                        GutterCell("H", gutterWidth, headerLike = true)
                        repeat(normalized.columns) { column ->
                            EditableCell(
                                value = normalized.header.getOrElse(column) { "" },
                                width = cellWidth,
                                header = true,
                                focused = focusedCell == (0 to column),
                                onFocus = { focusedCell = 0 to column },
                                onValueChange = { onChange(normalized.withCell(0, column, it)) }
                            )
                        }
                        Spacer(Modifier.width(rowActionWidth))
                    }
                }

                // 数据行 + 行号 + 删行
                normalized.rows.forEachIndexed { rowIndex, row ->
                    val displayRow = rowIndex + if (normalized.hasHeader) 1 else 0
                    Row(Modifier.height(48.dp)) {
                        GutterCell("${rowIndex + 1}", gutterWidth, headerLike = false)
                        repeat(normalized.columns) { column ->
                            EditableCell(
                                value = row.getOrElse(column) { "" },
                                width = cellWidth,
                                header = false,
                                zebra = rowIndex % 2 == 1,
                                focused = focusedCell == (displayRow to column),
                                onFocus = { focusedCell = displayRow to column },
                                onValueChange = {
                                    onChange(normalized.withCell(displayRow, column, it))
                                }
                            )
                        }
                        Box(
                            Modifier
                                .width(rowActionWidth)
                                .fillMaxHeight(),
                            contentAlignment = Alignment.Center
                        ) {
                            if (normalized.rows.size > 1) {
                                IconButton(
                                    onClick = { onChange(normalized.removeRow(rowIndex)) },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Text(
                                        "×",
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                            }
                        }
                    }
                }

                // 底部留白，方便最后一行在键盘上方
                Spacer(Modifier.height(96.dp))
            }
        }
    }
}

@Composable
private fun GutterCell(
    label: String,
    width: Dp,
    headerLike: Boolean
) {
    Box(
        Modifier
            .width(width)
            .fillMaxHeight()
            .border(
                0.5.dp,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
            )
            .background(
                if (headerLike) MaterialTheme.colorScheme.surfaceContainerHigh
                else MaterialTheme.colorScheme.surfaceContainer
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun EditableCell(
    value: String,
    width: Dp,
    header: Boolean,
    focused: Boolean,
    zebra: Boolean = false,
    onFocus: () -> Unit,
    onValueChange: (String) -> Unit
) {
    BasicTextField(
        value = value,
        onValueChange = { onValueChange(it.replace('\n', ' ').replace('\r', ' ')) },
        singleLine = true,
        textStyle = TextStyle(
            fontSize = 14.sp,
            lineHeight = 20.sp,
            fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
            color = MaterialTheme.colorScheme.onSurface
        ),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = Modifier
            .width(width)
            .fillMaxHeight()
            .border(
                width = if (focused) 1.5.dp else 0.5.dp,
                color = if (focused) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)
            )
            .background(
                when {
                    header -> MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
                    zebra -> MaterialTheme.colorScheme.surfaceContainerLow
                    else -> MaterialTheme.colorScheme.surface
                }
            )
            .onFocusChanged { if (it.isFocused) onFocus() }
            .padding(horizontal = 8.dp, vertical = 6.dp)
    )
}

/** Excel 风格列名：A..Z, AA..。 */
private fun columnLetter(index: Int): String {
    var value = index
    val sb = StringBuilder()
    while (true) {
        sb.append(('A' + value % 26))
        value = value / 26 - 1
        if (value < 0) break
    }
    return sb.reverse().toString()
}

/**
 * 编辑器正文里的只读表格：横向可滚，表头区分，不出现原始 `|`。
 */
@Composable
fun MemoTableReadOnly(
    table: MemoTable,
    modifier: Modifier = Modifier
) {
    val normalized = remember(table) { table.normalized() }
    val horizontal = rememberScrollState()
    val cellWidth = 112.dp
    Column(
        modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surface)
            .horizontalScroll(horizontal)
    ) {
        if (normalized.hasHeader) {
            Row(Modifier.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f))) {
                normalized.header.forEach { cell ->
                    TablePreviewCell(cell, cellWidth, header = true)
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
        normalized.rows.forEachIndexed { index, row ->
            Row {
                row.forEach { cell -> TablePreviewCell(cell, cellWidth, header = false) }
            }
            if (index != normalized.rows.lastIndex) {
                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f)
                )
            }
        }
    }
}

@Composable
private fun TablePreviewCell(
    value: String,
    width: Dp,
    header: Boolean
) {
    Text(
        text = value.ifEmpty { " " },
        style = MaterialTheme.typography.labelMedium,
        fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
        color = if (header) {
            MaterialTheme.colorScheme.onSurface
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        },
        maxLines = 4,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier
            .width(width)
            .padding(horizontal = Space.s, vertical = Space.xs)
    )
}
