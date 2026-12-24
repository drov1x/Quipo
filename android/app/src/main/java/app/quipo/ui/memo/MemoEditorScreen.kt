package app.quipo.ui.memo

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Memo
import app.quipo.domain.markdown.MemoBlock
import app.quipo.domain.markdown.MemoBlockKind
import app.quipo.domain.markdown.MemoEditResult
import app.quipo.domain.markdown.MemoInlineMark
import app.quipo.domain.markdown.MemoInlineSpan
import app.quipo.domain.markdown.MemoPasteResult
import app.quipo.domain.markdown.MemoTable
import app.quipo.domain.markdown.MemoTextDiff
import app.quipo.domain.markdown.applyTextDiffToSpans
import app.quipo.domain.markdown.backspaceMemoBlock
import app.quipo.domain.markdown.canonicalMemoMarkdown
import app.quipo.domain.markdown.commonMarksInRange
import app.quipo.domain.markdown.deleteForwardMemoBlock
import app.quipo.domain.markdown.defaultMemoTable
import app.quipo.domain.markdown.insertMemoDivider
import app.quipo.domain.markdown.looksLikeMemoMarkdown
import app.quipo.domain.markdown.marksAtCursor
import app.quipo.domain.markdown.memoHasUnsavedChanges
import app.quipo.domain.markdown.memoDerivedTitle
import app.quipo.domain.markdown.memoTitleError
import app.quipo.domain.markdown.memoTextDiff
import app.quipo.domain.markdown.parseMemoMarkdown
import app.quipo.domain.markdown.pasteMemoMarkdown
import app.quipo.domain.markdown.serializeMemoMarkdown
import app.quipo.domain.markdown.splitMemoBlock
import app.quipo.domain.markdown.toggleInlineMark
import app.quipo.domain.markdown.toggleMemoBlockKind
import app.quipo.ui.theme.Space
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 备忘录编辑页：所见即所得块编辑器。
 *
 * - 正文按块渲染，块内只显示「可见文本 + 行内样式」，不出现 `#`、`**`、`-` 等 Markdown 标记；
 * - 底部固定格式工具栏，作用在当前块/选区；
 * - 提醒从原来的底栏卡片移到顶栏入口 + 底部弹层；
 * - 表格块只读渲染，点「编辑表格」进入独立全屏二级页。
 *
 * 数据层不变：保存时序列化成 canonical Markdown 写回 `Memo.text`。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoEditorScreen(
    initial: Memo?,
    onSave: (Memo) -> Unit,
    onDelete: (Long) -> Unit,
    onBack: () -> Unit
) {
    // ---------------- 基础状态 ----------------

    val idSeq = remember { longArrayOf(1L) }
    fun nextId(): Long = idSeq[0]++

    fun fromMarkdown(text: String): List<EditorBlock> {
        val parsed = parseMemoMarkdown(text)
        val source = parsed.ifEmpty { listOf(MemoBlock(MemoBlockKind.PARAGRAPH)) }
        return source.map { EditorBlock(nextId(), it) }
    }

    val blocks = remember { mutableStateListOf<EditorBlock>() }
    LaunchedEffect(Unit) {
        if (blocks.isEmpty()) blocks.addAll(fromMarkdown(initial?.text.orEmpty()))
    }

    var textTouched by remember { mutableStateOf(false) }
    var remindTouched by remember { mutableStateOf(false) }
    var syncedId by remember { mutableStateOf(initial?.id) }
    var remindAt by remember { mutableStateOf<Long?>(initial?.remindAt) }
    var title by remember { mutableStateOf(initial?.title.orEmpty()) }
    var titleTouched by remember { mutableStateOf(false) }

    // ---------------- 未保存修改 ----------------

    /*
     * 基线是「已保存的内容」，不是页面打开时的原始源码：
     * - 旧备忘的 Markdown 可能不是规范写法，用 canonical 形式比较，避免「打开没改也被判脏」；
     * - initial 晚到时 remember(initial?.id) 会重置基线；用户此时已经输入的内容不会被覆盖，
     *   但仍和新基线不同，所以依旧算未保存修改。
     */
    val baselineMarkdown = remember(initial?.id) {
        canonicalMemoMarkdown(initial?.text.orEmpty())
    }
    var baselineRemindAt by remember(initial?.id) { mutableStateOf(initial?.remindAt) }
    val baselineTitle = remember(initial?.id) { initial?.title.orEmpty().trim() }
    var showUnsavedConfirm by remember { mutableStateOf(false) }
    val dirty = memoHasUnsavedChanges(
        currentMarkdown = serializeMemoMarkdown(blocks.map { it.block }),
        baselineMarkdown = baselineMarkdown,
        currentRemindAt = remindAt,
        baselineRemindAt = baselineRemindAt
    ) || title.trim() != baselineTitle

    var focusedId by remember { mutableStateOf<Long?>(null) }
    var lastActiveId by remember { mutableStateOf<Long?>(null) }
    var pendingFocusId by remember { mutableStateOf<Long?>(null) }
    var pendingOverride by remember { mutableStateOf<Map<Long, Set<MemoInlineMark>>>(emptyMap()) }

    val undoStack = remember { mutableStateListOf<EditorSnapshot>() }
    val redoStack = remember { mutableStateListOf<EditorSnapshot>() }
    var lastTypingAt by remember { mutableLongStateOf(0L) }
    var typingBlockId by remember { mutableStateOf<Long?>(null) }

    var showReminderSheet by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    var tableEditorTarget by remember { mutableStateOf<TableEditorTarget?>(null) }

    val focusRequesters = remember { mutableMapOf<Long, FocusRequester>() }
    val listState = rememberLazyListState()
    val keyboard = LocalSoftwareKeyboardController.current
    val clipboard = LocalClipboardManager.current

    // ---------------- 初始数据晚到：不覆盖用户已经输入的内容 ----------------

    LaunchedEffect(initial?.id) {
        val loaded = initial ?: return@LaunchedEffect
        if (syncedId == loaded.id) return@LaunchedEffect
        syncedId = loaded.id
        if (!textTouched) {
            blocks.clear()
            blocks.addAll(fromMarkdown(loaded.text))
            undoStack.clear()
            redoStack.clear()
        }
        if (!remindTouched) remindAt = loaded.remindAt
        if (!titleTouched) title = loaded.title
    }

    // ---------------- 焦点 / 滚动 ----------------

    LaunchedEffect(pendingFocusId) {
        val id = pendingFocusId ?: return@LaunchedEffect
        pendingFocusId = null
        val index = blocks.indexOfFirst { it.id == id }
        if (index < 0) return@LaunchedEffect
        listState.scrollToItem(index)
        /*
         * 回车拆块后焦点节点会随 key 移到新位置；某些机型上第一帧 requestFocus 会落空，
         * 输入法随即收键盘。这里重试几帧，确认 focusedId 真的切过去再收手。
         */
        repeat(6) {
            runCatching { focusRequesters[id]?.requestFocus() }
            withFrameNanos { }
            if (focusedId == id) {
                keyboard?.show()
                return@LaunchedEffect
            }
        }
        keyboard?.show()
    }

    // 新建备忘自动聚焦第一块；编辑已有备忘不主动弹键盘。
    var autoFocused by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!autoFocused && initial == null) {
            autoFocused = true
            delay(180)
            pendingFocusId = blocks.firstOrNull()?.id
        }
    }

    // ---------------- 撤销 / 重做 ----------------

    fun snapshot(): EditorSnapshot = EditorSnapshot(blocks.toList(), focusedId ?: lastActiveId)

    fun pushUndo(force: Boolean, blockId: Long?) {
        val now = System.currentTimeMillis()
        val newSession = force || typingBlockId != blockId || now - lastTypingAt > 1_200L
        if (!newSession) return
        undoStack += snapshot()
        while (undoStack.size > 60) undoStack.removeAt(0)
        redoStack.clear()
        lastTypingAt = now
        typingBlockId = blockId
    }

    fun restore(snapshot: EditorSnapshot) {
        blocks.clear()
        blocks.addAll(snapshot.blocks)
        pendingOverride = emptyMap()
        pendingFocusId = snapshot.focusedId
        lastTypingAt = 0L
        typingBlockId = null
    }

    fun undo() {
        val previous = undoStack.lastOrNull() ?: return
        redoStack += snapshot()
        undoStack.removeAt(undoStack.lastIndex)
        restore(previous)
    }

    fun redo() {
        val next = redoStack.lastOrNull() ?: return
        undoStack += snapshot()
        redoStack.removeAt(redoStack.lastIndex)
        restore(next)
    }

    // ---------------- 文档替换 ----------------

    fun installBlocks(
        domain: List<MemoBlock>,
        focusIndex: Int,
        cursor: Int,
        preserveIds: Boolean = false
    ) {
        val old = blocks.toList()
        val oldFocusedId = focusedId ?: lastActiveId
        val source = domain.ifEmpty { listOf(MemoBlock(MemoBlockKind.PARAGRAPH)) }
        val newBlocks = source.mapIndexed { index, block ->
            EditorBlock(
                id = if (preserveIds && old.size == source.size) old[index].id else nextId(),
                block = block,
                selection = if (index == focusIndex) {
                    TextRange(cursor.coerceIn(0, block.text.length))
                } else {
                    TextRange.Zero
                }
            )
        }.toMutableList()
        /*
         * 关键：把当前输入框的 id 让给操作后的目标块。
         *
         * LazyColumn 用 id 做 key，id 不变时焦点节点会跟着块移动而被复用；
         * 否则回车拆块后旧输入框被销毁，输入法会立刻把键盘收起来。
         */
        val targetIndex = focusableIndex(newBlocks, focusIndex)
        if (!preserveIds && targetIndex != null && oldFocusedId != null) {
            val targetOldId = newBlocks[targetIndex].id
            newBlocks[targetIndex] = newBlocks[targetIndex].copy(id = oldFocusedId)
            // 理论上 preserveIds=false 时全是新 id；这里兜底防止旧 id 重复。
            newBlocks.forEachIndexed { index, item ->
                if (index != targetIndex && item.id == oldFocusedId) {
                    newBlocks[index] = item.copy(id = targetOldId)
                }
            }
        }
        blocks.clear()
        blocks.addAll(newBlocks)
        pendingOverride = emptyMap()
        pendingFocusId = targetIndex?.let { newBlocks[it].id }
    }

    /** 块格式切换：块数不变时保留每块的 id 和选区，避免输入框重建/IME 抖动。 */
    fun installSameSize(result: MemoEditResult) {
        if (result.blocks.size != blocks.size) {
            installBlocks(result.blocks, result.focusIndex, result.cursor)
            return
        }
        blocks.indices.forEach { index ->
            blocks[index] = blocks[index].copy(block = result.blocks[index])
        }
        pendingFocusId = blocks.getOrNull(result.focusIndex)?.id
    }

    // ---------------- 提醒 ----------------

    fun setRemindAt(value: Long?) {
        remindAt = value
        remindTouched = true
    }

    // ---------------- 保存 / 删除 ----------------

    fun save() {
        val markdown = serializeMemoMarkdown(blocks.map { it.block }).trim('\n', '\r')
        if (canonicalMemoMarkdown(markdown).isEmpty()) {
            saveError = "内容不能为空"
            return
        }
        val trimmedTitle = title.trim()
        val titleError = memoTitleError(trimmedTitle)
        if (titleError != null) {
            saveError = titleError
            return
        }
        onSave(
            (initial ?: Memo(text = markdown)).copy(
                text = markdown,
                title = trimmedTitle,
                updatedAt = System.currentTimeMillis(),
                remindAt = remindAt
            )
        )
        onBack()
    }

    /** 返回：有未保存修改先确认；保存/删除成功走的是 onBack，不经过这里。 */
    fun requestBack() {
        if (dirty) showUnsavedConfirm = true else onBack()
    }

    /*
     * 系统返回。表格二级页、提醒弹层、删除确认、日期/时间选择器打开时
     * 交给它们自己处理返回，避免前后叠两层弹窗。
     */
    BackHandler(
        enabled = tableEditorTarget == null && !showUnsavedConfirm &&
            !showReminderSheet && !showDatePicker && !showTimePicker && !showDeleteConfirm
    ) { requestBack() }

    // ---------------- 文本输入 ----------------

    fun updateBlock(id: Long, transform: (EditorBlock) -> EditorBlock) {
        val index = blocks.indexOfFirst { it.id == id }
        if (index >= 0) blocks[index] = transform(blocks[index])
    }

    fun isBackspaceAtStart(old: EditorBlock, new: TextFieldValue, diff: MemoTextDiff): Boolean =
        old.selection.collapsed &&
            old.selection.start == 0 &&
            new.selection.start == 0 &&
            diff.start == 0 &&
            diff.inserted == 0 &&
            diff.removed >= 1

    fun isDeleteAtEnd(old: EditorBlock, new: TextFieldValue, diff: MemoTextDiff): Boolean =
        old.selection.collapsed &&
            old.selection.start == old.block.text.length &&
            new.selection.start == new.text.length &&
            diff.inserted == 0 &&
            diff.removed >= 1

    fun handleValueChange(id: Long, newValue: TextFieldValue) {
        val index = blocks.indexOfFirst { it.id == id }
        if (index < 0) return
        val old = blocks[index]
        val newText = newValue.text

        if (newText == old.block.text) {
            blocks[index] = old.copy(
                selection = newValue.selection,
                composition = newValue.composition
            )
            // 光标移动/重新选区后，连续输入态失效。
            pendingOverride = pendingOverride - id
            return
        }

        val diff = memoTextDiff(old.block.text, newText)
        val inserted = if (diff.inserted > 0) {
            newText.substring(diff.start, diff.start + diff.inserted)
        } else {
            ""
        }

        // ---------- 粘贴 Markdown：只在确实来自剪贴板时转换 ----------
        val clipboardText = runCatching { clipboard.getText()?.text }.getOrNull()
        val fromClipboard = inserted.isNotEmpty() && clipboardMatches(inserted, clipboardText)
        if (fromClipboard &&
            old.block.kind != MemoBlockKind.CODE &&
            looksLikeMemoMarkdown(inserted)
        ) {
            pushUndo(force = true, blockId = id)
            val result: MemoPasteResult = pasteMemoMarkdown(
                blocks = blocks.map { it.block },
                index = index,
                start = old.selection.start,
                end = old.selection.end,
                pastedText = inserted
            )
            if (result.converted) {
                textTouched = true
                pendingOverride = pendingOverride - id
                installBlocks(result.blocks, result.focusIndex, result.cursor)
                return
            }
        }

        // ---------- 回车：拆块（代码块除外） ----------
        if (newValue.composition == null &&
            diff.inserted == 1 &&
            inserted == "\n" &&
            old.block.kind != MemoBlockKind.CODE
        ) {
            pushUndo(force = true, blockId = id)
            val base = blocks.map { it.block }.toMutableList()
            val removal = MemoTextDiff(diff.start, diff.removed, 0)
            val textWithoutNewline = old.block.text.removeRange(diff.start, diff.start + diff.removed)
            val spans = applyTextDiffToSpans(
                textLength = old.block.text.length,
                spans = old.block.spans,
                diff = removal,
                insertedMarks = emptySet()
            )
            base[index] = old.block.copy(text = textWithoutNewline, spans = spans)
            val result = splitMemoBlock(base, index, diff.start)
            textTouched = true
            pendingOverride = pendingOverride - id
            installBlocks(result.blocks, result.focusIndex, result.cursor)
            return
        }

        // ---------- 块首退格：标题降级 / 合并上一块 / 删分隔线、表格 ----------
        if (newValue.composition == null && isBackspaceAtStart(old, newValue, diff)) {
            val result = backspaceMemoBlock(blocks.map { it.block }, index)
            if (result.blocks != blocks.map { it.block }) {
                pushUndo(force = true, blockId = id)
                textTouched = true
                pendingOverride = pendingOverride - id
                installBlocks(result.blocks, result.focusIndex, result.cursor)
                return
            }
        }

        // ---------- 块尾 Delete：合并下一块 ----------
        if (newValue.composition == null && isDeleteAtEnd(old, newValue, diff)) {
            val result = deleteForwardMemoBlock(blocks.map { it.block }, index)
            if (result.blocks != blocks.map { it.block }) {
                pushUndo(force = true, blockId = id)
                textTouched = true
                pendingOverride = pendingOverride - id
                installBlocks(result.blocks, result.focusIndex, result.cursor)
                return
            }
        }

        // ---------- 普通输入 ----------
        pushUndo(force = false, blockId = id)
        val inherited = pendingOverride[id]
            ?: marksAtCursor(old.block.spans, diff.start, old.block.text.length)
        val spans = applyTextDiffToSpans(
            textLength = old.block.text.length,
            spans = old.block.spans,
            diff = diff,
            insertedMarks = inherited
        )
        blocks[index] = old.copy(
            block = old.block.copy(text = newText, spans = spans),
            selection = newValue.selection,
            composition = newValue.composition
        )
        textTouched = true
        if (!newValue.selection.collapsed) pendingOverride = pendingOverride - id
    }

    // ---------------- 工具栏动作 ----------------

    fun activeBlock(): Pair<Int, EditorBlock>? {
        val id = focusedId ?: lastActiveId ?: blocks.firstOrNull()?.id ?: return null
        val index = blocks.indexOfFirst { it.id == id }
        if (index < 0) return null
        return index to blocks[index]
    }

    fun activeMarks(): Set<MemoInlineMark> {
        val (_, active) = activeBlock() ?: return emptySet()
        val selection = active.selection
        if (!selection.collapsed) {
            return commonMarksInRange(
                active.block.spans,
                selection.start,
                selection.end,
                active.block.text.length
            )
        }
        return pendingOverride[active.id]
            ?: marksAtCursor(active.block.spans, selection.start, active.block.text.length)
    }

    fun onInlineMark(mark: MemoInlineMark) {
        val (index, active) = activeBlock() ?: return
        if (active.block.kind == MemoBlockKind.CODE ||
            active.block.kind == MemoBlockKind.TABLE ||
            active.block.kind == MemoBlockKind.DIVIDER
        ) {
            return
        }
        pushUndo(force = true, blockId = active.id)
        val selection = active.selection
        if (!selection.collapsed) {
            val spans = toggleInlineMark(
                active.block.text,
                active.block.spans,
                selection.start,
                selection.end,
                mark
            )
            blocks[index] = active.copy(block = active.block.copy(spans = spans))
        } else {
            val current = pendingOverride[active.id]
                ?: marksAtCursor(active.block.spans, selection.start, active.block.text.length)
            val next = if (mark in current) current - mark else current + mark
            pendingOverride = pendingOverride + (active.id to next)
        }
        pendingFocusId = active.id
    }

    fun onBlockFormat(kind: MemoBlockKind) {
        val (index, active) = activeBlock() ?: return
        if (kind == MemoBlockKind.TABLE) {
            if (active.block.kind == MemoBlockKind.TABLE) {
                tableEditorTarget = TableEditorTarget(
                    active.id,
                    active.block.table ?: defaultMemoTable()
                )
            } else {
                pushUndo(force = true, blockId = active.id)
                val table = defaultMemoTable()
                val tableId = nextId()
                if (active.block.kind == MemoBlockKind.PARAGRAPH && active.block.text.isEmpty()) {
                    blocks[index] = EditorBlock(tableId, MemoBlock(MemoBlockKind.TABLE, table = table))
                } else {
                    blocks.add(index + 1, EditorBlock(tableId, MemoBlock(MemoBlockKind.TABLE, table = table)))
                }
                val tableIndex = blocks.indexOfFirst { it.id == tableId }
                if (tableIndex == blocks.lastIndex) {
                    blocks.add(EditorBlock(nextId(), MemoBlock(MemoBlockKind.PARAGRAPH)))
                }
                tableEditorTarget = TableEditorTarget(tableId, table)
            }
            return
        }

        if (kind == MemoBlockKind.DIVIDER) {
            pushUndo(force = true, blockId = active.id)
            val result = insertMemoDivider(blocks.map { it.block }, index)
            textTouched = true
            installBlocks(result.blocks, result.focusIndex, result.cursor)
            return
        }

        pushUndo(force = true, blockId = active.id)
        val result = toggleMemoBlockKind(blocks.map { it.block }, index, kind)
        textTouched = true
        installSameSize(result)
        pendingFocusId = blocks.getOrNull(result.focusIndex)?.id
    }

    fun deleteBlock(id: Long) {
        val index = blocks.indexOfFirst { it.id == id }
        if (index < 0) return
        pushUndo(force = true, blockId = id)
        blocks.removeAt(index)
        if (blocks.isEmpty()) blocks.add(EditorBlock(nextId(), MemoBlock(MemoBlockKind.PARAGRAPH)))
        val target = focusableIndex(blocks, index.coerceAtMost(blocks.lastIndex))
        pendingFocusId = target?.let { blocks[it].id }
        textTouched = true
    }

    /** 硬件键盘/部分输入法的块首退格；返回 true 表示已经处理，不再交给输入框。 */
    fun handleBackspaceKey(id: Long): Boolean {
        val index = blocks.indexOfFirst { it.id == id }
        if (index < 0) return false
        val block = blocks[index]
        if (!block.selection.collapsed || block.selection.start != 0) return false
        val result = backspaceMemoBlock(blocks.map { it.block }, index)
        if (result.blocks == blocks.map { it.block }) return false
        pushUndo(force = true, blockId = id)
        textTouched = true
        pendingOverride = pendingOverride - id
        installBlocks(result.blocks, result.focusIndex, result.cursor)
        return true
    }

    /** 块尾 Delete；返回 true 表示已经处理。 */
    fun handleDeleteKey(id: Long): Boolean {
        val index = blocks.indexOfFirst { it.id == id }
        if (index < 0 || index == blocks.lastIndex) return false
        val block = blocks[index]
        if (!block.selection.collapsed || block.selection.start != block.block.text.length) return false
        val result = deleteForwardMemoBlock(blocks.map { it.block }, index)
        if (result.blocks == blocks.map { it.block }) return false
        pushUndo(force = true, blockId = id)
        textTouched = true
        pendingOverride = pendingOverride - id
        installBlocks(result.blocks, result.focusIndex, result.cursor)
        return true
    }

    // ---------------- 布局 ----------------

    Column(
        Modifier
            .fillMaxSize()
            .imePadding()
    ) {
        // ---------- 顶栏 ----------
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.s, end = Space.s, top = Space.pageTop),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = ::requestBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                text = if (initial == null) "新备忘" else "编辑备忘",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                modifier = Modifier.weight(1f)
            )

            // 提醒入口：原底部提醒卡的全部内容移到底部弹层。
            Box {
                IconButton(onClick = { showReminderSheet = true }) {
                    Icon(
                        Icons.Default.Notifications,
                        contentDescription = if (remindAt == null) "提醒：关" else "提醒：开",
                        tint = if (remindAt == null) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                    )
                }
                if (remindAt != null) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(top = 10.dp, end = 10.dp)
                            .size(7.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                    )
                }
            }

            if (initial != null) {
                IconButton(onClick = { showDeleteConfirm = true }) {
                    Icon(
                        Icons.Default.Delete,
                        contentDescription = "删除",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            TextButton(onClick = { save() }, enabled = blocks.isNotEmpty()) { Text("保存") }
        }

        saveError?.let {
            Text(
                text = it,
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = Space.pageGutter)
            )
        }

        // ---------- 正文 ----------
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentPadding = PaddingValues(
                start = Space.pageGutter,
                end = Space.pageGutter,
                top = Space.s,
                bottom = Space.xl
            ),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            item(key = "title") {
                val titleError = memoTitleError(title.trim())
                OutlinedTextField(
                    value = title,
                    onValueChange = {
                        title = it
                        titleTouched = true
                    },
                    label = { Text("标题（可选）") },
                    placeholder = {
                        Text(memoDerivedTitle(serializeMemoMarkdown(blocks.map { it.block })).ifEmpty { "由正文自动生成" })
                    },
                    singleLine = true,
                    isError = titleError != null,
                    supportingText = titleError?.let { { Text(it) } },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = Space.s)
                )
            }
            itemsIndexed(blocks, key = { _, item -> item.id }) { index, item ->
                EditableBlockRow(
                    block = item,
                    index = index,
                    isFirst = index == 0,
                    focusRequesters = focusRequesters,
                    onValueChange = { handleValueChange(item.id, it) },
                    onFocusChanged = { focused ->
                        if (focused) {
                            focusedId = item.id
                            lastActiveId = item.id
                        } else if (focusedId == item.id) {
                            focusedId = null
                        }
                    },
                    onOpenTable = { id ->
                        val target = blocks.firstOrNull { it.id == id } ?: return@EditableBlockRow
                        tableEditorTarget = TableEditorTarget(
                            id,
                            target.block.table
                                ?: defaultMemoTable()
                        )
                    },
                    onDeleteBlock = ::deleteBlock,
                    onBackspaceAtStart = { handleBackspaceKey(item.id) },
                    onDeleteAtEnd = { handleDeleteKey(item.id) },
                    // 硬件键盘与桌面一致：Ctrl+Z 撤销、Ctrl+Y 重做（软键盘不受影响）
                    onUndoKey = { undo() },
                    onRedoKey = { redo() }
                )
            }
        }

        // ---------- 底部格式工具栏 ----------
        MemoFormatToolbar(
            activeBlock = activeBlock()?.second?.block,
            activeMarks = activeMarks(),
            canUndo = undoStack.isNotEmpty(),
            canRedo = redoStack.isNotEmpty(),
            onUndo = ::undo,
            onRedo = ::redo,
            onBlock = ::onBlockFormat,
            onInline = ::onInlineMark
        )
    }

    // ---------------- 提醒弹层 ----------------

    if (showReminderSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showReminderSheet = false },
            sheetState = sheetState
        ) {
            ReminderSheetContent(
                remindAt = remindAt,
                onRemindAt = ::setRemindAt,
                onPickDate = { showDatePicker = true },
                onPickTime = { showTimePicker = true }
            )
        }
    }

    // ---------------- 删除确认 ----------------

    if (showDeleteConfirm && initial != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除这条备忘？") },
            text = { Text("删除后可在撤销条里恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(initial.id)
                    showDeleteConfirm = false
                    onBack()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            }
        )
    }

    // ---------------- 未保存修改确认 ----------------

    if (showUnsavedConfirm) {
        AlertDialog(
            onDismissRequest = { showUnsavedConfirm = false },
            title = { Text("有未保存的修改") },
            text = { Text("返回会丢弃这些修改。") },
            confirmButton = {
                TextButton(onClick = {
                    showUnsavedConfirm = false
                    onBack()
                }) { Text("放弃", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                    TextButton(onClick = { showUnsavedConfirm = false }) { Text("继续编辑") }
                    TextButton(
                        onClick = {
                            showUnsavedConfirm = false
                            save()
                        },
                        enabled = blocks.isNotEmpty()
                    ) { Text("保存") }
                }
            }
        )
    }

    // ---------------- 日期 / 时间选择 ----------------

    if (showDatePicker) {
        val millis = remindAt ?: defaultRemindMillis()
        val initialDate = LocalDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(millis),
            ZoneId.systemDefault()
        ).toLocalDate().atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli()
        val state = rememberDatePickerState(initialSelectedDateMillis = initialDate)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    val picked = state.selectedDateMillis
                    if (picked != null) {
                        val date = java.time.Instant.ofEpochMilli(picked)
                            .atZone(java.time.ZoneOffset.UTC).toLocalDate()
                        val time = LocalDateTime.ofInstant(
                            java.time.Instant.ofEpochMilli(millis),
                            ZoneId.systemDefault()
                        ).toLocalTime()
                        setRemindAt(
                            date.atTime(time)
                                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                        )
                    }
                    showDatePicker = false
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("取消") }
            }
        ) { DatePicker(state = state) }
    }

    if (showTimePicker) {
        val current = remindAt ?: defaultRemindMillis()
        val ldt = LocalDateTime.ofInstant(
            java.time.Instant.ofEpochMilli(current),
            ZoneId.systemDefault()
        )
        val state = rememberTimePickerState(
            initialHour = ldt.hour,
            initialMinute = ldt.minute,
            is24Hour = true
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    val base = remindAt ?: defaultRemindMillis()
                    val date = LocalDateTime.ofInstant(
                        java.time.Instant.ofEpochMilli(base),
                        ZoneId.systemDefault()
                    ).toLocalDate()
                    setRemindAt(
                        date.atTime(state.hour, state.minute)
                            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                    )
                    showTimePicker = false
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }) { Text("取消") }
            },
            text = { TimePicker(state = state) }
        )
    }

    // ---------------- 表格二级页 ----------------

    tableEditorTarget?.let { target ->
        MemoTableEditor(
            table = target.table,
            onDone = { table ->
                val index = blocks.indexOfFirst { it.id == target.blockId }
                if (index >= 0) {
                    pushUndo(force = true, blockId = target.blockId)
                    blocks[index] = blocks[index].copy(
                        block = blocks[index].block.copy(
                            kind = MemoBlockKind.TABLE,
                            text = "",
                            spans = emptyList(),
                            table = table
                        )
                    )
                    textTouched = true
                    val after = blocks.getOrNull(index + 1)
                    pendingFocusId = after?.id
                }
                tableEditorTarget = null
            },
            onCancel = { tableEditorTarget = null }
        )
    }
}

