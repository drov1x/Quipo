package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor

// ---------------------------------------------------------------------------
// 备忘 WYSIWYG Markdown 编辑器（首版：无图片）
//
// 文档在内部表示成可编辑的块（文本块 / 表格 / 分隔线），每次修改都序列化回
// Markdown 原文交给上层保存；行内标记由 MemoInlineVisualTransformation 隐藏并样式化。
// ---------------------------------------------------------------------------

private enum class MemoTextKind {
    PARAGRAPH, H1, H2, H3, H4, H5, H6, BULLET, ORDERED, QUOTE, CODE
}

private sealed interface EditBlock {
    val id: Long
    fun toBlock(): MemoBlock
}

private data class TextEdit(
    override val id: Long,
    val kind: MemoTextKind,
    val value: TextFieldValue,
    val number: Int = 1,
    val language: String = ""
) : EditBlock {
    override fun toBlock(): MemoBlock = when (kind) {
        MemoTextKind.PARAGRAPH -> MemoBlock.Paragraph(value.text)
        MemoTextKind.H1 -> MemoBlock.Heading(1, value.text)
        MemoTextKind.H2 -> MemoBlock.Heading(2, value.text)
        MemoTextKind.H3 -> MemoBlock.Heading(3, value.text)
        MemoTextKind.H4 -> MemoBlock.Heading(4, value.text)
        MemoTextKind.H5 -> MemoBlock.Heading(5, value.text)
        MemoTextKind.H6 -> MemoBlock.Heading(6, value.text)
        MemoTextKind.BULLET -> MemoBlock.Bullet(value.text)
        MemoTextKind.ORDERED -> MemoBlock.Ordered(number, value.text)
        MemoTextKind.QUOTE -> MemoBlock.Quote(value.text)
        MemoTextKind.CODE -> MemoBlock.Code(language, value.text)
    }
}

private data class TableEdit(
    override val id: Long,
    val header: List<TextFieldValue>,
    val rows: List<List<TextFieldValue>>,
    /** 无表头模式：UI 不显示表头行，保存时仍写空表头 + 分隔行。 */
    val headerless: Boolean = false
) : EditBlock {
    val columnCount: Int
        get() = maxOf(header.size, rows.maxOfOrNull { it.size } ?: 0).coerceAtLeast(1)

    override fun toBlock(): MemoBlock = MemoBlock.Table(
        header = if (headerless) List(columnCount) { "" } else header.map { it.text },
        rows = rows.map { row -> row.map { it.text } }
    )
}

private data class DividerEdit(override val id: Long) : EditBlock {
    override fun toBlock(): MemoBlock = MemoBlock.Divider
}

private data class FocusInfo(val blockId: Long, val row: Int? = null, val col: Int? = null) {
    val cellKey: String get() = "$blockId:$row:$col"
}

private fun parseFocusKey(key: String): FocusInfo? {
    val parts = key.split(':')
    val id = parts.firstOrNull()?.toLongOrNull() ?: return null
    if (parts.size < 3) return FocusInfo(id)
    val row = parts[1].toIntOrNull() ?: return FocusInfo(id)
    val col = parts[2].toIntOrNull() ?: return FocusInfo(id)
    return FocusInfo(id, row, col)
}

private fun MemoBlock.toEdit(id: Long): EditBlock = when (this) {
    is MemoBlock.Paragraph -> TextEdit(id, MemoTextKind.PARAGRAPH, TextFieldValue(text))
    is MemoBlock.Heading -> TextEdit(id, headingKind(level), TextFieldValue(text))
    is MemoBlock.Bullet -> TextEdit(id, MemoTextKind.BULLET, TextFieldValue(text))
    is MemoBlock.Ordered -> TextEdit(id, MemoTextKind.ORDERED, TextFieldValue(text), number = number)
    is MemoBlock.Quote -> TextEdit(id, MemoTextKind.QUOTE, TextFieldValue(text))
    is MemoBlock.Code -> TextEdit(id, MemoTextKind.CODE, TextFieldValue(text), language = language)
    is MemoBlock.Table -> {
        val width = (listOf(header.size) + rows.map { it.size }).maxOrNull()?.coerceAtLeast(1) ?: 1
        TableEdit(
            id = id,
            header = (0 until width).map { TextFieldValue(header.getOrElse(it) { "" }) },
            rows = rows.map { row ->
                (0 until width).map { TextFieldValue(row.getOrElse(it) { "" }) }
            },
            headerless = header.all { it.isBlank() }
        )
    }
    MemoBlock.Divider -> DividerEdit(id)
}

private fun headingKind(level: Int): MemoTextKind = when (level.coerceIn(1, 6)) {
    1 -> MemoTextKind.H1
    2 -> MemoTextKind.H2
    3 -> MemoTextKind.H3
    4 -> MemoTextKind.H4
    5 -> MemoTextKind.H5
    else -> MemoTextKind.H6
}

private fun initialEditBlocks(markdown: String): List<EditBlock> =
    parseMemoBlocks(markdown).mapIndexed { index, block -> block.toEdit(index.toLong()) }

