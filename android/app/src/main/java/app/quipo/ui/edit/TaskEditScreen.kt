package app.quipo.ui.edit

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.RepeatRule
import app.quipo.data.Task
import app.quipo.data.TaskList
import app.quipo.domain.DateLabels
import app.quipo.domain.Quadrant
import app.quipo.ui.components.QuadrantBadge
import app.quipo.ui.components.quadrantColors
import app.quipo.ui.repeat.LocalToday
import app.quipo.ui.repeat.RepeatCardInfo
import app.quipo.ui.repeat.RepeatDraft
import app.quipo.ui.repeat.RepeatFormat
import app.quipo.ui.settings.Chip
import app.quipo.ui.theme.ButtonShape
import app.quipo.ui.theme.ButtonRole
import app.quipo.ui.theme.ButtonTokens
import app.quipo.ui.theme.InputTokens
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.SelectedTokens
import app.quipo.ui.theme.Space
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneOffset

/**
 * 新建 / 编辑日程。
 *
 * 结构原则：一个分组 = 一个 SectionTitle + 若干控件；分组内 8dp，分组间 24dp。
 * 保存按钮固定在底部（Scaffold bottomBar），不再出现"右上角 + 底部"两个入口。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskEditScreen(
    task: Task?,
    lists: List<TaskList> = emptyList(),
    defaultList: TaskList? = null,
    /** 该任务的重复期数信息（停止/关闭重复确认用）；新建或普通任务为 EMPTY。 */
    repeatInfo: RepeatCardInfo = RepeatCardInfo.EMPTY,
    /**
     * 新建时希望任务落到哪一天：月视图传「选中日期」，我的一天传「当前查看日期」。
     * 仅当它是「非今天」时影响默认时间（落到当天 09:00），见 [defaultDue]；
     * 编辑已有任务、今天新建或「全部 / 清单」等入口传 null（默认下一个整点）。
     */
    targetDate: LocalDate? = null,
    onBack: () -> Unit,
    onSave: (Task) -> Unit
) {
    val key = task?.id ?: 0L

    // 初始快照：只算一次，之后重组不会刷新基线（脏确认靠它与当前值比较）。
    val initialDueAt = remember(key) { task?.dueAt ?: defaultDue(targetDate = targetDate) }
    val initialRepeatDraft = remember(key) { RepeatFormat.draftOf(task) }
    val initialRangeEnd = remember(key) {
        task?.endAt ?: TimeRangeLayout.defaultEnd(initialDueAt)
    }

    var title by remember(key) { mutableStateOf(task?.title.orEmpty()) }
    var notes by remember(key) { mutableStateOf(task?.notes.orEmpty()) }
    var dueAt by remember(key) { mutableLongStateOf(initialDueAt) }
    var listId by remember(key) { mutableStateOf(task?.listId ?: defaultList?.id) }
    var listName by remember(key) {
        mutableStateOf(
            if (task != null && task.listId == null) INBOX_NAME
            else task?.listName ?: defaultList?.name ?: INBOX_NAME
        )
    }
    var showListMenu by remember { mutableStateOf(false) }
    var important by remember(key) { mutableStateOf(task?.important ?: false) }
    var urgent by remember(key) { mutableStateOf(task?.urgent ?: false) }
    var reminder by remember(key) { mutableIntStateOf(task?.reminderMinutes ?: 10) }
    var duration by remember(key) { mutableIntStateOf(task?.durationMinutes ?: 25) }

    // ---------------- 重复日程（toPC.md §1/§7） ----------------
    val today = LocalToday.current
    val todayEpochDay = today.toEpochDay()
    var repeatDraft by remember(key) { mutableStateOf(initialRepeatDraft) }
    // 关闭重复 = 停止重复：先确认再保存（不能把开关状态先落库）。
    var showStopRepeatConfirm by remember(key) { mutableStateOf(false) }

    var dateTarget by remember { mutableStateOf(TimeTarget.NONE) }
    var pickerTarget by remember { mutableStateOf(TimeTarget.NONE) }
    // 一个日程可以有「时间点」和（可选的）「开始~结束」区间
    var showRange by remember(key) { mutableStateOf(task?.startAt != null) }
    // 用户手动改过区间之后就不再自动跟随上面的时间点
    var rangeTouched by remember(key) { mutableStateOf(task?.startAt != null) }
    var rangeEnd by remember(key) { mutableLongStateOf(initialRangeEnd) }

    // 区间默认从上面的时间点起算一小时：18:00 → 18:00–19:00
    LaunchedEffect(dueAt, showRange, rangeTouched) {
        if (showRange && !rangeTouched) {
            rangeEnd = TimeRangeLayout.defaultEnd(dueAt)
        }
    }
    var showCustomReminder by remember { mutableStateOf(false) }
    var customReminderInput by remember { mutableStateOf("") }
    var customReminderTouched by remember { mutableStateOf(false) }

    // 脏确认：与“保存后会写回的值”比较；区间关闭时起止不参与。
    val initialState = remember(key) {
        TaskEditState(
            title = task?.title.orEmpty(),
            notes = task?.notes.orEmpty(),
            dueAt = initialDueAt,
            listId = task?.listId ?: defaultList?.id,
            important = task?.important ?: false,
            urgent = task?.urgent ?: false,
            reminderMinutes = task?.reminderMinutes ?: 10,
            durationMinutes = task?.durationMinutes ?: 25,
            repeat = initialRepeatDraft,
            rangeEnabled = task?.startAt != null,
            rangeEnd = initialRangeEnd
        )
    }
    val currentState = TaskEditState(
        title = title,
        notes = notes,
        dueAt = dueAt,
        listId = listId,
        important = important,
        urgent = urgent,
        reminderMinutes = reminder,
        durationMinutes = duration,
        repeat = repeatDraft,
        rangeEnabled = showRange,
        rangeEnd = rangeEnd
    )
    val dirty = isTaskEditDirty(initialState, currentState)
    var showDiscardConfirm by remember { mutableStateOf(false) }
    // 保存成功/确认放弃后不再二次拦截。
    var exitApproved by remember { mutableStateOf(false) }

    // 当前活动期（这一期）的本地日期：新任务就是当前 due；重复任务的任务行镜像最早 PENDING。
    val anchorEpochDay = DateLabels.toDate(dueAt).toEpochDay()
    // 规则变化时核心会把生效日重新锚定为今天，此时截止日期也必须 ≥ 今天（避免保存时被核心拒绝）。
    val repeatReanchors = RepeatFormat.willReanchor(task, repeatDraft, dueAt)
    // 与核心一致：截止日不得早于当前活动期，也不得早于规则生效日；会重新锚定时生效日就是今天。
    val repeatAnchor = maxOf(anchorEpochDay, task?.repeatEffectiveEpochDay ?: Long.MIN_VALUE)
    val repeatError = RepeatFormat.validationError(
        repeatDraft,
        RepeatFormat.validationAnchor(repeatAnchor, todayEpochDay, repeatReanchors)
    )
    // D2：结束时间必须严格晚于开始时间（服务层 TaskRepository 会再校验一次）。
    val rangeError = TimeRangeLayout.validationError(dueAt, rangeEnd, showRange)
    val canSave = title.isNotBlank() && repeatError == null && rangeError == null
    val currentQuadrant = Quadrant.of(important, urgent)

    fun buildTask(): Task {
        val base = task ?: Task(title = "")
        val edited = base.copy(
            title = title.trim(),
            notes = notes.trim(),
            dueAt = dueAt,
            startAt = if (showRange) dueAt else null,
            endAt = if (showRange) rangeEnd else null,
            listId = listId,
            listName = listName,
            important = important,
            urgent = urgent,
            reminderMinutes = reminder,
            durationMinutes = duration
        )
        return RepeatFormat.applyDraft(edited, repeatDraft, todayEpochDay)
    }

    /** 保存入口：关闭重复时先确认，其余直接保存。 */
    fun requestSave() {
        if (!canSave) return
        val updated = buildTask()
        if (RepeatFormat.turnsRepeatOff(task, updated)) {
            showStopRepeatConfirm = true
        } else {
            exitApproved = true
            onSave(updated)
        }
    }

    /** 返回入口（顶栏/系统返回）：有未保存改动先确认。 */
    fun requestExit() {
        if (shouldConfirmExit(dirty, exitApproved)) showDiscardConfirm = true else onBack()
    }

    // 日期/时间选择器、提醒弹窗等自己处理返回；其余情况统一走脏确认。
    BackHandler(
        enabled = dateTarget == TimeTarget.NONE &&
            pickerTarget == TimeTarget.NONE &&
            !showCustomReminder &&
            !showStopRepeatConfirm &&
            !showDiscardConfirm
    ) { requestExit() }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = if (task == null) "新建日程" else "编辑日程",
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = { requestExit() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.background) {
                Column {
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant
                    )
                    // 校验错误固定在保存栏上方：任何滚动位置都可见，也不会盖住输入控件。
                    if (repeatError != null || rangeError != null) {
                        Text(
                            text = repeatError ?: rangeError.orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(
                                start = Space.pageGutter,
                                end = Space.pageGutter,
                                top = Space.s
                            )
                        )
                    }
                    Box(Modifier.padding(horizontal = Space.pageGutter, vertical = Space.m)) {
                        val saveSpec = ButtonTokens.spec(ButtonRole.Primary)
                        val saveColors = ButtonTokens.colors(ButtonRole.Primary)
                        Button(
                            onClick = { requestSave() },
                            enabled = canSave,
                            shape = RoundedCornerShape(saveSpec.corner),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = saveColors.container,
                                contentColor = saveColors.content
                            ),
                            modifier = Modifier.fillMaxWidth().height(saveSpec.minHeight)
                        ) { Text("保存日程") }
                    }
                }
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(Space.pageGutter)
        ) {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text("标题") },
                placeholder = { Text("例如：写周报") },
                singleLine = true,
                shape = RoundedCornerShape(InputTokens.corner),
                modifier = Modifier.fillMaxWidth()
            )

            Group(title = "安排时间") {
                // 起行：开始日期 + 开始时间
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = { dateTarget = TimeTarget.DUE },
                        shape = ButtonShape,
                        modifier = Modifier
                            .weight(1f)
                            .height(Space.buttonHeight)
                            .semantics {
                                contentDescription =
                                    "开始日期 ${DateLabels.dayTitle(DateLabels.toDate(dueAt), today)}"
                            }
                    ) {
                        Text(DateLabels.dayTitle(DateLabels.toDate(dueAt), today))
                    }
                    Spacer(Modifier.width(Space.s))
                    OutlinedButton(
                        onClick = { pickerTarget = TimeTarget.DUE },
                        shape = ButtonShape,
                        modifier = Modifier
                            .width(TimeRangeLayout.timeColumnWidth)
                            .height(Space.buttonHeight)
                            .semantics { contentDescription = "开始时间 ${DateLabels.time(dueAt)}" }
                    ) {
                        Text(DateLabels.time(dueAt))
                    }
                }

                if (showRange) {
                    // 连接行：独立的居中行，`~` 旋转 90° 竖放，表示同一件事的起止。
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(TimeRangeLayout.connectorHeight),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "~",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                            modifier = Modifier.rotate(90f)
                        )
                    }
                    // 止行：结束日期 + 结束时间（与起行同样的 weight/固定宽，严格对齐）。
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(
                            onClick = { dateTarget = TimeTarget.RANGE_END },
                            shape = ButtonShape,
                            modifier = Modifier
                                .weight(1f)
                                .height(Space.buttonHeight)
                                .semantics {
                                    contentDescription =
                                        "结束日期 ${DateLabels.dayTitle(DateLabels.toDate(rangeEnd), today)}"
                                }
                        ) {
                            Text(DateLabels.dayTitle(DateLabels.toDate(rangeEnd), today))
                        }
                        Spacer(Modifier.width(Space.s))
                        OutlinedButton(
                            onClick = { pickerTarget = TimeTarget.RANGE_END },
                            shape = ButtonShape,
                            modifier = Modifier
                                .width(TimeRangeLayout.timeColumnWidth)
                                .height(Space.buttonHeight)
                                .semantics { contentDescription = "结束时间 ${DateLabels.time(rangeEnd)}" }
                        ) {
                            Text(DateLabels.time(rangeEnd))
                        }
                    }
                    // 收起区间的 ×：与未展开时的 + 同一个右下角位置（独立右对齐动作位），
                    // 不塞回结束行，起止两行才能继续等宽。
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        IconButton(
                            onClick = {
                                showRange = false
                                // 重新打开时回到“开始 + 1h”，不沿用被删区间的旧结束值。
                                rangeTouched = false
                            },
                            modifier = Modifier
                                .size(TimeRangeLayout.minimumTouchTarget)
                                .semantics {
                                    contentDescription =
                                        TimeRangeLayout.rangeActionDescription(showRange)
                                }
                        ) {
                            Text(
                                text = "×",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    // 小小的、扁平的、淡化过的「+」：点开才出现时间段
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        Box(
                            modifier = Modifier
                                // 视觉仍是小号「+」；触控盒与 × 一致（48dp），右缘和中心都对齐。
                                .size(TimeRangeLayout.minimumTouchTarget)
                                .clip(androidx.compose.foundation.shape.CircleShape)
                                .semantics {
                                    contentDescription =
                                        TimeRangeLayout.rangeActionDescription(showRange)
                                }
                                .clickable { showRange = true },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "+",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                            )
                        }
                    }
                }
            }

            // ---------------- 重复 ----------------
            Group(title = "重复") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = if (repeatDraft.enabled) "重复日程" else "不重复",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "开启后按规则自动生成下一期",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = repeatDraft.enabled,
                        // 首次打开：第一期锚定当前 due 的本地日期（核心按当前任务日期建第 1 期）。
                        // 关闭时保留草稿里的其它字段，误关再开不用重填；保存时才会按「停止重复」处理。
                        onCheckedChange = { on -> repeatDraft = repeatDraft.copy(enabled = on) }
                    )
                }

                if (repeatDraft.enabled) {
                    Spacer(Modifier.height(Space.s))
                    Text(
                        text = "第一期：${DateLabels.dayTitle(DateLabels.toDate(dueAt), today)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(Modifier.height(Space.m))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Chip(
                            label = "每周固定几天",
                            selected = repeatDraft.mode == RepeatRule.MODE_WEEKLY
                        ) {
                            repeatDraft = repeatDraft.copy(mode = RepeatRule.MODE_WEEKLY)
                        }
                        Chip(
                            label = "每隔 N 天",
                            selected = repeatDraft.mode == RepeatRule.MODE_INTERVAL
                        ) {
                            repeatDraft = repeatDraft.copy(mode = RepeatRule.MODE_INTERVAL)
                        }
                    }

                    Spacer(Modifier.height(Space.m))
                    if (repeatDraft.mode == RepeatRule.MODE_WEEKLY) {
                        WeekdayPicker(
                            weekdays = repeatDraft.weekdays,
                            onToggle = { index ->
                                repeatDraft = repeatDraft.copy(
                                    weekdays = RepeatFormat.toggleWeekday(repeatDraft.weekdays, index)
                                )
                            }
                        )
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "每隔",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(Modifier.width(Space.s))
                            IntervalStepper(
                                value = repeatDraft.intervalDays,
                                onChange = { days ->
                                    repeatDraft = repeatDraft.copy(
                                        intervalDays = days.coerceIn(
                                            RepeatFormat.minIntervalDays,
                                            RepeatFormat.maxIntervalDays
                                        )
                                    )
                                }
                            )
                            Spacer(Modifier.width(Space.s))
                            Text(
                                text = "天",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    Spacer(Modifier.height(Space.m))
                    Text(
                        text = "结束条件",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(Space.xs))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        Chip(
                            label = "永不结束",
                            selected = repeatDraft.endEpochDay == null
                        ) {
                            repeatDraft = repeatDraft.copy(endEpochDay = null)
                        }
                        Chip(
                            label = "截止日期",
                            selected = repeatDraft.endEpochDay != null
                        ) {
                            if (repeatDraft.endEpochDay == null) {
                                repeatDraft = repeatDraft.copy(
                                    endEpochDay = maxOf(anchorEpochDay, todayEpochDay)
                                )
                            }
                        }
                    }
                    repeatDraft.endEpochDay?.let { end ->
                        Spacer(Modifier.height(Space.s))
                        OutlinedButton(
                            onClick = { dateTarget = TimeTarget.REPEAT_END },
                            shape = ButtonShape
                        ) {
                            Text("截止到 ${RepeatFormat.formatDate(end)}（含当天）")
                        }
                    }

                    Spacer(Modifier.height(Space.m))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "逾期自动跳过",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = if (repeatDraft.autoSkipOverdue) {
                                    "不积压逾期日程，只保留最新一期"
                                } else {
                                    "错过的日程会累积；完成后可以选择全部跳过。"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = repeatDraft.autoSkipOverdue,
                            onCheckedChange = { repeatDraft = repeatDraft.copy(autoSkipOverdue = it) }
                        )
                    }

                }
            }

            Group(
                title = "优先级"
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        QuadrantOption(
                            quadrant = Quadrant.Q1,
                            selected = currentQuadrant == Quadrant.Q1,
                            modifier = Modifier.weight(1f)
                        ) {
                            important = true; urgent = true
                        }
                        QuadrantOption(
                            quadrant = Quadrant.Q2,
                            selected = currentQuadrant == Quadrant.Q2,
                            modifier = Modifier.weight(1f)
                        ) {
                            important = true; urgent = false
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        QuadrantOption(
                            quadrant = Quadrant.Q3,
                            selected = currentQuadrant == Quadrant.Q3,
                            modifier = Modifier.weight(1f)
                        ) {
                            important = false; urgent = true
                        }
                        QuadrantOption(
                            quadrant = Quadrant.Q4,
                            selected = currentQuadrant == Quadrant.Q4,
                            modifier = Modifier.weight(1f)
                        ) {
                            important = false; urgent = false
                        }
                    }
                }
            }

            Group(title = "清单") {
                Box {
                    Surface(
                        onClick = { showListMenu = true },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(InputTokens.corner),
                        color = InputTokens.containerColor(),
                        // K12：无边框在浅色/深色下都看不清，统一 1dp outlineVariant。
                        border = BorderStroke(
                            InputTokens.border,
                            MaterialTheme.colorScheme.outlineVariant
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = listName,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = "▾",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
                    val selectedContainer = SelectedTokens.container(
                        accent = MaterialTheme.colorScheme.primary,
                        surface = MaterialTheme.colorScheme.surfaceContainerLow,
                        dark = dark
                    )
                    val selectedContent =
                        SelectedTokens.content(MaterialTheme.colorScheme.primary, selectedContainer)
                    DropdownMenu(
                        expanded = showListMenu,
                        onDismissRequest = { showListMenu = false },
                        // 长清单限高滚动；DropdownMenu 自带 verticalScroll。
                        modifier = Modifier.heightIn(max = 320.dp),
                        shape = RoundedCornerShape(InputTokens.corner),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(
                            InputTokens.border,
                            MaterialTheme.colorScheme.outlineVariant
                        )
                    ) {
                        listMenuOptions(lists, listId).forEach { option ->
                            DropdownMenuItem(
                                modifier = if (option.selected) {
                                    Modifier.background(selectedContainer)
                                } else {
                                    Modifier
                                },
                                text = {
                                    Text(
                                        text = option.name,
                                        fontWeight = if (option.selected) FontWeight.SemiBold
                                        else FontWeight.Normal
                                    )
                                },
                                leadingIcon = {
                                    Box(
                                        Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(
                                                option.colorIndex?.let(ListPalette::color)
                                                    ?: MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                    )
                                },
                                trailingIcon = if (option.selected) {
                                    {
                                        Text(
                                            text = "✓",
                                            style = MaterialTheme.typography.labelLarge,
                                            color = selectedContent
                                        )
                                    }
                                } else {
                                    null
                                },
                                onClick = {
                                    listId = option.id
                                    listName = option.id?.let { id ->
                                        lists.firstOrNull { it.id == id }?.name
                                    } ?: INBOX_NAME
                                    showListMenu = false
                                }
                            )
                        }
                    }
                }
            }

            Group(title = "提醒") {
                Column(verticalArrangement = Arrangement.spacedBy(Space.s)) {
                    // 横向铺开的预设；「自定义」放最前，首屏就能看到（K13）。
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        item {
                            val isCustom = reminderPresets.none { it.minutes == reminder }
                            FilterChip(
                                selected = isCustom,
                                onClick = {
                                    customReminderInput = if (reminder > 0) reminder.toString() else ""
                                    customReminderTouched = false
                                    showCustomReminder = true
                                },
                                label = {
                                    Text(
                                        if (isCustom) ReminderOptions.customChipLabel(reminder)
                                        else "自定义"
                                    )
                                },
                                shape = MaterialTheme.shapes.small,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            )
                        }
                        items(reminderPresets) { preset ->
                            FilterChip(
                                // 预设命中时预设选中、自定义不选中，避免双选。
                                selected = reminder == preset.minutes,
                                onClick = { reminder = preset.minutes },
                                label = { Text(preset.label) },
                                shape = MaterialTheme.shapes.small,
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                                    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            )
                        }
                    }
                    Text(
                        text = when {
                            reminder < 0 ->
                                "不提醒 · 如需提醒，请选择提前时间，并到「设置 → 提醒」开启"
                            else ->
                                "${reminderLabel(reminder)} · 请到「设置 → 提醒」确认已开启提醒并允许通知"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Group(title = "备注") {
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    placeholder = { Text("补充说明…") },
                    minLines = 4,
                    shape = RoundedCornerShape(InputTokens.corner),
                    modifier = Modifier.fillMaxWidth()
                )
            }

            Spacer(Modifier.height(Space.xxl))
        }
    }

    if (dateTarget != TimeTarget.NONE) {
        val currentMillis = when (dateTarget) {
            TimeTarget.DUE -> dueAt
            TimeTarget.RANGE_END -> rangeEnd
            TimeTarget.REPEAT_END -> repeatDraft.endEpochDay
                ?.let { LocalDate.ofEpochDay(it).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }
                ?: dueAt
            TimeTarget.NONE -> dueAt
        }
        val initialMillis = DateLabels.toDate(currentMillis)
            .atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val pickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { dateTarget = TimeTarget.NONE },
            confirmButton = {
                TextButton(onClick = {
                    val picked = pickerState.selectedDateMillis
                    if (picked != null) {
                        val date = Instant.ofEpochMilli(picked).atZone(ZoneOffset.UTC).toLocalDate()
                        val time = DateLabels.toDateTime(currentMillis).toLocalTime()
                        val newMillis = DateLabels.toMillis(LocalDateTime.of(date, time))
                        when (dateTarget) {
                            TimeTarget.DUE -> dueAt = newMillis
                            TimeTarget.RANGE_END -> {
                                rangeTouched = true
                                // 保留用户刚选的值；若早于开始时间，由保存栏的
                                // “结束时间必须晚于开始时间”提示，而不是静默改成 +1h。
                                rangeEnd = newMillis
                            }
                            // 截止日期只取日期部分（含当天），本地 epochDay
                            TimeTarget.REPEAT_END -> repeatDraft = repeatDraft.copy(
                                endEpochDay = Instant.ofEpochMilli(picked)
                                    .atZone(ZoneOffset.UTC)
                                    .toLocalDate()
                                    .toEpochDay()
                            )
                            TimeTarget.NONE -> Unit
                        }
                    }
                    dateTarget = TimeTarget.NONE
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { dateTarget = TimeTarget.NONE }) { Text("取消") }
            }
        ) {
            DatePicker(state = pickerState)
        }
    }

    if (pickerTarget != TimeTarget.NONE) {
        val sourceMillis = when (pickerTarget) {
            TimeTarget.DUE -> dueAt
            TimeTarget.RANGE_END -> rangeEnd
            TimeTarget.REPEAT_END -> dueAt
            TimeTarget.NONE -> dueAt
        }
        val time = DateLabels.toDateTime(sourceMillis).toLocalTime()
        val timeState = rememberTimePickerState(
            initialHour = time.hour,
            initialMinute = time.minute,
            is24Hour = true
        )
        AlertDialog(
            onDismissRequest = { pickerTarget = TimeTarget.NONE },
            confirmButton = {
                TextButton(onClick = {
                    val date = DateLabels.toDate(sourceMillis)
                    val newMillis = DateLabels.toMillis(
                        LocalDateTime.of(date, LocalTime.of(timeState.hour, timeState.minute))
                    )
                    when (pickerTarget) {
                        TimeTarget.DUE -> dueAt = newMillis
                        TimeTarget.RANGE_END -> {
                            rangeTouched = true
                            // 同上：不静默丢弃选择，交给区间错误提示。
                            rangeEnd = newMillis
                        }
                        TimeTarget.REPEAT_END -> Unit
                        TimeTarget.NONE -> Unit
                    }
                    pickerTarget = TimeTarget.NONE
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { pickerTarget = TimeTarget.NONE }) { Text("取消") }
            },
            text = { TimePicker(state = timeState) }
        )
    }

    if (showStopRepeatConfirm && task != null) {
        AlertDialog(
            onDismissRequest = { showStopRepeatConfirm = false },
            title = { Text("停止重复？") },
            text = { Text(RepeatFormat.stopRepeatConfirmText(task, repeatInfo)) },
            confirmButton = {
                TextButton(onClick = {
                    showStopRepeatConfirm = false
                    exitApproved = true
                    onSave(buildTask())
                }) {
                    Text("停止重复", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showStopRepeatConfirm = false }) { Text("取消") }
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

    if (showCustomReminder) {
        val customReminderError = ReminderOptions.validationError(customReminderInput)
        val showCustomReminderError = customReminderTouched && customReminderError != null
        AlertDialog(
            onDismissRequest = { showCustomReminder = false },
            title = { Text("自定义提醒") },
            text = {
                Column {
                    OutlinedTextField(
                        value = customReminderInput,
                        // 不静默截断：100800 保留下来，由 0..10080 校验给出错误。
                        onValueChange = { input -> customReminderInput = input.filter { it.isDigit() } },
                        label = { Text("提前多少分钟") },
                        singleLine = true,
                        shape = RoundedCornerShape(InputTokens.corner),
                        isError = showCustomReminderError,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                    )
                    Spacer(Modifier.height(Space.s))
                    Text(
                        text = if (showCustomReminderError) {
                            customReminderError.orEmpty()
                        } else {
                            "例如 90 = 提前 1 小时 30 分钟；0 = 准时提醒"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = InputTokens.helperColor(error = showCustomReminderError)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val minutes = customReminderInput.trim().toIntOrNull()
                    if (customReminderError == null && minutes != null) {
                        reminder = minutes
                        showCustomReminder = false
                    } else {
                        // 非法：留在弹窗、显示错误，不改当前提醒值。
                        customReminderTouched = true
                    }
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showCustomReminder = false }) { Text("取消") }
            }
        )
    }
}

/** 一个表单分组：标题在上，控件在下；分组间距由调用方的 Group 统一给。 */
@Composable
private fun Group(
    title: String,
    content: @Composable () -> Unit
) {
    Spacer(Modifier.height(Space.xxl))
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Spacer(Modifier.height(Space.s))
    content()
}

/** 一个象限选项：彩色徽章 + 名称 + 行动提示。 */
@Composable
private fun QuadrantOption(
    quadrant: Quadrant,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = quadrantColors(quadrant)
    Surface(
        modifier = modifier.clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = if (selected) colors.container else MaterialTheme.colorScheme.surfaceContainerLow,
        border = if (selected) BorderStroke(2.dp, colors.accent) else null
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically
        ) {
            QuadrantBadge(quadrant, size = 20)
            Spacer(Modifier.width(Space.s))
            Column {
                Text(
                    text = quadrant.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (selected) colors.text else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
                Text(
                    text = quadrant.hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
    }
}

private data class ReminderPreset(val minutes: Int, val label: String)

/** 提醒预设：覆盖「不提醒 / 准时 / 分钟级 / 小时级 / 天级」，其余走自定义。 */
private val reminderPresets = listOf(
    ReminderPreset(-1, "不提醒"),
    ReminderPreset(0, "准时"),
    ReminderPreset(5, "5 分钟"),
    ReminderPreset(10, "10 分钟"),
    ReminderPreset(30, "30 分钟"),
    ReminderPreset(60, "1 小时"),
    ReminderPreset(120, "2 小时"),
    ReminderPreset(1440, "1 天")
)

private fun reminderLabel(minutes: Int): String {
    if (minutes < 0) return "不提醒"
    if (minutes == 0) return "准时提醒"
    val days = minutes / 1440
    val hours = (minutes % 1440) / 60
    val mins = minutes % 60
    val parts = buildList {
        if (days > 0) add("$days 天")
        if (hours > 0) add("$hours 小时")
        if (mins > 0) add("$mins 分钟")
    }
    return "提前 " + parts.joinToString(" ")
}

/** 「我的一天 / 月视图」选中的日期不是今天时，新建任务默认落在当天的这个时间。 */
val DEFAULT_TARGET_DUE_TIME: LocalTime = LocalTime.of(9, 0)

/**
 * 新建任务的默认时间。
 *
 * - 所选目标日期不是今天时（[targetDate] 非空且不等于 [now] 的日期）：
 *   默认落在该天 09:00。月视图选 12/16 新建就落到 12/16，保存后留在所选日期；
 *   我的一天看往日时同理。之前恒为「下一个整点」，保存后会立刻从当前日期视图消失。
 * - 今天 / 未指定日期（[targetDate] 为 null 或就是今天，如全部、清单、设置页入口）：
 *   保持原来的「下一个整点」。
 *
 * 纯函数（[now] 可注入），单测见 `TaskDefaultsTest`。
 */
fun defaultDue(
    now: LocalDateTime = LocalDateTime.now(),
    targetDate: LocalDate? = null
): Long {
    val today = now.toLocalDate()
    if (targetDate != null && targetDate != today) {
        return DateLabels.toMillis(LocalDateTime.of(targetDate, DEFAULT_TARGET_DUE_TIME))
    }
    val base = now.plusHours(1).withMinute(0).withSecond(0).withNano(0)
    return DateLabels.toMillis(base)
}

/**
 * 周一..周日多选：与习惯编辑（MemoEditors.kt）完全一致的样式。
 * 每格可点区域 44dp 高、宽度均分整行；视觉圆 36dp。
 */
@Composable
private fun WeekdayPicker(weekdays: Int, onToggle: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Space.xxs)
    ) {
        RepeatFormat.weekdayShortLabels.forEachIndexed { index, label ->
            val on = (weekdays shr index) and 1 == 1
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
                    // 用 toggleable（点击 + 勾选语义在同一个节点）：之前 selectable 后再加
                    // semantics 会产生第二个 clickable=false 的节点，自动化/无障碍可能点到它。
                    .toggleable(
                        value = on,
                        role = Role.Checkbox,
                        onValueChange = { onToggle(index) }
                    )
                    // 只暴露一个语义节点：有「周一」标签、勾选状态和可点击动作，
                    // 不会再出现 clickable=false 的第二个节点。
                    .clearAndSetSemantics {
                        contentDescription = "周$label"
                        role = Role.Checkbox
                        toggleableState = if (on) ToggleableState.On else ToggleableState.Off
                        onClick(label = "切换周$label") {
                            onToggle(index)
                            true
                        }
                    },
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
}

/** 间隔天数步进器：外观与习惯编辑的 Stepper 一致（36dp 圆 + 44dp 触控）。 */
@Composable
private fun IntervalStepper(value: Int, onChange: (Int) -> Unit) {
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

/** 当前正在编辑哪个时间字段。 */
private enum class TimeTarget { NONE, DUE, RANGE_END, REPEAT_END }