// ---------------------------------------------------------------------------
// 编辑器状态
// ---------------------------------------------------------------------------

private data class EditorBlock(
    val id: Long,
    val block: MemoBlock,
    val selection: TextRange = TextRange.Zero,
    val composition: TextRange? = null
)

private data class EditorSnapshot(
    val blocks: List<EditorBlock>,
    val focusedId: Long?
)

private data class TableEditorTarget(val blockId: Long, val table: MemoTable)

private fun EditorBlock.isEditable(): Boolean =
    block.kind != MemoBlockKind.TABLE && block.kind != MemoBlockKind.DIVIDER

private fun focusableIndex(blocks: List<EditorBlock>, preferred: Int): Int? {
    if (blocks.isEmpty()) return null
    val start = preferred.coerceIn(0, blocks.lastIndex)
    for (i in start..blocks.lastIndex) if (blocks[i].isEditable()) return i
    for (i in start - 1 downTo 0) if (blocks[i].isEditable()) return i
    return null
}

private fun clipboardMatches(inserted: String, clipboard: String?): Boolean {
    if (clipboard == null || inserted.isEmpty()) return false
    if (clipboard == inserted) return true
    // 部分输入法/剪贴板会保留末尾换行。
    return clipboard.trimEnd() == inserted.trimEnd()
}