private fun cellAt(block: TableEdit, row: Int, col: Int): TextFieldValue? =
    if (row == 0) block.header.getOrNull(col)
    else block.rows.getOrNull(row - 1)?.getOrNull(col)

/**
 * 备忘编辑器：块级 WYSIWYG 编辑 + 紧凑工具栏。
 *
 * [documentKey] 变化时重置内部块（切换备忘/新建）；[focusRequester] 挂到第一个输入框，
 * 供上层在滑入完成后抢焦点。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun MemoMarkdownEditor(
    markdown: String,
    onMarkdownChange: (String) -> Unit,
    documentKey: Any,
    modifier: Modifier = Modifier,
    focusRequester: FocusRequester? = null
) {
    val primary = MaterialTheme.colorScheme.primary
    var blocks by remember(documentKey) { mutableStateOf(initialEditBlocks(markdown)) }
    var nextId by remember(documentKey) {
        mutableLongStateOf((blocks.maxOfOrNull { it.id } ?: 0L) + 1)
    }
    var focusRequest by remember(documentKey) { mutableStateOf<String?>(null) }
    var focusedKey by remember(documentKey) { mutableStateOf<String?>(null) }
    var confirmedTableId by remember(documentKey) { mutableStateOf<Long?>(null) }
    var editingTableId by remember(documentKey) { mutableStateOf<Long?>(null) }
    var tableSnapshot by remember(documentKey) { mutableStateOf<TableEdit?>(null) }
    // 项目级整篇撤销/重做：会话内 60 个快照，连续输入 1.2s 合并；不持久化、不自动保存。
    val history = remember(documentKey) { MemoEditHistory<EditBlock>() }
    val editorScroll = rememberScrollState()
    val bringRequesters = remember(documentKey) { mutableMapOf<Long, BringIntoViewRequester>() }
    fun bringRequester(id: Long): BringIntoViewRequester =
        bringRequesters.getOrPut(id) { BringIntoViewRequester() }
    val focusManager = LocalFocusManager.current
    val requesters = remember(documentKey) { mutableMapOf<String, FocusRequester>() }
    fun requester(key: String): FocusRequester = requesters.getOrPut(key) { FocusRequester() }

    fun sameStructure(a: List<EditBlock>, b: List<EditBlock>): Boolean {
        if (a.size != b.size) return false
        return a.indices.all { index ->
            when (val x = a[index]) {
                is TextEdit -> {
                    val y = b[index] as? TextEdit
                    y != null && x.id == y.id && x.kind == y.kind && x.number == y.number && x.language == y.language
                }

                is TableEdit -> {
                    val y = b[index] as? TableEdit
                    y != null && x.id == y.id && x.header.size == y.header.size &&
                        x.rows.size == y.rows.size && x.rows.indices.all { x.rows[it].size == y.rows[it].size }
                }

                is DividerEdit -> b[index] is DividerEdit && x.id == b[index].id
            }
        }
    }

    fun publish(next: List<EditBlock>, forceNewSnapshot: Boolean = false) {
        val typing = !forceNewSnapshot && sameStructure(blocks, next)
        val now = System.currentTimeMillis()
        // 连续输入（结构不变）在 1.2s 内合并成一次撤销；其它编辑各占一个快照。
        history.record(blocks, coalesce = typing, now = now)
        blocks = next
        onMarkdownChange(serializeMemoBlocks(next.map { it.toBlock() }))
    }

    fun applyHistory(next: List<EditBlock>) {
        blocks = next
        onMarkdownChange(serializeMemoBlocks(next.map { it.toBlock() }))
    }

    fun undoEdit() {
        history.undo(blocks)?.let(::applyHistory)
    }

    fun redoEdit() {
        history.redo(blocks)?.let(::applyHistory)
    }

    LaunchedEffect(focusRequest) {
        val target = focusRequest ?: return@LaunchedEffect
        val blockId = target.substringBefore(':').toLongOrNull()
        // 新块刚 publish 时可能还没挂上 FocusRequester：等一帧再试，最多重试 3 次。
        for (attempt in 0 until 3) {
            kotlinx.coroutines.delay(if (attempt == 0) 40L else 70L)
            if (runCatching { requester(target).requestFocus() }.isSuccess) break
        }
        if (blockId != null) {
            kotlinx.coroutines.delay(20)
            runCatching { bringRequester(blockId).bringIntoView() }
        }
        focusRequest = null
    }

    fun updateText(id: Long, transform: (TextEdit) -> TextEdit) {
        publish(blocks.map { if (it is TextEdit && it.id == id) transform(it) else it })
    }

    fun updateTable(id: Long, transform: (TableEdit) -> TableEdit) {
        publish(blocks.map { if (it is TableEdit && it.id == id) transform(it) else it })
    }

    fun updateCell(id: Long, row: Int, col: Int, value: TextFieldValue) {
        confirmedTableId = null
        updateTable(id) { table ->
            if (row == 0) {
                table.copy(header = table.header.mapIndexed { c, cell -> if (c == col) value else cell })
            } else {
                table.copy(
                    rows = table.rows.mapIndexed { r, cells ->
                        if (r == row - 1) {
                            cells.mapIndexed { c, cell -> if (c == col) value else cell }
                        } else {
                            cells
                        }
                    }
                )
            }
        }
    }

    fun inlineEdit(value: TextFieldValue, open: String, close: String, placeholder: String): TextFieldValue {
        val selection = value.selection
        val text = value.text
        return if (!selection.collapsed) {
            val selected = text.substring(selection.start, selection.end)
            val updated = text.substring(0, selection.start) + open + selected + close +
                text.substring(selection.end)
            TextFieldValue(
                updated,
                TextRange(selection.start + open.length, selection.end + open.length)
            )
        } else {
            val inserted = open + placeholder + close
            val updated = text.substring(0, selection.start) + inserted + text.substring(selection.end)
            TextFieldValue(
                updated,
                TextRange(selection.start + open.length, selection.start + open.length + placeholder.length)
            )
        }
    }

    fun applyInline(open: String, close: String, placeholder: String) {
        val info = focusedKey?.let(::parseFocusKey) ?: return
        if (info.row != null) {
            val table = blocks.firstOrNull { it.id == info.blockId } as? TableEdit ?: return
            val cell = cellAt(table, info.row, info.col ?: 0) ?: return
            updateCell(info.blockId, info.row, info.col ?: 0, inlineEdit(cell, open, close, placeholder))
            focusRequest = info.cellKey
        } else {
            val block = blocks.firstOrNull { it.id == info.blockId } as? TextEdit ?: return
            updateText(block.id) { it.copy(value = inlineEdit(it.value, open, close, placeholder)) }
            focusRequest = block.id.toString()
        }
    }

    fun applyKind(kind: MemoTextKind) {
        val info = focusedKey?.let(::parseFocusKey) ?: return
        if (info.row != null) return
        val block = blocks.firstOrNull { it.id == info.blockId } as? TextEdit ?: return
        val nextKind = if (block.kind == kind) MemoTextKind.PARAGRAPH else kind
        val nextNumber = if (nextKind == MemoTextKind.ORDERED) {
            blocks.takeWhile { it.id != block.id }
                .takeLastWhile { it is TextEdit && it.kind == MemoTextKind.ORDERED }
                .size + 1
        } else {
            block.number
        }
        publish(
            blocks.map {
                if (it is TextEdit && it.id == block.id) it.copy(kind = nextKind, number = nextNumber) else it
            }
        )
        focusRequest = block.id.toString()
    }

    fun insertAfterFocused(block: EditBlock, focusKey: String) {
        val index = focusedKey?.let(::parseFocusKey)?.blockId
            ?.let { id -> blocks.indexOfFirst { it.id == id } }
            ?: -1
        val at = (index + 1).coerceIn(0, blocks.size)
        publish(blocks.toMutableList().apply { add(at, block) })
        focusRequest = focusKey
    }

    fun insertTable() {
        val id = nextId++
        insertAfterFocused(
            TableEdit(
                id,
                listOf(TextFieldValue("列 1"), TextFieldValue("列 2")),
                listOf(listOf(TextFieldValue(""), TextFieldValue("")))
            ),
            "$id:0:0"
        )
    }

    fun insertDivider() {
        val id = nextId++
        insertAfterFocused(DividerEdit(id), "$id")
    }

    fun appendParagraph() {
        val id = nextId++
        publish(blocks + TextEdit(id, MemoTextKind.PARAGRAPH, TextFieldValue("")))
        focusRequest = id.toString()
    }

    fun handleEnter(block: TextEdit): Boolean {
        if (block.kind == MemoTextKind.CODE) return false
        val index = blocks.indexOfFirst { it.id == block.id }
        if (index < 0) return false
        val value = block.value
        val text = value.text
        val selection = value.selection
        // 切分点落在成对标记中间时清掉空标记，避免回车后出现孤立的反引号/星号。
        val (before, after) = memoCleanSplitMarkers(
            text.substring(0, selection.start),
            text.substring(selection.end)
        )
        val newId = nextId++
        var current: TextEdit
        var next: TextEdit? = null
        when (block.kind) {
            MemoTextKind.BULLET -> {
                if (before.isBlank() && after.isBlank()) {
                    current = block.copy(kind = MemoTextKind.PARAGRAPH, value = TextFieldValue(""))
                } else {
                    current = block.copy(value = TextFieldValue(before))
                    next = TextEdit(newId, MemoTextKind.BULLET, TextFieldValue(after))
                }
            }
            MemoTextKind.ORDERED -> {
                if (before.isBlank() && after.isBlank()) {
                    current = block.copy(kind = MemoTextKind.PARAGRAPH, value = TextFieldValue(""))
                } else {
                    current = block.copy(value = TextFieldValue(before))
                    next = TextEdit(
                        newId,
                        MemoTextKind.ORDERED,
                        TextFieldValue(after),
                        number = block.number + 1
                    )
                }
            }
            MemoTextKind.QUOTE -> {
                current = block.copy(value = TextFieldValue(before))
                next = TextEdit(
                    newId,
                    if (after.isBlank()) MemoTextKind.PARAGRAPH else MemoTextKind.QUOTE,
                    TextFieldValue(after)
                )
            }
            MemoTextKind.H1, MemoTextKind.H2, MemoTextKind.H3,
            MemoTextKind.H4, MemoTextKind.H5, MemoTextKind.H6 -> {
                current = block.copy(value = TextFieldValue(before))
                next = TextEdit(newId, MemoTextKind.PARAGRAPH, TextFieldValue(after))
            }
            else -> {
                current = block.copy(
                    kind = if (block.kind == MemoTextKind.CODE) MemoTextKind.PARAGRAPH else block.kind,
                    value = TextFieldValue(before)
                )
                next = TextEdit(newId, MemoTextKind.PARAGRAPH, TextFieldValue(after))
            }
        }
        val nextList = blocks.toMutableList().apply {
            this[index] = current
            next?.let { add(index + 1, it) }
        }
        publish(nextList)
        focusRequest = next?.id?.toString() ?: current.id.toString()
        return true
    }

    fun handleBackspace(block: TextEdit): Boolean {
        val index = blocks.indexOfFirst { it.id == block.id }
        if (index <= 0) return false
        val previous = blocks[index - 1]
        if (previous is TextEdit) {
            val cursor = previous.value.text.length
            val merged = previous.copy(
                value = TextFieldValue(
                    previous.value.text + block.value.text,
                    TextRange(cursor)
                )
            )
            publish(
                blocks.toMutableList().apply {
                    this[index - 1] = merged
                    removeAt(index)
                }
            )
            focusRequest = previous.id.toString()
            return true
        }
        if (block.value.text.isEmpty() && blocks.size > 1) {
            publish(blocks.filterIndexed { i, _ -> i != index })
            focusRequest = (blocks.getOrNull(index - 1) as? TextEdit)?.id?.toString()
            return true
        }
        return false
    }

    fun exitCode(block: TextEdit) {
        val index = blocks.indexOfFirst { it.id == block.id }
        if (index < 0) return
        val id = nextId++
        publish(blocks.toMutableList().apply { add(index + 1, TextEdit(id, MemoTextKind.PARAGRAPH, TextFieldValue(""))) })
        focusRequest = id.toString()
    }

    fun tableFocusKey(table: TableEdit): String =
        "${table.id}:${if (table.headerless) 1 else 0}:0"

    fun focusKeyOf(block: EditBlock): String? = when (block) {
        is TextEdit -> block.id.toString()
        is TableEdit -> tableFocusKey(block)
        is DividerEdit -> null
    }

    /**
     * Ctrl+V：剪贴板是多行块级 Markdown（标题/列表/引用/代码/表格/分隔线）时，
     * 解析成块插入；目标块为空（或整块被选中）时替换它，否则插入到后面。
     * 普通文本返回 false，交给 BasicTextField 默认粘贴。
     */
    fun pasteMarkdown(block: TextEdit): Boolean {
        val clipboardText = runCatching {
            Toolkit.getDefaultToolkit().systemClipboard
                .getData(DataFlavor.stringFlavor) as? String
        }.getOrNull() ?: return false
        if (!memoIsBlockMarkdown(clipboardText)) return false
        val index = blocks.indexOfFirst { it.id == block.id }
        if (index < 0) return false
        val parsed = parseMemoBlocks(clipboardText).map { it.toEdit(nextId++) }
        if (parsed.isEmpty()) return false
        val selection = block.value.selection
        val replacesWholeBlock = block.value.text.isBlank() ||
            (!selection.collapsed && selection.start == 0 && selection.end == block.value.text.length)
        val next = blocks.toMutableList()
        if (replacesWholeBlock) {
            next.removeAt(index)
            next.addAll(index, parsed)
        } else {
            next.addAll(index + 1, parsed)
        }
        publish(next)
        focusRequest = parsed.firstNotNullOfOrNull { focusKeyOf(it) }
        return true
    }

    /** 进入表格编辑态：记快照（供取消恢复），聚焦首格。 */
    fun beginTableEdit(table: TableEdit) {
        tableSnapshot = table
        editingTableId = table.id
        confirmedTableId = null
        val key = tableFocusKey(table)
        focusedKey = key
        focusRequest = key
    }

    /**
     * 表格「完成」：立即退出编辑态回到预览卡片（肉眼可见的状态切换），
     * 清除单元格焦点，避免之后打字还进表格。内容在编辑时已实时写回 Markdown。
     */
    fun finishTable(table: TableEdit) {
        editingTableId = null
        confirmedTableId = table.id
        tableSnapshot = null
        focusedKey = null
        focusManager.clearFocus()
    }

    /** 取消表格编辑：恢复进入编辑前的快照。 */
    fun cancelTableEdit() {
        val snapshot = tableSnapshot ?: return
        val restored = blocks.map { if (it.id == snapshot.id) snapshot else it }
        editingTableId = null
        tableSnapshot = null
        focusedKey = null
        focusManager.clearFocus()
        publish(restored)
    }

    fun handleCellEnter(table: TableEdit, row: Int, col: Int): Boolean {
        val columns = table.columnCount
        var nextRow = row
        var nextCol = col + 1
        if (nextCol >= columns) {
            nextCol = 0
            nextRow += 1
        }
        if (nextRow > table.rows.size) {
            updateTable(table.id) {
                it.copy(rows = it.rows + listOf(List(columns) { TextFieldValue("") }))
            }
        }
        focusRequest = "${table.id}:$nextRow:$nextCol"
        return true
    }

    fun addTableRow(table: TableEdit) {
        confirmedTableId = null
        updateTable(table.id) {
            it.copy(rows = it.rows + listOf(List(it.columnCount) { TextFieldValue("") }))
        }
    }

    fun addTableColumn(table: TableEdit) {
        confirmedTableId = null
        updateTable(table.id) {
            it.copy(
                header = it.header + TextFieldValue("列 ${it.columnCount + 1}"),
                rows = it.rows.map { row -> row + TextFieldValue("") }
            )
        }
    }

    fun deleteTableRow(table: TableEdit) {
        if (table.rows.isEmpty()) return
        confirmedTableId = null
        updateTable(table.id) { it.copy(rows = it.rows.dropLast(1)) }
    }

    fun deleteTableColumn(table: TableEdit) {
        if (table.columnCount <= 1) return
        confirmedTableId = null
        updateTable(table.id) {
            it.copy(
                header = it.header.dropLast(1),
                rows = it.rows.map { row -> if (row.size >= it.columnCount) row.dropLast(1) else row }
            )
        }
    }

    fun deleteBlock(id: Long) {
        if (blocks.size <= 1) return
        publish(blocks.filterNot { it.id == id })
    }

    fun toggleTableHeader(table: TableEdit) {
        confirmedTableId = null
        updateTable(table.id) { current ->
            val width = current.columnCount
            if (!current.headerless) {
                // 隐藏表头：表头行变成第一行普通数据行（不是删掉）。
                val headerHasContent = current.header.any { it.text.isNotBlank() }
                current.copy(
                    header = List(width) { TextFieldValue("") },
                    rows = if (headerHasContent) listOf(current.header) + current.rows else current.rows,
                    headerless = true
                )
            } else {
                // 显示表头：第一行数据行变回表头。
                val first = current.rows.firstOrNull()
                current.copy(
                    header = if (first == null) {
                        List(width) { TextFieldValue("") }
                    } else {
                        List(width) { first.getOrElse(it) { TextFieldValue("") } }
                    },
                    rows = if (first != null) current.rows.drop(1) else current.rows,
                    headerless = false
                )
            }
        }
    }

    val focusedBlock: TextEdit? = focusedKey?.let(::parseFocusKey)?.blockId
        ?.let { id -> blocks.firstOrNull { it.id == id } as? TextEdit }

    // ---------------- 工具栏 ----------------
    Column(
        modifier.fillMaxWidth().onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown || !event.isCtrlPressed) return@onPreviewKeyEvent false
            when (event.key) {
                Key.Z -> {
                    if (event.isShiftPressed) redoEdit() else undoEdit()
                    true
                }

                Key.Y -> {
                    redoEdit()
                    true
                }

                else -> false
            }
        }
    ) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            MemoToolButton("H1", focusedBlock?.kind == MemoTextKind.H1) { applyKind(MemoTextKind.H1) }
            MemoToolButton("H2", focusedBlock?.kind == MemoTextKind.H2) { applyKind(MemoTextKind.H2) }
            MemoToolButton("H3", focusedBlock?.kind == MemoTextKind.H3) { applyKind(MemoTextKind.H3) }
            MemoToolButton("H4", focusedBlock?.kind == MemoTextKind.H4) { applyKind(MemoTextKind.H4) }
            MemoToolButton("H5", focusedBlock?.kind == MemoTextKind.H5) { applyKind(MemoTextKind.H5) }
            MemoToolButton("H6", focusedBlock?.kind == MemoTextKind.H6) { applyKind(MemoTextKind.H6) }
            Spacer(Modifier.width(4.dp))
            MemoToolButton("B", bold = true) { applyInline("**", "**", "加粗") }
            MemoToolButton("I") { applyInline("*", "*", "斜体") }
            MemoToolButton("</>") { applyInline("`", "`", "代码") }
            Spacer(Modifier.width(4.dp))
            MemoToolButton("•", focusedBlock?.kind == MemoTextKind.BULLET) { applyKind(MemoTextKind.BULLET) }
            MemoToolButton("1.", focusedBlock?.kind == MemoTextKind.ORDERED) { applyKind(MemoTextKind.ORDERED) }
            MemoToolButton("❝", focusedBlock?.kind == MemoTextKind.QUOTE) { applyKind(MemoTextKind.QUOTE) }
            MemoToolButton("{}", focusedBlock?.kind == MemoTextKind.CODE) { applyKind(MemoTextKind.CODE) }
            Spacer(Modifier.width(4.dp))
            MemoToolButton("▦ 表格") { insertTable() }
            MemoToolButton("─ 分隔") { insertDivider() }
            Spacer(Modifier.width(4.dp))
            MemoToolButton("↶ 撤销", enabled = history.canUndo) { undoEdit() }
            MemoToolButton("↷ 重做", enabled = history.canRedo) { redoEdit() }
        }

        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(editorScroll),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            blocks.forEachIndexed { index, block ->
                Box(Modifier.fillMaxWidth().bringIntoViewRequester(bringRequester(block.id))) {
                when (block) {
                    is TextEdit -> TextBlockRow(
                        block = block,
                        first = index == 0,
                        externalFocusRequester = focusRequester,
                        requester = ::requester,
                        onFocus = { focusedKey = it },
                        onValueChange = { value -> updateText(block.id) { it.copy(value = value) } },
                        onKey = { event ->
                            when {
                                event.type != KeyEventType.KeyDown -> false
                                event.isCtrlPressed && event.key == Key.B -> {
                                    applyInline("**", "**", "加粗"); true
                                }
                                event.isCtrlPressed && event.key == Key.I -> {
                                    applyInline("*", "*", "斜体"); true
                                }
                                event.isCtrlPressed && event.key == Key.V -> pasteMarkdown(block)
                                event.key == Key.Enter && event.isCtrlPressed &&
                                    block.kind == MemoTextKind.CODE -> {
                                    exitCode(block); true
                                }
                                event.key == Key.Escape && block.kind == MemoTextKind.CODE -> {
                                    exitCode(block); true
                                }
                                event.key == Key.Enter && !event.isShiftPressed -> handleEnter(block)
                                event.key == Key.Backspace &&
                                    block.value.selection.collapsed &&
                                    block.value.selection.start == 0 -> handleBackspace(block)
                                else -> false
                            }
                        }
                    )
                    is TableEdit -> TableBlockRow(
                        table = block,
                        confirmed = confirmedTableId == block.id,
                        editing = editingTableId == block.id,
                        requester = ::requester,
                        onFocus = { key ->
                            focusedKey = key
                            confirmedTableId = null
                        },
                        onCellChange = { row, col, value -> updateCell(block.id, row, col, value) },
                        onCellEnter = { row, col -> handleCellEnter(block, row, col) },
                        onAddRow = { addTableRow(block) },
                        onAddColumn = { addTableColumn(block) },
                        onDeleteRow = { deleteTableRow(block) },
                        onDeleteColumn = { deleteTableColumn(block) },
                        onDeleteTable = { deleteBlock(block.id) },
                        onDone = { finishTable(block) },
                        onEdit = { beginTableEdit(block) },
                        onCancel = { cancelTableEdit() },
                        onToggleHeader = { toggleTableHeader(block) }
                    )
                    is DividerEdit -> Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier.weight(1f).height(1.dp)
                                .background(Ink.outline)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "删除",
                            style = AppType.micro,
                            color = Ink.faint,
                            modifier = Modifier.clickNoFocus { deleteBlock(block.id) }
                        )
                    }
                }
                }
            }
            Row(
                Modifier.fillMaxWidth().clickNoFocus { appendParagraph() }
                    .padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Glyph(GlyphIcon.PLUS, Ink.faint, size = 12.dp)
                Spacer(Modifier.width(6.dp))
                Text("新段落", style = AppType.micro, color = Ink.faint)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 文本块
// ---------------------------------------------------------------------------

@Composable
private fun MemoToolButton(
    label: String,
    selected: Boolean = false,
    bold: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    Box(
        Modifier.height(28.dp).clip(RoundedCornerShape(7.dp))
            .background(
                when {
                    !enabled -> Ink.surfaceHigh.copy(alpha = 0.5f)
                    selected -> primary.copy(alpha = 0.18f)
                    else -> Ink.surfaceHigh
                }
            )
            .focusProperties { canFocus = false }
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            style = AppType.micro.copy(fontWeight = if (bold) FontWeight.Bold else FontWeight.Medium),
            color = when {
                !enabled -> Ink.faint.copy(alpha = 0.5f)
                selected -> primary
                else -> Ink.muted
            }
        )
    }
}

