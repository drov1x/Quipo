package app.quipo.ui.memo

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.quipo.data.Habit
import app.quipo.data.Memo
import app.quipo.domain.formatMinuteOfDay
import app.quipo.ui.settings.Chip
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space
import java.time.LocalDate

/** 新建 / 编辑习惯。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HabitEditorScreen(
    initial: Habit?,
    onSave: (Habit) -> Unit,
    onDelete: (Long) -> Unit,
    onBack: () -> Unit
) {
    val today = app.quipo.ui.repeat.LocalToday.current
    var name by remember { mutableStateOf(initial?.name.orEmpty()) }
    var colorIndex by remember { mutableStateOf(initial?.colorIndex ?: 0) }
    var remindMinute by remember { mutableStateOf(initial?.remindMinute) }
    var repeatType by remember { mutableStateOf(initial?.repeatType ?: Habit.REPEAT_WEEKLY) }
    var weekdays by remember { mutableStateOf(initial?.weekdays ?: Habit.ALL_WEEKDAYS) }
    var intervalDays by remember { mutableStateOf(initial?.intervalDays ?: 2) }
    var showTimePicker by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showDiscardConfirm by remember { mutableStateOf(false) }
    var exitApproved by remember { mutableStateOf(false) }
    /** 非空 = 用户点了停用/启用，但还有未保存编辑，等待确认后再执行。 */
    var pendingArchive by remember { mutableStateOf<Boolean?>(null) }

    /*
     * 编辑已有习惯时，habits 流可能晚于本页到达（冷启动/进程恢复）。
     * 按 initial.id 变化回填一次；用户已经动过的字段不覆盖，避免把正在输入的内容冲掉。
     */
    var nameTouched by remember { mutableStateOf(false) }
    var colorTouched by remember { mutableStateOf(false) }
    var remindTouched by remember { mutableStateOf(false) }
    var repeatTypeTouched by remember { mutableStateOf(false) }
    var weekdaysTouched by remember { mutableStateOf(false) }
    var intervalDaysTouched by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf(initial?.note.orEmpty()) }
    var noteTouched by remember { mutableStateOf(false) }
    var syncedId by remember { mutableStateOf(initial?.id) }
    LaunchedEffect(initial?.id) {
        val loaded = initial ?: return@LaunchedEffect
        if (syncedId == loaded.id) return@LaunchedEffect
        syncedId = loaded.id
        if (!nameTouched) name = loaded.name
        if (!colorTouched) colorIndex = loaded.colorIndex
        if (!remindTouched) remindMinute = loaded.remindMinute
        if (!repeatTypeTouched) repeatType = loaded.repeatType
        if (!weekdaysTouched) weekdays = loaded.weekdays
        if (!intervalDaysTouched) intervalDays = loaded.intervalDays
        if (!noteTouched) note = loaded.note
    }

    // 与保存口径一致：按 trim 后的码点计数（M-U05-18），尾随空白不算字符。
    val trimmedNote = note.trim()
    val noteLength = trimmedNote.codePointCount(0, trimmedNote.length)
    val noteInvalid = trimmedNote.any { it != '\n' && it != '\t' && it.isISOControl() }
    val noteError = when {
        noteLength > 1000 -> "备注不能超过 1000 个字符"
        noteInvalid -> "备注不能包含控制字符"
        else -> null
    }

    val currentEditState = HabitEditState(
        name = name,
        note = note,
        colorIndex = colorIndex,
        remindMinute = remindMinute,
        repeatType = repeatType,
        weekdays = weekdays,
        intervalDays = intervalDays
    )
    // 基线只在打开页面（或晚到的 initial 换 id）时快照，重组不刷新。
    val baselineEditState = remember(initial?.id) {
        HabitEditState.from(
            initial ?: Habit(name = "", startEpochDay = today.toEpochDay())
        )
    }
    val dirty = isHabitEditDirty(baselineEditState, currentEditState)
    val canSave = name.isNotBlank() && noteError == null

    fun buildHabit(): Habit = (initial ?: Habit(
        name = name,
        startEpochDay = today.toEpochDay()
    )).copy(
        name = name.trim(),
        colorIndex = colorIndex,
        remindMinute = remindMinute,
        repeatType = repeatType,
        weekdays = weekdays,
        intervalDays = intervalDays,
        note = note.trim()
    )

    fun requestSave() {
        if (!canSave) return
        onSave(buildHabit())
        exitApproved = true
        onBack()
    }

    fun requestBack() {
        if (shouldConfirmHabitExit(dirty, exitApproved)) showDiscardConfirm = true else onBack()
    }

    fun applyArchive(targetArchived: Boolean) {
        val base = initial ?: return
        onSave(base.copy(archived = targetArchived))
        exitApproved = true
        onBack()
    }

    BackHandler(enabled = !showDiscardConfirm && pendingArchive == null) { requestBack() }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.s, end = Space.pageGutter, top = Space.pageTop),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = { requestBack() }) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                text = if (initial == null) "新建习惯" else "编辑习惯",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.pageGutter)
        ) {
            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    nameTouched = true
                },
                label = { Text("名称") },
                placeholder = { Text("比如 阅读 30 分钟") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(Space.m))
            OutlinedTextField(
                value = note,
                onValueChange = {
                    note = it
                    noteTouched = true
                },
                label = { Text("备注（可选）") },
                placeholder = { Text("写点说明，不会影响打卡和统计") },
                minLines = 2,
                maxLines = 6,
                isError = noteError != null,
                supportingText = {
                    Text(noteError ?: "$noteLength / 1000")
                },
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(Space.m))
            SectionText("颜色")
            Spacer(Modifier.height(Space.xs))
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                // 每行 6 个：色块视觉仍是 28dp，但每格可点区域 44dp（无障碍最小触控尺寸）
                ListPalette.colors.indices.chunked(6).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                        row.forEach { index ->
                            HabitColorSwatch(
                                index = index,
                                selected = index == colorIndex,
                                onClick = {
                                    colorIndex = index
                                    colorTouched = true
                                }
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(Space.l))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionText("提醒时间")
                    Text(
                        text = remindMinute?.let { formatMinuteOfDay(it) } ?: "不提醒",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = remindMinute != null,
                    onCheckedChange = { on ->
                        remindMinute = if (on) 8 * 60 else null
                        remindTouched = true
                        if (on) showTimePicker = true
                    }
                )
                if (remindMinute != null) {
                    TextButton(onClick = { showTimePicker = true }) { Text("改时间") }
                }
            }

            Spacer(Modifier.height(Space.l))
            SectionText("重复")
            Spacer(Modifier.height(Space.xs))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                Chip("每周固定几天", repeatType == Habit.REPEAT_WEEKLY) {
                    repeatType = Habit.REPEAT_WEEKLY
                    repeatTypeTouched = true
                }
                Chip("每隔 N 天", repeatType == Habit.REPEAT_INTERVAL) {
                    repeatType = Habit.REPEAT_INTERVAL
                    repeatTypeTouched = true
                }
            }

            Spacer(Modifier.height(Space.m))
            if (repeatType == Habit.REPEAT_WEEKLY) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Space.xxs)
                ) {
                    listOf("一", "二", "三", "四", "五", "六", "日").forEachIndexed { index, label ->
                        val on = (weekdays shr index) and 1 == 1
                        // 每格 44dp 高、宽度均分整行（360dp 屏约 45dp）；视觉圆 36dp
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .height(44.dp)
                                .selectable(
                                    selected = on,
                                    role = Role.Checkbox,
                                    onClick = {
                                        weekdays = if (on) weekdays and (1 shl index).inv()
                                        else weekdays or (1 shl index)
                                        weekdaysTouched = true
                                    }
                                )
                                .semantics { contentDescription = "周$label" },
                            contentAlignment = Alignment.Center
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = if (on) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.size(36.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = if (on) MaterialTheme.colorScheme.onPrimaryContainer
                                        else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "每隔",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.width(Space.s))
                    Stepper(intervalDays) {
                        intervalDays = (it).coerceIn(1, 90)
                        intervalDaysTouched = true
                    }
                    Spacer(Modifier.width(Space.s))
                    Text(
                        text = "天",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Spacer(Modifier.height(Space.l))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionText("开始日")
                Spacer(Modifier.width(Space.s))
                val startEpochDay = initial?.startEpochDay ?: today.toEpochDay()
                Text(
                    text = if (startEpochDay > 0) {
                        LocalDate.ofEpochDay(startEpochDay).let {
                            "${it.year}年${it.monthValue}月${it.dayOfMonth}日"
                        }
                    } else {
                        "未记录"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = "只读；重复计划从这天算起，编辑不会改动它。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(Space.xl))
            Button(
                onClick = { requestSave() },
                enabled = canSave,
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) { Text("保存") }

            if (initial != null) {
                Spacer(Modifier.height(Space.s))
                TextButton(
                    onClick = {
                        val target = !initial.archived
                        // 有未保存编辑时先走安全确认，不能静默丢弃。
                        if (dirty) pendingArchive = target else applyArchive(target)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (initial.archived) "启用这个习惯" else "停用这个习惯（保留打卡记录）")
                }
                TextButton(
                    onClick = { showDeleteConfirm = true },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("删除这个习惯", color = MaterialTheme.colorScheme.error) }
            }

            Spacer(Modifier.height(Space.listBottom))
        }
    }

    if (showTimePicker) {
        val state = rememberTimePickerState(
            initialHour = (remindMinute ?: 8 * 60) / 60,
            initialMinute = (remindMinute ?: 8 * 60) % 60,
            is24Hour = true
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    remindMinute = state.hour * 60 + state.minute
                    remindTouched = true
                    showTimePicker = false
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }) { Text("取消") }
            },
            text = { TimePicker(state = state) }
        )
    }

    if (showDeleteConfirm && initial != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text("删除这个习惯？") },
            text = { Text("「${initial.name}」的历史打卡记录也会一并删除；删除后可在撤销条里整体恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    showDeleteConfirm = false
                    onDelete(initial.id)
                    exitApproved = true
                    onBack()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) { Text("取消") }
            }
        )
    }

    if (showDiscardConfirm) {
        val keepEditingFocus = remember { FocusRequester() }
        // 危险确认默认焦点放在安全项（继续编辑），避免直接回车丢弃修改。
        LaunchedEffect(Unit) { keepEditingFocus.requestFocus() }
        AlertDialog(
            onDismissRequest = { showDiscardConfirm = false },
            title = { Text("有未保存的修改") },
            text = { Text("返回会丢弃这些修改。") },
            confirmButton = {
                TextButton(onClick = {
                    showDiscardConfirm = false
                    exitApproved = true
                    onBack()
                }) {
                    Text("放弃修改", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                    TextButton(
                        onClick = { showDiscardConfirm = false },
                        modifier = Modifier.focusRequester(keepEditingFocus)
                    ) { Text("继续编辑") }
                    TextButton(
                        onClick = {
                            showDiscardConfirm = false
                            requestSave()
                        },
                        enabled = canSave
                    ) { Text("保存") }
                }
            }
        )
    }

    pendingArchive?.let { targetArchived ->
        val keepEditingFocus = remember { FocusRequester() }
        // 与返回确认同一安全规则：默认焦点在“继续编辑”，不直接丢修改。
        LaunchedEffect(Unit) { keepEditingFocus.requestFocus() }
        AlertDialog(
            onDismissRequest = { pendingArchive = null },
            title = { Text("有未保存的修改") },
            text = {
                Text(
                    if (targetArchived) "停用会丢弃这些修改；历史打卡记录仍会保留。"
                    else "启用会丢弃这些修改。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingArchive = null
                    applyArchive(targetArchived)
                }) {
                    Text(
                        if (targetArchived) "放弃并停用" else "放弃并启用",
                        color = MaterialTheme.colorScheme.error
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingArchive = null },
                    modifier = Modifier.focusRequester(keepEditingFocus)
                ) { Text("继续编辑") }
            }
        )
    }
}

/** 习惯配色色块：视觉 28dp，可点区域 44dp。 */
@Composable
private fun HabitColorSwatch(index: Int, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = "颜色 ${index + 1}" },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .background(ListPalette.color(index), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Text(
                    "✓",
                    color = ListPalette.textOn(index),
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
    }
}

@Composable
private fun SectionText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurface
    )
}

@Composable
private fun Stepper(value: Int, onChange: (Int) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        StepperButton("−", contentDescription = "减少天数") { onChange(value - 1) }
        Text(
            text = "$value",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = Space.m)
        )
        StepperButton("+", contentDescription = "增加天数") { onChange(value + 1) }
    }
}

/** 步进按钮：视觉 36dp 圆，可点区域 44dp。 */
@Composable
private fun StepperButton(text: String, contentDescription: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(CircleShape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(36.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
    }
}