// ---------------------------------------------------------------------------
// 块渲染
// ---------------------------------------------------------------------------

@Composable
private fun EditableBlockRow(
    block: EditorBlock,
    index: Int,
    isFirst: Boolean,
    focusRequesters: MutableMap<Long, FocusRequester>,
    onValueChange: (TextFieldValue) -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    onOpenTable: (Long) -> Unit,
    onDeleteBlock: (Long) -> Unit,
    onBackspaceAtStart: () -> Boolean,
    onDeleteAtEnd: () -> Boolean,
    onUndoKey: () -> Unit,
    onRedoKey: () -> Unit
) {
    val focusRequester = remember(block.id) { FocusRequester() }
    val editable = block.isEditable()
    DisposableEffect(block.id, block.block.kind) {
        if (editable) focusRequesters[block.id] = focusRequester
        onDispose {
            if (focusRequesters[block.id] === focusRequester) focusRequesters.remove(block.id)
        }
    }

    val kind = block.block.kind
    Column(
        Modifier
            .fillMaxWidth()
            .padding(
                top = when (kind) {
                    MemoBlockKind.HEADING1 -> 10.dp
                    MemoBlockKind.HEADING2 -> 8.dp
                    MemoBlockKind.HEADING3 -> 6.dp
                    else -> 0.dp
                }
            )
    ) {
        when (kind) {
            MemoBlockKind.CODE -> {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    MemoTextField(
                        block = block,
                        textStyle = TextStyle(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp,
                            lineHeight = 22.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        placeholder = if (block.block.text.isEmpty()) "代码" else null,
                        focusRequester = focusRequester,
                        onValueChange = onValueChange,
                        onFocusChanged = onFocusChanged,
                        onBackspaceAtStart = onBackspaceAtStart,
                        onDeleteAtEnd = onDeleteAtEnd,
                        onUndoKey = onUndoKey,
                        onRedoKey = onRedoKey,
                        modifier = Modifier.padding(horizontal = Space.m, vertical = 10.dp)
                    )
                }
            }

            MemoBlockKind.QUOTE -> {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(IntrinsicSize.Min)
                ) {
                    Box(
                        Modifier
                            .width(3.dp)
                            .fillMaxHeight()
                            .background(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f),
                                RoundedCornerShape(2.dp)
                            )
                    )
                    Spacer(Modifier.width(Space.s))
                    MemoTextField(
                        block = block,
                        textStyle = TextStyle(
                            fontSize = 17.sp,
                            lineHeight = 28.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        ),
                        placeholder = null,
                        focusRequester = focusRequester,
                        onValueChange = onValueChange,
                        onFocusChanged = onFocusChanged,
                        onBackspaceAtStart = onBackspaceAtStart,
                        onDeleteAtEnd = onDeleteAtEnd,
                        onUndoKey = onUndoKey,
                        onRedoKey = onRedoKey,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            MemoBlockKind.BULLET, MemoBlockKind.ORDERED -> {
                Row(Modifier.fillMaxWidth()) {
                    Text(
                        text = if (kind == MemoBlockKind.BULLET) "•" else "${block.block.number}.",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier
                            .width(28.dp)
                            .padding(top = 3.dp)
                    )
                    MemoTextField(
                        block = block,
                        textStyle = TextStyle(
                            fontSize = 17.sp,
                            lineHeight = 28.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        placeholder = null,
                        focusRequester = focusRequester,
                        onValueChange = onValueChange,
                        onFocusChanged = onFocusChanged,
                        onBackspaceAtStart = onBackspaceAtStart,
                        onDeleteAtEnd = onDeleteAtEnd,
                        onUndoKey = onUndoKey,
                        onRedoKey = onRedoKey,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            MemoBlockKind.TABLE -> {
                val table = block.block.table ?: defaultMemoTable()
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = androidx.compose.foundation.BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f)
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    // 头部只是表格块的标题/操作条，压到一行 36dp，把空间让给表格正文。
                    Column(
                        Modifier.padding(
                            start = Space.s,
                            end = Space.s,
                            top = Space.xs,
                            bottom = Space.xs
                        )
                    ) {
                        Row(
                            Modifier.height(36.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "表格",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(Modifier.weight(1f))
                            TextButton(
                                onClick = { onOpenTable(block.id) },
                                contentPadding = PaddingValues(horizontal = Space.s),
                                modifier = Modifier.height(36.dp)
                            ) {
                                Text(
                                    "编辑表格",
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                            IconButton(
                                onClick = { onDeleteBlock(block.id) },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(
                                    Icons.Default.Close,
                                    contentDescription = "删除表格",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        MemoTableReadOnly(table, Modifier.fillMaxWidth())
                    }
                }
            }

            MemoBlockKind.DIVIDER -> {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .height(44.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    HorizontalDivider(
                        modifier = Modifier.weight(1f),
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    IconButton(onClick = { onDeleteBlock(block.id) }) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "删除分隔线",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            else -> {
                val (style, placeholder) = when (kind) {
                    MemoBlockKind.HEADING1 -> headingStyle(1) to "标题 1"
                    MemoBlockKind.HEADING2 -> headingStyle(2) to "标题 2"
                    MemoBlockKind.HEADING3 -> headingStyle(3) to "标题 3"
                    else -> TextStyle(
                        fontSize = 17.sp,
                        lineHeight = 28.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    ) to if (isFirst) "记点什么…" else null
                }
                MemoTextField(
                    block = block,
                    textStyle = style,
                    placeholder = placeholder,
                    focusRequester = focusRequester,
                    onValueChange = onValueChange,
                    onFocusChanged = onFocusChanged,
                    onBackspaceAtStart = onBackspaceAtStart,
                    onDeleteAtEnd = onDeleteAtEnd,
                    onUndoKey = onUndoKey,
                    onRedoKey = onRedoKey,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun headingStyle(level: Int): TextStyle = when (level) {
    1 -> TextStyle(
        fontSize = 26.sp,
        lineHeight = 36.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface
    )
    2 -> TextStyle(
        fontSize = 22.sp,
        lineHeight = 31.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface
    )
    else -> TextStyle(
        fontSize = 18.sp,
        lineHeight = 27.sp,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onSurface
    )
}

@Composable
private fun MemoTextField(
    block: EditorBlock,
    textStyle: TextStyle,
    placeholder: String?,
    focusRequester: FocusRequester,
    onValueChange: (TextFieldValue) -> Unit,
    onFocusChanged: (Boolean) -> Unit,
    onBackspaceAtStart: () -> Boolean,
    onDeleteAtEnd: () -> Boolean,
    onUndoKey: () -> Unit,
    onRedoKey: () -> Unit,
    modifier: Modifier = Modifier
) {
    val codeBackground = MaterialTheme.colorScheme.surfaceContainerHighest
    val annotated = memoInlineAnnotatedString(
        text = block.block.text,
        spans = block.block.spans,
        codeBackground = codeBackground
    )
    BasicTextField(
        value = TextFieldValue(
            annotatedString = annotated,
            selection = block.selection,
            composition = block.composition
        ),
        onValueChange = onValueChange,
        textStyle = textStyle,
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Default),
        maxLines = Int.MAX_VALUE,
        modifier = modifier
            .focusRequester(focusRequester)
            .onFocusChanged { onFocusChanged(it.isFocused) }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                if (event.isCtrlPressed && event.key == Key.Z) {
                    // Ctrl+Shift+Z 是常见重做，不能当成撤销。
                    if (event.isShiftPressed) onRedoKey() else onUndoKey()
                    return@onPreviewKeyEvent true
                }
                if (event.isCtrlPressed && event.key == Key.Y) {
                    onRedoKey()
                    return@onPreviewKeyEvent true
                }
                when (event.key) {
                    Key.Backspace -> onBackspaceAtStart()
                    Key.Delete -> onDeleteAtEnd()
                    else -> false
                }
            },
        decorationBox = { inner ->
            Box {
                if (placeholder != null && block.block.text.isEmpty()) {
                    Text(
                        text = placeholder,
                        style = textStyle.copy(
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
                        )
                    )
                }
                inner()
            }
        }
    )
}

// ---------------------------------------------------------------------------
// 格式工具栏
// ---------------------------------------------------------------------------

@Composable
private fun MemoFormatToolbar(
    activeBlock: MemoBlock?,
    activeMarks: Set<MemoInlineMark>,
    canUndo: Boolean,
    canRedo: Boolean,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onBlock: (MemoBlockKind) -> Unit,
    onInline: (MemoInlineMark) -> Unit
) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = Space.s, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ToolbarButton("↶", active = false, enabled = canUndo, description = "撤销") { onUndo() }
            ToolbarButton("↷", active = false, enabled = canRedo, description = "重做") { onRedo() }
            ToolbarDivider()
            ToolbarButton("H1", activeBlock?.kind == MemoBlockKind.HEADING1, description = "一级标题") {
                onBlock(MemoBlockKind.HEADING1)
            }
            ToolbarButton("H2", activeBlock?.kind == MemoBlockKind.HEADING2, description = "二级标题") {
                onBlock(MemoBlockKind.HEADING2)
            }
            ToolbarButton("H3", activeBlock?.kind == MemoBlockKind.HEADING3, description = "三级标题") {
                onBlock(MemoBlockKind.HEADING3)
            }
            ToolbarButton("H4", activeBlock?.kind == MemoBlockKind.HEADING4, description = "四级标题") {
                onBlock(MemoBlockKind.HEADING4)
            }
            ToolbarButton("H5", activeBlock?.kind == MemoBlockKind.HEADING5, description = "五级标题") {
                onBlock(MemoBlockKind.HEADING5)
            }
            ToolbarButton("H6", activeBlock?.kind == MemoBlockKind.HEADING6, description = "六级标题") {
                onBlock(MemoBlockKind.HEADING6)
            }
            ToolbarDivider()
            ToolbarButton(
                "B",
                active = MemoInlineMark.BOLD in activeMarks,
                bold = true,
                description = "加粗"
            ) { onInline(MemoInlineMark.BOLD) }
            ToolbarButton(
                "I",
                active = MemoInlineMark.ITALIC in activeMarks,
                italic = true,
                description = "斜体"
            ) { onInline(MemoInlineMark.ITALIC) }
            ToolbarButton(
                "‹/›",
                active = MemoInlineMark.CODE in activeMarks,
                description = "行内代码"
            ) { onInline(MemoInlineMark.CODE) }
            ToolbarDivider()
            ToolbarButton("•", activeBlock?.kind == MemoBlockKind.BULLET, description = "无序列表") {
                onBlock(MemoBlockKind.BULLET)
            }
            ToolbarButton("1.", activeBlock?.kind == MemoBlockKind.ORDERED, description = "有序列表") {
                onBlock(MemoBlockKind.ORDERED)
            }
            ToolbarButton("❝", activeBlock?.kind == MemoBlockKind.QUOTE, description = "引用") {
                onBlock(MemoBlockKind.QUOTE)
            }
            ToolbarButton("{ }", activeBlock?.kind == MemoBlockKind.CODE, description = "代码块") {
                onBlock(MemoBlockKind.CODE)
            }
            ToolbarButton("▦", activeBlock?.kind == MemoBlockKind.TABLE, description = "表格") {
                onBlock(MemoBlockKind.TABLE)
            }
            ToolbarButton("―", activeBlock?.kind == MemoBlockKind.DIVIDER, description = "分隔线") {
                onBlock(MemoBlockKind.DIVIDER)
            }
        }
    }
}

@Composable
private fun ToolbarButton(
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    bold: Boolean = false,
    italic: Boolean = false,
    description: String,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .sizeIn(minWidth = 40.dp, minHeight = 40.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (active) MaterialTheme.colorScheme.primaryContainer
                else Color.Transparent
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge.copy(
                fontWeight = if (bold) FontWeight.Bold else FontWeight.Medium,
                fontStyle = if (italic) FontStyle.Italic else FontStyle.Normal,
                color = when {
                    !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
                    active -> MaterialTheme.colorScheme.onPrimaryContainer
                    else -> MaterialTheme.colorScheme.onSurface
                }
            )
        )
    }
}

@Composable
private fun ToolbarDivider() {
    Box(
        Modifier
            .padding(horizontal = 4.dp)
            .width(1.dp)
            .height(22.dp)
            .background(MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
    )
}

// ---------------------------------------------------------------------------
// 提醒弹层
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ReminderSheetContent(
    remindAt: Long?,
    onRemindAt: (Long?) -> Unit,
    onPickDate: () -> Unit,
    onPickTime: () -> Unit
) {
    val today = app.quipo.ui.repeat.LocalToday.current
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.pageGutter)
            .padding(bottom = Space.xxl)
    ) {
        Text(
            "提醒",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(Space.s))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = if (remindAt != null) "已开启" else "不提醒",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = remindAt?.let { formatRemind(it, today) } ?: "打开后可选择日期和时间",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(
                checked = remindAt != null,
                onCheckedChange = { on ->
                    onRemindAt(if (on) defaultRemindMillis() else null)
                }
            )
        }
        if (remindAt != null) {
            Spacer(Modifier.height(Space.m))
            val millis = remindAt
            val ldt = LocalDateTime.ofInstant(
                java.time.Instant.ofEpochMilli(millis),
                ZoneId.systemDefault()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                DateTimePill(
                    label = "%d月%d日 %s".format(
                        ldt.monthValue,
                        ldt.dayOfMonth,
                        weekdayLabel(ldt.dayOfWeek.value)
                    ),
                    modifier = Modifier.weight(1.4f),
                    onClick = onPickDate
                )
                DateTimePill(
                    label = "%02d:%02d".format(ldt.hour, ldt.minute),
                    modifier = Modifier.weight(1f),
                    onClick = onPickTime
                )
            }
        }
    }
}

/** 默认提醒：一小时后。 */
private fun defaultRemindMillis(): Long = System.currentTimeMillis() + 3600_000L

/** 日期 / 时间的小胶囊，点开各自的对话框。 */
@Composable
private fun DateTimePill(
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier.height(44.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

private fun weekdayLabel(dayOfWeek: Int): String =
    listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")[dayOfWeek - 1]

/** 底部那行文字：今天/明天/具体日期 + 时间。 */
private fun formatRemind(millis: Long, today: LocalDate): String {
    val ldt = LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(millis), ZoneId.systemDefault())
    val day = when (ldt.toLocalDate()) {
        today -> "今天"
        today.plusDays(1) -> "明天"
        today.minusDays(1) -> "昨天"
        else -> "%d月%d日".format(ldt.monthValue, ldt.dayOfMonth)
    }
    return "%s %02d:%02d".format(day, ldt.hour, ldt.minute)
}