/** 可点击但不抢焦点的修饰符（工具栏/表格操作按钮用）。 */
private fun Modifier.clickNoFocus(onClick: () -> Unit): Modifier =
    focusProperties { canFocus = false }.clickable(onClick = onClick)

private fun textStyleFor(kind: MemoTextKind): TextStyle = when (kind) {
    MemoTextKind.H1 -> AppType.display.copy(fontSize = 21.sp, lineHeight = 28.sp)
    MemoTextKind.H2 -> AppType.section.copy(fontSize = 17.sp, lineHeight = 24.sp)
    MemoTextKind.H3 -> AppType.rowTitle.copy(fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    MemoTextKind.H4, MemoTextKind.H5, MemoTextKind.H6 -> AppType.rowTitle
    MemoTextKind.QUOTE -> AppType.body.copy(fontSize = 14.sp, color = Ink.muted)
    MemoTextKind.CODE -> AppType.body.copy(fontFamily = FontFamily.Monospace, fontSize = 13.sp)
    MemoTextKind.BULLET, MemoTextKind.ORDERED -> AppType.body.copy(fontSize = 15.sp)
    else -> AppType.body.copy(fontSize = 15.sp)
}

@Composable
private fun TextBlockRow(
    block: TextEdit,
    first: Boolean,
    externalFocusRequester: FocusRequester?,
    requester: (String) -> FocusRequester,
    onFocus: (String) -> Unit,
    onValueChange: (TextFieldValue) -> Unit,
    onKey: (androidx.compose.ui.input.key.KeyEvent) -> Boolean
) {
    val primary = MaterialTheme.colorScheme.primary
    val fieldKey = block.id.toString()
    val focusModifier = Modifier
        .focusRequester(
            if (first && externalFocusRequester != null) externalFocusRequester
            else requester(fieldKey)
        )
        .onFocusChanged { if (it.isFocused) onFocus(fieldKey) }
        .trackTextInputFocus()

    val field: @Composable (Modifier) -> Unit = { extra ->
        BasicTextField(
            value = block.value,
            onValueChange = onValueChange,
            textStyle = textStyleFor(block.kind).copy(color = Ink.ink),
            cursorBrush = SolidColor(primary),
            visualTransformation = MemoInlineVisualTransformation,
            modifier = extra
                .fillMaxWidth()
                .heightIn(min = 24.dp)
                .onPreviewKeyEvent(onKey),
            decorationBox = { inner ->
                Box {
                    if (block.value.text.isEmpty()) {
                        Text(
                            when (block.kind) {
                                MemoTextKind.CODE -> "代码…"
                                MemoTextKind.QUOTE -> "引用…"
                                else -> "输入内容…"
                            },
                            style = textStyleFor(block.kind),
                            color = Ink.faint
                        )
                    }
                    inner()
                }
            }
        )
    }

    when (block.kind) {
        MemoTextKind.BULLET -> Row(
            Modifier.fillMaxWidth().padding(vertical = 2.dp),
            verticalAlignment = Alignment.Top
        ) {
            Text("•", style = AppType.body.copy(fontSize = 15.sp), color = primary, modifier = Modifier.width(18.dp))
            field(Modifier.weight(1f).then(focusModifier))
        }
        MemoTextKind.ORDERED -> Row(
            Modifier.fillMaxWidth().padding(vertical = 2.dp),
            verticalAlignment = Alignment.Top
        ) {
            Text(
                "${block.number}.",
                style = AppType.body.copy(fontSize = 15.sp),
                color = primary,
                modifier = Modifier.width(24.dp)
            )
            field(Modifier.weight(1f).then(focusModifier))
        }
        MemoTextKind.QUOTE -> Row(
            Modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(vertical = 2.dp),
            verticalAlignment = Alignment.Top
        ) {
            Box(
                Modifier.width(2.dp).fillMaxHeight()
                    .background(primary.copy(alpha = 0.55f))
            )
            Spacer(Modifier.width(9.dp))
            field(Modifier.weight(1f).then(focusModifier))
        }
        MemoTextKind.CODE -> Box(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(Ink.surfaceHigh)
                .padding(horizontal = 12.dp, vertical = 9.dp)
        ) {
            field(focusModifier)
        }
        else -> field(focusModifier)
    }
}

// ---------------------------------------------------------------------------
// 表格块
// ---------------------------------------------------------------------------

@Composable
private fun TableBlockRow(
    table: TableEdit,
    confirmed: Boolean,
    editing: Boolean,
    requester: (String) -> FocusRequester,
    onFocus: (String) -> Unit,
    onCellChange: (row: Int, col: Int, value: TextFieldValue) -> Unit,
    onCellEnter: (row: Int, col: Int) -> Unit,
    onAddRow: () -> Unit,
    onAddColumn: () -> Unit,
    onDeleteRow: () -> Unit,
    onDeleteColumn: () -> Unit,
    onDeleteTable: () -> Unit,
    onDone: () -> Unit,
    onEdit: () -> Unit,
    onCancel: () -> Unit,
    onToggleHeader: () -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val scrollState = rememberScrollState()
    // QA 用：打印关键按钮在窗口内的坐标，便于真实鼠标点击测试（不设置时不输出）。
    val qaRects = remember { System.getenv("SM_MEMO_QA_RECTS") == "1" }
    fun Modifier.qaRect(tag: String): Modifier = if (!qaRects) this else onGloballyPositioned {
        val rect = it.boundsInWindow()
        println(
            "QA_RECT $tag=${rect.left.toInt()},${rect.top.toInt()}," +
                "${rect.right.toInt()},${rect.bottom.toInt()}"
        )
    }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 4.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Ink.surface)
            .border(1.dp, Ink.outline, RoundedCornerShape(12.dp))
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "表格",
                style = AppType.micro.copy(fontWeight = FontWeight.SemiBold),
                color = Ink.muted
            )
            Spacer(Modifier.width(8.dp))
            if (confirmed && !editing) {
                Text("已确认 ✓", style = AppType.micro, color = Ink.success)
            }
            Spacer(Modifier.weight(1f))
            if (editing) {
                Text(
                    "＋列",
                    style = AppType.micro,
                    color = Ink.muted,
                    modifier = Modifier.qaRect("add_col").clickNoFocus(onAddColumn)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "−列",
                    style = AppType.micro,
                    color = Ink.muted,
                    modifier = Modifier.qaRect("delete_col").clickNoFocus(onDeleteColumn)
                )
                // 与删除按钮留出明显间距
                Spacer(Modifier.width(16.dp))
            } else {
                Text(
                    "编辑表格",
                    style = AppType.micro.copy(fontWeight = FontWeight.Medium),
                    color = primary,
                    modifier = Modifier.qaRect("edit_table").clickNoFocus(onEdit)
                )
                Spacer(Modifier.width(12.dp))
            }
            Text(
                "×",
                style = AppType.meta,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.qaRect("delete_table").clickNoFocus(onDeleteTable)
            )
        }
        Box(Modifier.fillMaxWidth().horizontalScroll(scrollState)) {
            Column(Modifier.widthIn(min = 280.dp)) {
                if (!table.headerless) {
                    TableCellsRow(
                        tableId = table.id,
                        row = 0,
                        cells = table.header,
                        header = true,
                        editable = editing,
                        requester = requester,
                        onFocus = onFocus,
                        onCellChange = onCellChange,
                        onCellEnter = onCellEnter
                    )
                }
                table.rows.forEachIndexed { rowIndex, cells ->
                    TableCellsRow(
                        tableId = table.id,
                        row = rowIndex + 1,
                        cells = cells,
                        header = false,
                        editable = editing,
                        requester = requester,
                        onFocus = onFocus,
                        onCellChange = onCellChange,
                        onCellEnter = onCellEnter
                    )
                }
            }
        }
        // 深色卡片上把横向滚动条加粗、提亮，并加圆角 track；预览态和编辑态都显示。
        Box(
            Modifier.fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 2.dp)
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(Ink.surfaceHigh)
        ) {
            CompositionLocalProvider(
                LocalScrollbarStyle provides ScrollbarStyle(
                    minimalHeight = 24.dp,
                    thickness = 8.dp,
                    shape = RoundedCornerShape(4.dp),
                    hoverDurationMillis = 300,
                    unhoverColor = Ink.muted.copy(alpha = 0.85f),
                    hoverColor = primary
                )
            ) {
                HorizontalScrollbar(
                    adapter = rememberScrollbarAdapter(scrollState),
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        if (editing) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                listOf(
                    Triple("＋行", "add_row", onAddRow),
                    Triple("−行", "delete_row", onDeleteRow)
                ).forEach { (label, tag, action) ->
                    Text(
                        label,
                        style = AppType.micro,
                        color = Ink.muted,
                        modifier = Modifier.qaRect(tag).clickNoFocus(action)
                    )
                }
                Spacer(Modifier.weight(1f))
                Box(Modifier.qaRect("headerless_toggle")) {
                    // 开关亮 = 有表头（用户直觉）；关掉时表头行变成普通数据行。
                    ToggleChip("表头", !table.headerless, primary) { onToggleHeader() }
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    "取消",
                    style = AppType.micro,
                    color = Ink.muted,
                    modifier = Modifier.qaRect("cancel").clickNoFocus(onCancel)
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    "完成",
                    style = AppType.micro.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                    modifier = Modifier
                        .clip(RoundedCornerShape(7.dp))
                        .background(primary)
                        .qaRect("done")
                        .clickNoFocus(onDone)
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun TableCellsRow(
    tableId: Long,
    row: Int,
    cells: List<TextFieldValue>,
    header: Boolean,
    editable: Boolean,
    requester: (String) -> FocusRequester,
    onFocus: (String) -> Unit,
    onCellChange: (row: Int, col: Int, value: TextFieldValue) -> Unit,
    onCellEnter: (row: Int, col: Int) -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    Row(Modifier.background(if (header) Ink.surfaceHigh else Color.Transparent)) {
        cells.forEachIndexed { col, cell ->
            val key = "$tableId:$row:$col"
            Box(
                Modifier.width(150.dp).heightIn(min = 32.dp)
                    .background(
                        if (header && !editable) primary.copy(alpha = 0.18f) else Color.Transparent
                    )
                    .border(1.dp, Ink.outline.copy(alpha = 0.45f))
                    .padding(horizontal = 7.dp, vertical = 5.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (!editable) {
                    Text(
                        stripInlineMarkdown(cell.text).ifBlank { " " },
                        style = AppType.meta.copy(
                            fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal
                        ),
                        color = if (header) Ink.ink else Ink.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                } else {
                    BasicTextField(
                        value = cell,
                        onValueChange = { onCellChange(row, col, it) },
                        textStyle = AppType.meta.copy(
                            color = Ink.ink,
                            fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        visualTransformation = MemoInlineVisualTransformation,
                        modifier = Modifier.fillMaxWidth()
                            .focusRequester(requester(key))
                            .onFocusChanged { if (it.isFocused) onFocus(key) }
                            .trackTextInputFocus()
                            .onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown && event.key == Key.Enter &&
                                    !event.isShiftPressed
                                ) {
                                    onCellEnter(row, col)
                                    true
                                } else {
                                    false
                                }
                            },
                        decorationBox = { inner ->
                            Box {
                                if (cell.text.isEmpty()) {
                                    Text(
                                        if (header) "表头" else "空",
                                        style = AppType.meta,
                                        color = Ink.faint
                                    )
                                }
                                inner()
                            }
                        }
                    )
                }
            }
        }
        Spacer(Modifier.width(1.dp))
    }
}

// 保留：供后续表格行/列菜单或快捷键使用。
@Suppress("unused")
private fun tableColumnCount(table: TableEdit): Int = table.header.size
