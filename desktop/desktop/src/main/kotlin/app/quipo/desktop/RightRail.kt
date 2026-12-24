package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.core.Merger
import app.quipo.core.RepeatRule
import app.quipo.core.Store
import app.quipo.core.TaskRepeatDraft
import app.quipo.core.TaskRepeatRules
import app.quipo.core.TimetableLoad
import app.quipo.core.occurrenceEpochDay
import app.quipo.core.occurrenceStatus
import app.quipo.core.occurrenceTaskUuid
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.YearMonth
import java.time.format.DateTimeFormatter

/**
 * 右栏（默认 0.382，展开后 0.618）：默认放统计，点日程变详情，新建/编辑也在这里。
 */
@Composable
fun RightRail(
    panel: RightPanel,
    tasks: List<Merger.Entity>,
    lists: List<Merger.Entity>,
    subtasks: List<Merger.Entity>,
    contributions: List<app.quipo.core.PomodoroContribution>,
    scope: Scope,
    myDayMarks: MyDayMarks,
    base: Color,
    store: Store,
    onChanged: () -> Unit,
    /** 回收站恢复等操作的提示（Main 弹 toast）。 */
    onToast: (String) -> Unit = {},
    /** 停止重复成功后回调实际 skippedBacklog（Main 用来弹 toast）。 */
    onRepeatStopped: (Int) -> Unit = {},
    onClose: () -> Unit,
    onScope: (Scope) -> Unit,
    onOpenPomodoro: () -> Unit,
    onOpenQuadrant: () -> Unit = {},
    onEdit: (Merger.Entity) -> Unit,
    onToggle: (Merger.Entity) -> Unit,
    onDelete: (Merger.Entity) -> Unit,
    onAddSubtask: (String) -> Unit,
    onToggleSubtask: (Merger.Entity) -> Unit,
    onDeleteSubtask: (Merger.Entity) -> Unit,
    onFocus: () -> Unit,
    /** 任务编辑器脏状态（Main 统一守卫据此决定是否先确认）。 */
    onEditorDirtyChange: (Boolean) -> Unit = {},
    /** 用户在「放弃修改？」里选择继续编辑：Main 清掉挂起的离开动作。 */
    onEditorLeaveCancelled: () -> Unit = {},
    /** 全量 occurrence（App 级 refresh 装载）与今天的本地日期；默认空/今天保持旧调用兼容。 */
    occurrences: List<Merger.Entity> = emptyList(),
    today: LocalDate = LocalDate.now(),
    /** Store 变更序号（Main 的 refresh tick）：回收站等一次性快照面板据此重读。 */
    trashRevision: Int = 0,
    habits: List<Merger.Entity> = emptyList(),
    habitLogs: List<Merger.Entity> = emptyList(),
    timetableLoad: TimetableLoad? = null,
    courseDetail: CourseDetailUi? = null,
    modifier: Modifier = Modifier
) {
    // 右栏统一用 App 传入的 today 与 occurrences 判断重复/逾期状态，不在 composable 内直接取 LocalDate.now()。
    val occInfo = remember(occurrences, today) { TaskRepeatUi.occurrenceInfoMap(occurrences, today) }
    // 番茄计数唯一来源 = 同步贡献（taskUuid 聚合），绝不读兼容字段 pomodoroDone。
    val pomodoroCounts = remember(contributions) { taskPomodoroCounts(contributions) }
    // 详情/课程详情找不到目标时都用同一份统计兜底，避免三处重复参数。
    val statsPane: @Composable () -> Unit = {
        StatsSection(
            tasks = tasks,
            lists = lists,
            scope = scope,
            myDayMarks = myDayMarks,
            contributions = contributions,
            onScope = onScope,
            onOpenPomodoro = onOpenPomodoro,
            onOpenQuadrant = onOpenQuadrant,
            base = base,
            occurrences = occurrences,
            today = today,
            habits = habits,
            habitLogs = habitLogs,
            timetableLoad = timetableLoad
        )
    }
    RightCard(modifier) {
        when (panel) {
            RightPanel.Stats -> statsPane()
            is RightPanel.Detail -> {
                val task = tasks.firstOrNull { it.id == panel.taskId }
                if (task == null) {
                    statsPane()
                } else {
                    TaskDetailPanel(
                        store = store,
                        task = task,
                        subtasks = subtasks,
                        info = occInfo[task.id] ?: TaskRepeatUi.OccurrenceInfo.EMPTY,
                        today = today,
                        onClose = onClose,
                        onEdit = { onEdit(task) },
                        onToggle = { onToggle(task) },
                        onDelete = { onDelete(task) },
                        onStopRepeat = { skipped ->
                            onRepeatStopped(skipped)
                            onChanged()
                        },
                        onAddSubtask = onAddSubtask,
                        onToggleSubtask = onToggleSubtask,
                        onDeleteSubtask = onDeleteSubtask,
                        onFocus = onFocus,
                        pomodoroCount = pomodoroCounts[task.id] ?: 0
                    )
                }
            }
            is RightPanel.Editor -> TaskEditorPanel(
                store = store,
                existing = panel.taskId?.let { id -> tasks.firstOrNull { it.id == id } },
                lists = lists,
                onClose = onClose,
                onSaved = { skipped ->
                    onChanged()
                    onClose()
                    if (skipped != null) onRepeatStopped(skipped)
                },
                initialDate = if (panel.taskId == null && scope == Scope.MyDay) today else null,
                initialListUuid = if (panel.taskId == null) (scope as? Scope.ListScope)?.id else null,
                occurrences = occurrences,
                today = today,
                onDirtyChange = onEditorDirtyChange,
                onDiscardCancelled = onEditorLeaveCancelled
            )
            RightPanel.Trash -> TrashPanel(
                store = store,
                onChanged = onChanged,
                onClose = onClose,
                onToast = onToast,
                trashRevision = trashRevision
            )
            is RightPanel.CourseDetail -> {
                if (courseDetail == null) {
                    statsPane()
                } else {
                    CourseDetailPanel(courseDetail, onClose)
                }
            }
        }
    }
}

/** 提醒 Chips 下的正式引导（与 Android 同文案；label 已含「提前」时不重复）。 */
internal fun reminderHelperText(reminderMinutes: Int, label: String?): String =
    if (reminderMinutes < 0) {
        "不提醒 · 如需提醒，请选择提前时间，并到「设置 → 提醒」开启"
    } else {
        "${label ?: "提前 $reminderMinutes 分钟"} · 请到「设置 → 提醒」确认已开启提醒并允许通知"
    }

/** 重复规则里「逾期自动跳过」开关的说明。 */
internal fun autoSkipHint(autoSkip: Boolean): String =
    if (autoSkip) "不积压逾期日程，只保留最新一期"
    else "错过的日程会累积；完成后可以选择全部跳过。"

/** 右栏统一的外壳：底部 dock 上方的一张圆角面板。 */
@Composable
fun RightCard(modifier: Modifier = Modifier, content: @Composable BoxScope.() -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Box(
        modifier.padding(bottom = 16.dp, end = 16.dp).fillMaxHeight()
            .then(
                if (isLightTheme) {
                    Modifier.inkShadow(
                        darkElevation = 0.dp,
                        shape = shape,
                        brand = MaterialTheme.colorScheme.primary,
                        // K42：大面板只保留极轻的中性浮起阴影；主要层次仍由冷灰底 + 白面 + 1dp 描边承担。
                        lightElevation = 3.dp,
                        lightAmbientAlpha = 0.03f,
                        lightSpotAlpha = 0.06f
                    )
                } else Modifier
            )
            .clip(shape)
            .background(Ink.surface)
            .border(1.dp, Ink.outline, shape)
    ) { content() }
}

/**
 * 课程只读详情（K19）：课名、课程色、时间/节次、星期与周次、教室、教师、备注。
 * 空字段整行隐藏；没有编辑控件，也没有“只读”标签。×/Esc 只回统计，不切页。
 */
@Composable
private fun CourseDetailPanel(detail: CourseDetailUi, onClose: () -> Unit) {
    val color = Palette.color(detail.colorIndex)
    Column(Modifier.fillMaxHeight().padding(horizontal = 20.dp, vertical = 16.dp)) {
        PanelBar("课程详情", onClose)
        Spacer(Modifier.height(14.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Row(Modifier.fillMaxWidth()) {
                Box(
                    Modifier.width(3.dp).height(30.dp)
                        .clip(RoundedCornerShape(2.dp)).background(color)
                )
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(detail.name, style = AppType.title, color = Ink.ink)
                    Spacer(Modifier.height(2.dp))
                    Text(
                        "第 ${detail.weekNo} 周 · ${if (detail.activeThisWeek) "本周有课" else "本周不上"}",
                        style = AppType.micro,
                        color = Ink.muted
                    )
                }
            }
            Spacer(Modifier.height(16.dp))
            val rows = buildList {
                val time = listOfNotNull(detail.periodLabel, detail.timeText).joinToString(" · ")
                if (time.isNotBlank()) add("时间" to time)
                add(
                    "安排" to listOfNotNull(
                        detail.weekdayLabel.takeIf { it.isNotBlank() },
                        detail.weeksSummary
                    ).joinToString(" · ")
                )
                if (detail.room.isNotBlank()) add("教室" to detail.room)
                if (detail.teacher.isNotBlank()) add("教师" to detail.teacher)
            }
            rows.forEach { (label, value) -> InfoRow(label, value) }
            if (detail.note.isNotBlank()) {
                Spacer(Modifier.height(16.dp))
                SectionLabel("备注")
                Spacer(Modifier.height(6.dp))
                Text(detail.note, style = AppType.body, color = Ink.ink.copy(alpha = 0.9f))
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

// ---------------- 详情 ----------------

/**
 * 日程只读详情（日程页右栏与视图页右栏共用）。
 *
 * [pomodoroCount] 为 null 时隐藏「番茄」行：视图页没有贡献数据，不冒充 0。
 * 调用方负责容器（右栏/面板）、关闭语义与层栈登记；本组件只负责内容与操作。
 */
@Composable
internal fun TaskDetailPanel(
    store: Store,
    task: Merger.Entity,
    subtasks: List<Merger.Entity>,
    info: TaskRepeatUi.OccurrenceInfo,
    today: LocalDate,
    pomodoroCount: Int?,
    onClose: () -> Unit,
    onEdit: () -> Unit,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onStopRepeat: (Int) -> Unit,
    onAddSubtask: (String) -> Unit,
    onToggleSubtask: (Merger.Entity) -> Unit,
    onDeleteSubtask: (Merger.Entity) -> Unit,
    onFocus: () -> Unit
) {
    var newSubtask by remember(task.id) { mutableStateOf("") }
    var confirmDelete by remember(task.id) { mutableStateOf(false) }
    // 停止重复确认：模态二次确认后才调用 Store；不变量为「停止」点击即打开确认框。
    var confirmStop by remember(task.id) { mutableStateOf(false) }
    val done = isDone(task)
    val repeating = TaskRepeatUi.isRepeating(task)
    val hasHistory = TaskRepeatUi.hasRepeatHistory(task, info)
    val overdueDays = TaskRepeatUi.overdueDaysOf(task, today)
    val overdueTag = TaskRepeatUi.overdueLabel(overdueDays)
    val backlogTag = TaskRepeatUi.backlogLabel(info.pendingOverdue)
    val focusManager = LocalFocusManager.current

    Column(
        Modifier.fillMaxHeight().padding(horizontal = 20.dp, vertical = 16.dp)
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape &&
                    TextInputFocus.active
                ) {
                    // 第一次 Esc 只取消详情内输入焦点（文字保留），第二次再关详情。
                    focusManager.clearFocus()
                    true
                } else {
                    false
                }
            }
    ) {
        PanelBar("日程详情", onClose)
        Spacer(Modifier.height(14.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Text(
                task.data["title"]?.toString() ?: "(无标题)",
                style = AppType.title,
                color = if (done) Ink.muted else Ink.ink,
                textDecoration = if (done) TextDecoration.LineThrough else null
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                AppChip(quadrantLabel(task), quadrantColor(task))
                AppChip(listLabel(task), MaterialTheme.colorScheme.primary)
                if (dueDate(task) != null) AppChip(dueLabel(task, today), Ink.warning)
            }
            if (!done && (overdueTag != null || backlogTag != null)) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (overdueTag != null) AppChip(overdueTag, Ink.overdue)
                    if (backlogTag != null) AppChip(backlogTag, Ink.overdue)
                }
            }
            Spacer(Modifier.height(8.dp))
            SectionLabel("重复")
            Spacer(Modifier.height(4.dp))
            if (repeating) {
                Text(
                    TaskRepeatUi.fullSummary(task) ?: "",
                    style = AppType.body,
                    color = Ink.ink.copy(alpha = 0.9f)
                )
            } else {
                Text(
                    if (info.hasOccurrences) "已停止重复（保留历史，不再生成新的一期）" else "不重复",
                    style = AppType.body,
                    color = if (info.hasOccurrences) Ink.muted else Ink.ink.copy(alpha = 0.7f)
                )
            }
            val occSummary = if (repeating) TaskRepeatUi.occurrenceSummary(info) else TaskRepeatUi.stoppedOccurrenceSummary(info)
            if (occSummary != null) {
                Spacer(Modifier.height(4.dp))
                Text(
                    occSummary,
                    style = AppType.meta,
                    color = if (info.pendingOverdue > 1 && repeating) Ink.overdue else Ink.muted
                )
            }
            if (repeating) {
                Spacer(Modifier.height(8.dp))
                QButton("停止重复", ButtonRole.DestructiveTrigger, onClick = { confirmStop = true })
            }
            Spacer(Modifier.height(20.dp))
            val durationMinutes = (task.data["durationMinutes"] as? Number)?.toInt()
            InfoRow(
                "时间",
                scheduleFullLabel(task) +
                    (durationMinutes?.takeIf { it > 0 }?.let { " · 预计 $it 分钟" } ?: "")
            )
            if (pomodoroCount != null) InfoRow("番茄", "$pomodoroCount 个已完成")
            // 空备注不占位（Android 只在非空时显示）。
            val notes = task.data["notes"]?.toString()?.trim().orEmpty()
            if (notes.isNotEmpty()) {
                Spacer(Modifier.height(18.dp))
                SectionLabel("备注")
                Spacer(Modifier.height(6.dp))
                Text(notes, style = AppType.body, color = Ink.ink.copy(alpha = 0.86f))
            }
            Spacer(Modifier.height(20.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("子任务")
                Spacer(Modifier.weight(1f))
                Text(
                    "${subtasks.count { (it.data["done"] as? Number)?.toInt() == 1 }}/${subtasks.size}",
                    style = AppType.micro,
                    color = Ink.faint
                )
            }
            Spacer(Modifier.height(6.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                subtasks.forEach { sub ->
                    val subDone = (sub.data["done"] as? Number)?.toInt() == 1
                    Row(
                        Modifier.fillMaxWidth().height(30.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier.size(17.dp).clip(CircleShape)
                                .border(1.3.dp, if (subDone) MaterialTheme.colorScheme.primary else Ink.muted, CircleShape)
                                .background(if (subDone) MaterialTheme.colorScheme.primary else Color.Transparent)
                                .clickable { onToggleSubtask(sub) },
                            contentAlignment = Alignment.Center
                        ) { if (subDone) Text("✓", style = AppType.micro, color = Color.White) }
                        Spacer(Modifier.width(9.dp))
                        Text(
                            sub.data["title"]?.toString() ?: "",
                            style = AppType.body,
                            color = if (subDone) Ink.faint else Ink.ink,
                            textDecoration = if (subDone) TextDecoration.LineThrough else null,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text("×", style = AppType.body, color = Ink.faint, modifier = Modifier.clickable { onDeleteSubtask(sub) })
                    }
                }
            }
            if (subtasks.isEmpty()) {
                Text("还没有子任务", style = AppType.meta, color = Ink.muted)
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppTextField(
                    value = newSubtask,
                    onValueChange = { newSubtask = it },
                    placeholder = "加一条子任务",
                    modifier = Modifier.weight(1f),
                    height = 38.dp
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "添加", style = AppType.meta.copy(fontWeight = FontWeight.Medium), color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clickable {
                        if (newSubtask.isNotBlank()) {
                            onAddSubtask(newSubtask.trim())
                            newSubtask = ""
                        }
                    }
                )
            }
            Spacer(Modifier.height(24.dp))
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline))
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            QButton("开始专注", ButtonRole.Primary, onClick = onFocus, modifier = Modifier.weight(1f))
            QButton(
                if (done) "取消完成" else "标记完成",
                ButtonRole.Secondary,
                onClick = onToggle,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            QButton("编辑", ButtonRole.Tertiary, onClick = onEdit)
            Spacer(Modifier.weight(1f))
            QButton("删除", ButtonRole.DestructiveTrigger, onClick = { confirmDelete = true })
        }
    }
    // 停止重复确认（模态）：保留当前最早一期，其余所有待完成期（含今天及未来）跳过，历史保留。
    if (repeating && confirmStop) {
        TaskConfirmDialog(
            title = "停止重复？",
            message = TaskRepeatUi.stopRepeatConfirmText(task.data["title"]?.toString() ?: "(无标题)"),
            confirmText = TaskRepeatUi.stopRepeatConfirmButton(),
            cancelText = TaskRepeatUi.stopRepeatCancelButton(),
            onConfirm = {
                confirmStop = false
                val result = runCatching { store.stopRepeat(task.id) }.getOrNull()
                if (result != null) {
                    onStopRepeat(result.skippedBacklog)
                }
            },
            onDismiss = { confirmStop = false }
        )
    }
    // 删除确认（模态）：重复任务或有 occurrence 历史时明确整系列/全部历史/子任务一并删除、不可恢复。
    if (confirmDelete) {
        TaskConfirmDialog(
            title = TaskRepeatUi.deleteDialogTitle(hasHistory),
            message = TaskRepeatUi.deleteConfirmText(
                task.data["title"]?.toString() ?: "(无标题)", hasHistory, store.subtasksOf(task.id).size
            ),
            confirmText = TaskRepeatUi.deleteConfirmButton(hasHistory),
            cancelText = TaskRepeatUi.deleteCancelButton(),
            onConfirm = {
                confirmDelete = false
                onDelete()
            },
            onDismiss = { confirmDelete = false }
        )
    }
}

// ---------------- 编辑器 ----------------

@Composable
@OptIn(ExperimentalLayoutApi::class)
fun TaskEditorPanel(
    store: Store,
    existing: Merger.Entity?,
    lists: List<Merger.Entity>,
    onClose: () -> Unit,
    /** [skippedOnStop]：本次保存若关闭了重复，实际跳过的 PENDING 期数（保留最早一期后其余全跳）；否则 null。 */
    onSaved: (skippedOnStop: Int?) -> Unit,
    initialDate: java.time.LocalDate? = null,
    initialListUuid: String? = null,
    /** 全量 occurrence 与今天的本地日期（来自 App 级 refresh）。 */
    occurrences: List<Merger.Entity> = emptyList(),
    today: LocalDate = LocalDate.now(),
    /** 脏状态变化回调（视图页用来统一关闭策略）；日程页可忽略。 */
    onDirtyChange: ((Boolean) -> Unit)? = null,
    /** 用户在「放弃修改？」里选择继续编辑（取消离开）时回调。 */
    onDiscardCancelled: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val key = existing?.id ?: "new-${initialDate}"
    val zone = remember { ZoneId.systemDefault() }
    val hm = remember { DateTimeFormatter.ofPattern("HH:mm") }

    // ---------------- 基础字段 ----------------
    var title by remember(key) { mutableStateOf(existing?.data?.get("title")?.toString() ?: "") }
    var notes by remember(key) { mutableStateOf(existing?.data?.get("notes")?.toString() ?: "") }
    var important by remember(key) { mutableStateOf((existing?.data?.get("important") as? Number)?.toInt() == 1) }
    var urgent by remember(key) { mutableStateOf((existing?.data?.get("urgent") as? Number)?.toInt() == 1) }
    var reminderMinutes by remember(key) {
        mutableStateOf((existing?.data?.get("reminderMinutes") as? Number)?.toInt() ?: 10)
    }
    var listUuid by remember(key) {
        mutableStateOf(existing?.data?.get("listUuid") as? String ?: initialListUuid)
    }
    var listMenuOpen by remember { mutableStateOf(false) }
    var customReminderOpen by remember { mutableStateOf(false) }
    var customReminderInput by remember { mutableStateOf("") }
    var customReminderError by remember { mutableStateOf<String?>(null) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    var confirmDelete by remember(key) { mutableStateOf(false) }
    var showDiscard by remember(key) { mutableStateOf(false) }
    val titleFocus = remember { FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(key) {
        if (existing == null) runCatching { titleFocus.requestFocus() }
    }

    // ---------------- 时间与区间 ----------------
    val dueMillis = (existing?.data?.get("dueAt") as? Number)?.toLong()
    val existingEndMillis = (existing?.data?.get("endAt") as? Number)?.toLong()
    // D1：与 Android 一致。今天/未指定 = now+1h 向下取整到整点；未来日期 = 该日 09:00。
    val nowMillis = remember(key) { System.currentTimeMillis() }
    val defaultDue = remember(key) {
        Instant.ofEpochMilli(TaskRepeatRules.defaultDueAt(nowMillis, initialDate, zone)).atZone(zone)
    }
    val defaultTimeText = remember(defaultDue) { defaultDue.toLocalTime().format(hm) }
    var dateText by remember(key) {
        mutableStateOf(
            dueMillis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString() }
                ?: (initialDate ?: today).toString()
        )
    }
    var timeText by remember(key) {
        mutableStateOf(
            dueMillis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalTime().format(hm) }
                ?: defaultTimeText
        )
    }
    var rangeEnabled by remember(key) { mutableStateOf(existingEndMillis != null) }
    var rangeTouched by remember(key) { mutableStateOf(existingEndMillis != null) }
    var endDateText by remember(key) {
        mutableStateOf(
            existingEndMillis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString() } ?: ""
        )
    }
    var endTimeText by remember(key) {
        mutableStateOf(
            existingEndMillis?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalTime().format(hm) } ?: ""
        )
    }
    // 起点变化且用户还没手动改过终点：终点跟随为起点 + 1 小时（可跨午夜）。
    androidx.compose.runtime.LaunchedEffect(dateText, timeText, rangeEnabled, rangeTouched) {
        if (rangeEnabled && !rangeTouched) {
            val start = TaskForm.parseDateTime(dateText, timeText, zone) ?: return@LaunchedEffect
            val end = Instant.ofEpochMilli(TaskForm.defaultRangeEnd(start)).atZone(zone)
            endDateText = end.toLocalDate().toString()
            endTimeText = end.toLocalTime().format(hm)
        }
    }

    // ---------------- 重复 ----------------
    val initialRepeat = remember(key) { existing?.let { TaskRepeatUi.taskRepeatDraftOf(it) } ?: TaskRepeatDraft() }
    var repeatEnabled by remember(key) { mutableStateOf(initialRepeat.mode != RepeatRule.MODE_NONE) }
    var repeatMode by remember(key) {
        mutableStateOf(
            if (initialRepeat.mode == RepeatRule.MODE_INTERVAL) RepeatRule.MODE_INTERVAL else RepeatRule.MODE_WEEKLY
        )
    }
    var repeatWeekdays by remember(key) { mutableStateOf(initialRepeat.weekdays) }
    var repeatIntervalDays by remember(key) { mutableStateOf(initialRepeat.intervalDays) }
    var repeatEndText by remember(key) {
        mutableStateOf(initialRepeat.endEpochDay?.let { LocalDate.ofEpochDay(it).toString() } ?: "")
    }
    var repeatAutoSkip by remember(key) { mutableStateOf(initialRepeat.autoSkipOverdue) }
    var confirmStopRepeat by remember(key) { mutableStateOf(false) }
    val wasRepeating = existing != null && TaskRepeatUi.isRepeating(existing)
    val turnsOff = wasRepeating && !repeatEnabled
    val editorHistoryCount = existing?.let { ex -> occurrences.count { it.occurrenceTaskUuid() == ex.id } } ?: 0
    val editorHasHistory = wasRepeating || editorHistoryCount > 0
    var busy by remember(key) { mutableStateOf(false) }
    val existingActiveEpochDay = remember(key, occurrences) {
        existing?.let { ex ->
            occurrences.filter { it.occurrenceTaskUuid() == ex.id && it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
                .minOfOrNull { it.occurrenceEpochDay() }
        }
    }
    fun currentDraft(): TaskRepeatDraft = TaskRepeatDraft(
        mode = if (repeatEnabled) repeatMode else RepeatRule.MODE_NONE,
        weekdays = if (repeatEnabled && repeatMode == RepeatRule.MODE_WEEKLY) repeatWeekdays else RepeatRule.ALL_WEEKDAYS,
        intervalDays = if (repeatEnabled && repeatMode == RepeatRule.MODE_INTERVAL) repeatIntervalDays else RepeatRule.DEFAULT_INTERVAL_DAYS,
        endEpochDay = if (repeatEnabled) runCatching { LocalDate.parse(repeatEndText.trim()).toEpochDay() }.getOrNull() else null,
        autoSkipOverdue = if (repeatEnabled) repeatAutoSkip else false,
    )

    // ---------------- 实时校验 ----------------
    val parsedDue = TaskForm.parseDateTime(dateText, timeText, zone)
    val parsedEnd = if (rangeEnabled && endDateText.isNotBlank() && endTimeText.isNotBlank()) {
        TaskForm.parseDateTime(endDateText, endTimeText, zone)
    } else null
    val dateTimeError = TaskForm.dateTimeError(dateText, timeText, zone)
    val rangeValidation = TaskForm.rangeError(parsedDue, parsedEnd, rangeEnabled)
    val parsedRepeatEnd = if (repeatEnabled && repeatEndText.isNotBlank()) {
        runCatching { LocalDate.parse(repeatEndText.trim()) }.getOrNull()
    } else null
    val repeatError = TaskRepeatUi.draftSaveError(
        draft = currentDraft(),
        today = today,
        dueAt = parsedDue ?: 0L,
        existing = existing,
        existingActiveEpochDay = existingActiveEpochDay,
        parsedEnd = parsedRepeatEnd,
        zone = zone
    )
    val canSave = TaskForm.canSave(title, dateTimeError, repeatError, rangeValidation) && !busy
    val visibleError = dateTimeError ?: rangeValidation ?: repeatError ?: error

    // ---------------- 脏状态 ----------------
    fun snapshot(): TaskForm.EditorSnapshot = TaskForm.EditorSnapshot(
        title = title,
        notes = notes,
        dueMillis = parsedDue,
        dueText = "${dateText.trim()} ${timeText.trim()}",
        listUuid = listUuid,
        important = important,
        urgent = urgent,
        reminderMinutes = reminderMinutes,
        repeatMode = if (repeatEnabled) repeatMode else RepeatRule.MODE_NONE,
        repeatWeekdays = if (repeatEnabled) repeatWeekdays else 0,
        repeatIntervalDays = if (repeatEnabled) repeatIntervalDays else 0,
        repeatEndEpochDay = if (repeatEnabled) parsedRepeatEnd?.toEpochDay() else null,
        repeatAutoSkip = repeatEnabled && repeatAutoSkip,
        rangeEnabled = rangeEnabled,
        rangeEndMillis = parsedEnd,
        rangeEndText = "${endDateText.trim()} ${endTimeText.trim()}"
    )
    val currentSnapshot = snapshot()
    // 只在首次组合时记住基线；后续重组不会刷新。
    val initialSnapshot = remember(key) { currentSnapshot }
    val dirty = TaskForm.isDirty(initialSnapshot, currentSnapshot)
    androidx.compose.runtime.LaunchedEffect(dirty) { onDirtyChange?.invoke(dirty) }
    // 编辑器被替换/销毁时清掉脏标记，避免新编辑器继承旧状态。
    DisposableEffect(key) {
        onDispose { onDirtyChange?.invoke(false) }
    }

    fun requestClose() {
        if (dirty) showDiscard = true else onClose()
    }
    // 全局 AWT Esc 先于 Compose：把带脏确认的关闭入口交给 Main。
    val latestRequestClose by rememberUpdatedState<() -> Unit> { requestClose() }
    DisposableEffect(key) {
        EditorCloseRequest.handler = { latestRequestClose() }
        onDispose { EditorCloseRequest.handler = null }
    }

    fun save() {
        if (busy || !canSave) return
        val due = parsedDue ?: return
        val end = if (rangeEnabled) parsedEnd else null
        val draft = currentDraft()
        val saveDraft = TaskRepeatUi.toSaveDraft(draft)
        val listName = listUuid?.let { id -> lists.firstOrNull { it.id == id }?.data?.get("name")?.toString() } ?: "收件箱"
        val pendingBeforeStop = if (turnsOff && existing != null) {
            occurrences.count {
                it.occurrenceTaskUuid() == existing.id && it.occurrenceStatus() == RepeatRule.STATUS_PENDING
            }
        } else 0
        val pendingTodayOrFuture = if (turnsOff && existing != null) {
            occurrences.count {
                it.occurrenceTaskUuid() == existing.id && it.occurrenceStatus() == RepeatRule.STATUS_PENDING &&
                    it.occurrenceEpochDay() >= today.toEpochDay()
            }
        } else 0
        busy = true
        error = null
        try {
            if (existing == null) {
                store.createTask(
                    title.trim(), due, important, urgent, listName, notes.trim(), listUuid,
                    reminderMinutes = reminderMinutes,
                    startAt = due, endAt = end,
                    repeat = saveDraft
                )
            } else {
                store.updateTask(
                    existing, title.trim(), notes.trim(), due, important, urgent, listUuid, listName, reminderMinutes,
                    startAt = due, endAt = end,
                    repeat = saveDraft
                )
            }
        } catch (err: IllegalArgumentException) {
            error = err.message?.takeIf { it.isNotBlank() } ?: "保存失败，请检查后再试"
            return
        } catch (err: Exception) {
            error = "保存失败：${err.message ?: err.javaClass.simpleName}"
            return
        } finally {
            busy = false
        }
        onSaved(if (turnsOff) TaskRepeatUi.stopSkippedCount(pendingBeforeStop, pendingTodayOrFuture) else null)
    }

    Column(
        modifier.fillMaxSize()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    requestClose()
                    true
                } else false
            }
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        PanelBar(if (existing == null) "新建日程" else "编辑日程") { requestClose() }
        Spacer(Modifier.height(14.dp))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            // 1 标题
            SectionLabel("标题")
            Spacer(Modifier.height(6.dp))
            AppTextField(
                value = title,
                onValueChange = { title = it; error = null },
                placeholder = "例如：写周报",
                textStyle = AppType.section.copy(fontSize = 17.sp),
                height = InputTokens.fieldHeight,
                radius = InputTokens.corner,
                modifier = Modifier.fillMaxWidth().focusRequester(titleFocus),
                onEnter = { if (canSave) save() }
            )

            // 2 安排时间（起点 → 可选区间 → 右下 +/×）
            Spacer(Modifier.height(14.dp))
            SectionLabel("安排时间")
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                DatePickerField(
                    value = dateText,
                    onValueChange = { dateText = it; error = null },
                    placeholder = "yyyy-MM-dd",
                    modifier = Modifier.weight(1f),
                    onEnter = { if (canSave) save() },
                    today = today,
                    showDayTitle = true
                )
                TimePickerField(
                    value = timeText,
                    onValueChange = { timeText = it; error = null },
                    placeholder = "HH:mm",
                    modifier = Modifier.width(112.dp),
                    onEnter = { if (canSave) save() }
                )
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                fun quick(date: LocalDate) {
                    dateText = date.toString()
                    timeText = Instant.ofEpochMilli(TaskRepeatRules.defaultDueAt(nowMillis, date, zone))
                        .atZone(zone).toLocalTime().format(hm)
                    error = null
                }
                QuickDate("今天") { quick(today) }
                QuickDate("明天") { quick(today.plusDays(1)) }
                QuickDate("后天") { quick(today.plusDays(2)) }
            }
            if (rangeEnabled) {
                // 独立居中的竖排 ~ 连接行，不占左右列宽。
                Box(Modifier.fillMaxWidth().height(20.dp), contentAlignment = Alignment.Center) {
                    Text(
                        "~",
                        style = AppType.section,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                        modifier = Modifier.rotate(90f)
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DatePickerField(
                        value = endDateText,
                        onValueChange = { endDateText = it; rangeTouched = true; error = null },
                        placeholder = "结束日期",
                        modifier = Modifier.weight(1f),
                        onEnter = { if (canSave) save() },
                        today = today,
                        showDayTitle = true
                    )
                    TimePickerField(
                        value = endTimeText,
                        onValueChange = { endTimeText = it; rangeTouched = true; error = null },
                        placeholder = "结束时间",
                        modifier = Modifier.width(112.dp),
                        onEnter = { if (canSave) save() }
                    )
                }
            }
            // + / × 永远是时间区右下角的同一个独立动作位：不占结束行，不放标题右上。
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                RangeActionButton(expanded = rangeEnabled) {
                    if (rangeEnabled) {
                        rangeEnabled = false
                        rangeTouched = false
                        endDateText = ""
                        endTimeText = ""
                    } else {
                        rangeEnabled = true
                        rangeTouched = false
                        val start = parsedDue
                        if (start != null) {
                            val end = Instant.ofEpochMilli(TaskForm.defaultRangeEnd(start)).atZone(zone)
                            endDateText = end.toLocalDate().toString()
                            endTimeText = end.toLocalTime().format(hm)
                        }
                    }
                    error = null
                }
            }

            // 3 重复
            Spacer(Modifier.height(10.dp))
            RepeatEditorSection(
                enabled = repeatEnabled,
                onEnabledChange = { on ->
                    repeatEnabled = on
                    error = null
                    if (on && repeatMode !in setOf(RepeatRule.MODE_WEEKLY, RepeatRule.MODE_INTERVAL)) {
                        repeatMode = RepeatRule.MODE_WEEKLY
                    }
                },
                mode = repeatMode,
                onModeChange = { repeatMode = it; error = null },
                weekdays = repeatWeekdays,
                onToggleWeekday = { index ->
                    repeatWeekdays = TaskRepeatUi.toggleWeekday(repeatWeekdays, index)
                    error = null
                },
                intervalDays = repeatIntervalDays,
                onIntervalDaysChange = { repeatIntervalDays = it.coerceIn(RepeatRule.MIN_INTERVAL_DAYS, RepeatRule.MAX_INTERVAL_DAYS); error = null },
                endEnabled = repeatEndText.isNotBlank(),
                onEndEnabledChange = { on -> repeatEndText = if (on) today.toString() else ""; error = null },
                endText = repeatEndText,
                onEndTextChange = { repeatEndText = it; error = null },
                autoSkip = repeatAutoSkip,
                onAutoSkipChange = { repeatAutoSkip = it; error = null },
                stopHintShown = turnsOff,
                today = today,
                previewAnchorEpochDay = runCatching {
                    if (dateText.isBlank()) today.toEpochDay()
                    else LocalDate.parse(dateText.trim()).toEpochDay()
                }.getOrDefault(today.toEpochDay())
            )

            // 4 优先级（2×2 四象限卡）
            Spacer(Modifier.height(16.dp))
            SectionLabel("优先级")
            Spacer(Modifier.height(6.dp))
            val currentQuadrant = TaskForm.quadrantIndex(important, urgent)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QuadrantSelectCard(TaskForm.quadrantOptions[0], currentQuadrant == 0, Modifier.weight(1f)) {
                        important = true; urgent = true
                    }
                    QuadrantSelectCard(TaskForm.quadrantOptions[1], currentQuadrant == 1, Modifier.weight(1f)) {
                        important = true; urgent = false
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    QuadrantSelectCard(TaskForm.quadrantOptions[2], currentQuadrant == 2, Modifier.weight(1f)) {
                        important = false; urgent = true
                    }
                    QuadrantSelectCard(TaskForm.quadrantOptions[3], currentQuadrant == 3, Modifier.weight(1f)) {
                        important = false; urgent = false
                    }
                }
            }

            // 5 清单（全宽下拉）
            Spacer(Modifier.height(16.dp))
            SectionLabel("清单")
            Spacer(Modifier.height(6.dp))
            val listOptions = remember(lists, listUuid) { TaskForm.listOptions(lists, listUuid) }
            val selectedListName = listOptions.firstOrNull { it.selected }?.name
                ?: lists.firstOrNull { it.id == listUuid }?.data?.get("name")?.toString()
                ?: TaskForm.INBOX_NAME
            val listTriggerFocus = remember { FocusRequester() }
            OverlayLayerEffect("task-list-menu", OverlayKind.Popup, listMenuOpen, "TaskListMenu") { restoreFocus ->
                listMenuOpen = false
                if (restoreFocus) listTriggerFocus.requestFocusSafely()
            }
            Box {
                Row(
                    Modifier.fillMaxWidth().height(InputTokens.fieldHeight)
                        .clip(RoundedCornerShape(InputTokens.corner))
                        .background(Ink.bg)
                        .border(InputTokens.border, Ink.outline, RoundedCornerShape(InputTokens.corner))
                        .focusRequester(listTriggerFocus)
                        .clickable { listMenuOpen = true }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(10.dp).clip(CircleShape).background(
                            listOptions.firstOrNull { it.selected }?.colorIndex?.let { Palette.color(it) } ?: Ink.muted
                        )
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        selectedListName,
                        style = AppType.body,
                        color = Ink.ink,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text("▾", style = AppType.meta, color = Ink.muted)
                }
                DropdownMenu(
                    expanded = listMenuOpen,
                    onDismissRequest = {
                        listMenuOpen = false
                        listTriggerFocus.requestFocusSafely()
                    },
                    modifier = Modifier.heightIn(max = InputTokens.menuMaxHeight).width(280.dp)
                ) {
                    listOptions.forEach { option ->
                        DropdownMenuItem(
                            modifier = if (option.selected) {
                                Modifier.background(MaterialTheme.colorScheme.primaryContainer)
                            } else {
                                Modifier
                            },
                            text = {
                                Text(
                                    option.name,
                                    style = AppType.meta,
                                    fontWeight = if (option.selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (option.selected) MaterialTheme.colorScheme.onPrimaryContainer else Ink.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            },
                            leadingIcon = {
                                Box(
                                    Modifier.size(10.dp).clip(CircleShape).background(
                                        option.colorIndex?.let { Palette.color(it) } ?: Ink.muted
                                    )
                                )
                            },
                            trailingIcon = if (option.selected) {
                                {
                                    Text(
                                        "✓",
                                        style = AppType.meta,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            } else null,
                            onClick = {
                                listUuid = option.uuid
                                listMenuOpen = false
                                error = null
                                listTriggerFocus.requestFocusSafely()
                            }
                        )
                    }
                }
            }

            // 6 提醒（自定义最前，显示当前值；预设命中时不双选）
            Spacer(Modifier.height(16.dp))
            SectionLabel("提醒")
            Spacer(Modifier.height(6.dp))
            val isPreset = TaskForm.isPresetReminder(reminderMinutes)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                QSelectionChip(
                    text = if (isPreset) "自定义" else TaskForm.customReminderChipLabel(reminderMinutes),
                    selected = !isPreset,
                    accent = MaterialTheme.colorScheme.primary,
                    onClick = {
                        customReminderInput = if (isPreset) "" else reminderMinutes.coerceAtLeast(0).toString()
                        customReminderError = null
                        customReminderOpen = true
                    }
                )
                TaskForm.reminderPresets.forEach { preset ->
                    QSelectionChip(
                        text = preset.label,
                        selected = reminderMinutes == preset.minutes,
                        accent = MaterialTheme.colorScheme.primary,
                        onClick = { reminderMinutes = preset.minutes; error = null }
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                reminderHelperText(reminderMinutes, TaskForm.reminderLabel(reminderMinutes)),
                style = AppType.meta,
                color = Ink.muted
            )

            // 7 备注（最后，多行，minLines 4，内部滚动）
            Spacer(Modifier.height(16.dp))
            SectionLabel("备注")
            Spacer(Modifier.height(6.dp))
            AppTextField(
                value = notes,
                onValueChange = { notes = it },
                placeholder = "补充说明…",
                modifier = Modifier.fillMaxWidth(),
                height = InputTokens.notesHeight,
                radius = InputTokens.corner,
                singleLine = false
            )
            Spacer(Modifier.height(20.dp))
        }
        // 保存区：错误固定在按钮上方；主按钮全宽；取消为次级文字，不与主按钮抢位。
        if (visibleError != null) {
            Spacer(Modifier.height(6.dp))
            Text(visibleError, style = AppType.meta, color = Ink.dangerText)
        }
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (existing != null) {
                // 第一下只打开模态确认，不在行内变成红色“确认删除”。
                QButton("删除", ButtonRole.DestructiveTrigger, onClick = { confirmDelete = true })
            }
            Spacer(Modifier.weight(1f))
            QButton("取消", ButtonRole.Tertiary, onClick = { requestClose() })
        }
        Spacer(Modifier.height(8.dp))
        QButton(
            "保存日程",
            ButtonRole.Primary,
            onClick = { if (turnsOff) confirmStopRepeat = true else save() },
            modifier = Modifier.fillMaxWidth(),
            enabled = canSave
        )
    }

    // 编辑器关闭重复 = 停止重复：必须先确认；确认后才以 repeat=NONE 保存（Store 负责停止语义 + 其它编辑）。
    if (turnsOff && confirmStopRepeat) {
        TaskConfirmDialog(
            title = "停止重复并保存？",
            message = TaskRepeatUi.stopRepeatConfirmText(existing?.data?.get("title")?.toString() ?: title.ifBlank { "(无标题)" }),
            confirmText = "停止重复并保存",
            cancelText = TaskRepeatUi.stopRepeatCancelButton(),
            onConfirm = {
                confirmStopRepeat = false
                save()
            },
            onDismiss = { confirmStopRepeat = false }
        )
    }
    // 编辑页删除：保留桌面便利入口，但一次点开模态确认。
    if (confirmDelete && existing != null) {
        TaskConfirmDialog(
            title = TaskRepeatUi.deleteDialogTitle(editorHasHistory),
            message = TaskRepeatUi.deleteConfirmText(
                existing.data["title"]?.toString() ?: "(无标题)", editorHasHistory, store.subtasksOf(existing.id).size
            ),
            confirmText = TaskRepeatUi.deleteConfirmButton(editorHasHistory),
            cancelText = TaskRepeatUi.deleteCancelButton(),
            onConfirm = {
                confirmDelete = false
                runCatching { store.deleteEntity("task", existing.id) }
                onSaved(null)
            },
            onDismiss = { confirmDelete = false }
        )
    }
    // 有未保存改动时关闭先确认；默认焦点在“继续编辑”。
    if (showDiscard) {
        QConfirmDialog(
            title = "放弃修改？",
            message = "当前改动还没有保存，关闭后会丢失。",
            confirmText = "放弃修改",
            cancelText = "继续编辑",
            onConfirm = {
                showDiscard = false
                onClose()
            },
            onDismiss = {
                showDiscard = false
                onDiscardCancelled?.invoke()
            }
        )
    }
    if (customReminderOpen) {
        CustomReminderDialog(
            input = customReminderInput,
            error = customReminderError,
            onInput = { customReminderInput = it; customReminderError = null },
            onCancel = { customReminderOpen = false },
            onConfirm = {
                val err = TaskForm.customReminderError(customReminderInput)
                if (err != null) {
                    customReminderError = err
                } else {
                    reminderMinutes = customReminderInput.trim().toInt()
                    customReminderOpen = false
                    error = null
                }
            }
        )
    }
}

/** 2×2 优先级卡：罗马数字徽章 + 名称 + 行动提示；选中用象限容器色 + 2dp 强调描边。 */
@Composable
private fun QuadrantSelectCard(
    option: TaskForm.QuadrantOption,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val role = QuadrantTokens.byIndex(option.index, isLightTheme)
    val shape = RoundedCornerShape(14.dp)
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier.heightIn(min = 54.dp)
            .focusRing(
                focused,
                MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                14.dp,
                1.dp,
                1.dp
            )
            .clip(shape)
            .background(if (selected) role.container else Ink.surfaceHigh)
            .then(
                if (selected) Modifier.border(2.dp, role.accent, shape)
                else Modifier.border(1.dp, Ink.outline, shape)
            )
            .onFocusChanged { focused = it.isFocused }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                role = Role.RadioButton,
                onClick = onClick
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier.size(22.dp).clip(CircleShape).background(role.accent),
            contentAlignment = Alignment.Center
        ) {
            Text(
                option.numeral,
                style = AppType.micro.copy(fontWeight = FontWeight.Bold),
                color = readableTextOn(role.accent, role.onAccent)
            )
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                option.name,
                style = AppType.meta.copy(fontWeight = FontWeight.SemiBold),
                color = if (selected) role.text else Ink.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                option.hint,
                style = AppType.micro,
                color = Ink.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** 时间区右下角 48dp 动作位：未展开 `+`，展开后同一位置的 `×`。 */
@Composable
private fun RangeActionButton(expanded: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .semantics { contentDescription = if (expanded) "移除时间段" else "添加时间段" },
        contentAlignment = Alignment.Center
    ) {
        Text(
            if (expanded) "×" else "+",
            style = AppType.title,
            color = if (expanded) Ink.muted else MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
        )
    }
}

/** 自定义提醒：0..10080 分钟；非法就地报错、不改旧值；取消不改。 */
@Composable
private fun CustomReminderDialog(
    input: String,
    error: String?,
    onInput: (String) -> Unit,
    onCancel: () -> Unit,
    onConfirm: () -> Unit
) {
    val inputFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    DialogScrim(
        onClose = onCancel,
        initialFocus = inputFocus,
        firstFocus = inputFocus,
        lastFocus = confirmFocus
    ) {
        Column(
            Modifier.width(420.dp).clip(RoundedCornerShape(CardTokens.dialogRadius))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(CardTokens.dialogRadius))
                .padding(20.dp)
        ) {
            Text("自定义提醒", style = AppType.section, color = Ink.ink)
            Spacer(Modifier.height(6.dp))
            Text(
                "提前多少分钟提醒？0 = 准时，最多 10080 分钟（7 天）。",
                style = AppType.meta,
                color = Ink.muted
            )
            Spacer(Modifier.height(12.dp))
            AppTextField(
                value = input,
                onValueChange = onInput,
                placeholder = "例如：90",
                modifier = Modifier.fillMaxWidth().focusRequester(inputFocus),
                height = 40.dp,
                radius = InputTokens.corner,
                onEnter = onConfirm
            )
            if (error != null) {
                Spacer(Modifier.height(6.dp))
                Text(error, style = AppType.micro, color = Ink.dangerText)
            }
            Spacer(Modifier.height(16.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                QButton("取消", ButtonRole.Cancel, onClick = onCancel, modifier = Modifier.focusRequester(cancelFocus))
                Spacer(Modifier.width(8.dp))
                QButton("确定", ButtonRole.Primary, onClick = onConfirm, modifier = Modifier.focusRequester(confirmFocus))
            }
        }
    }
}

// ---------------- 小部件 ----------------

@Composable
fun PanelBar(title: String, onClose: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(title, style = AppType.label, color = Ink.muted)
        Spacer(Modifier.weight(1f))
        val source = remember { MutableInteractionSource() }
        val hovered by source.collectIsHoveredAsState()
        Box(
            Modifier.size(28.dp).clip(RoundedCornerShape(8.dp))
                .background(if (hovered) Ink.surfaceHigh else Color.Transparent)
                .hoverable(source)
                .clickable(interactionSource = source, indication = null, onClick = onClose),
            contentAlignment = Alignment.Center
        ) { Glyph(GlyphIcon.CLOSE, if (hovered) Ink.ink else Ink.muted, size = 13.dp) }
    }
}

@Composable
fun SectionLabel(text: String) {
    Text(text, style = AppType.label, color = Ink.faint)
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = AppType.label, color = Ink.faint, modifier = Modifier.width(56.dp))
        Text(value, style = AppType.body, color = Ink.ink.copy(alpha = 0.9f))
    }
}

@Composable
fun AppChip(text: String, color: Color, textColor: Color? = null) {
    val container = compositeOver(color.copy(alpha = 0.15f), Ink.surface)
    Box(
        Modifier.clip(RoundedCornerShape(8.dp)).background(color.copy(alpha = 0.15f))
            .padding(horizontal = 9.dp, vertical = 4.dp)
    ) {
        Text(
            text,
            style = AppType.micro.copy(fontWeight = FontWeight.Medium),
            color = textColor ?: readableTextOn(container, color)
        )
    }
}

@Composable
fun AppTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    height: Dp = 40.dp,
    singleLine: Boolean = true,
    textStyle: TextStyle = AppType.body,
    autoFocus: Boolean = false,
    onEnter: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    radius: Dp = 11.dp
) {
    val focusRequester = remember { androidx.compose.ui.focus.FocusRequester() }
    val focusTracking = Modifier.trackTextInputFocus()
    LaunchedEffect(autoFocus) {
        if (autoFocus) {
            runCatching { focusRequester.requestFocus() }
        }
    }
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = singleLine,
        textStyle = textStyle.copy(color = Ink.ink),
        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
        modifier = modifier
            .then(focusTracking)
            .then(if (autoFocus) Modifier.focusRequester(focusRequester) else Modifier)
            .then(
                if (onEnter != null) Modifier.onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Enter) {
                        onEnter()
                        true
                    } else false
                } else Modifier
            ),
        decorationBox = { inner ->
            Box(
                Modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(radius))
                    .background(Ink.bg)
                    .border(1.dp, Ink.outline, RoundedCornerShape(radius))
                    .padding(start = 12.dp, end = if (trailing != null) 4.dp else 12.dp, top = 10.dp, bottom = 10.dp),
                contentAlignment = if (singleLine) Alignment.CenterStart else Alignment.TopStart
            ) {
                if (value.isEmpty()) Text(placeholder, style = textStyle, color = Ink.faint)
                inner()
                if (trailing != null) {
                    Box(Modifier.align(Alignment.CenterEnd)) { trailing() }
                }
            }
        }
    )
}

/** 日期输入 + 日历选择弹层。文本仍可直接编辑。 */
@Composable
internal fun DatePickerField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    onEnter: (() -> Unit)? = null,
    today: LocalDate = LocalDate.now(),
    /** 表单主时间区显示中文日期提示；重复截止日期等紧凑场景不显示。 */
    showDayTitle: Boolean = false
) {
    var open by remember { mutableStateOf(false) }
    val triggerFocus = remember { FocusRequester() }
    OverlayLayerEffect("right-date-picker", OverlayKind.Popup, open, "DatePicker") { restoreFocus ->
        open = false
        if (restoreFocus) triggerFocus.requestFocusSafely()
    }
    val selected = remember(value) { runCatching { LocalDate.parse(value.trim()) }.getOrNull() }
    Column(modifier) {
        Box {
            AppTextField(
                value = value,
                onValueChange = onValueChange,
                placeholder = placeholder,
                modifier = Modifier.fillMaxWidth(),
                height = InputTokens.fieldHeight,
                radius = InputTokens.corner,
                onEnter = onEnter,
                trailing = {
                    Box(
                        Modifier.width(InputTokens.iconTarget).fillMaxHeight()
                            .clip(RoundedCornerShape(8.dp))
                            .focusRequester(triggerFocus)
                            .clickable { open = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Glyph(
                            GlyphIcon.CALENDAR,
                            if (open) MaterialTheme.colorScheme.primary else Ink.muted,
                            size = 18.dp
                        )
                    }
                }
            )
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                CalendarPopover(selected, today) { picked ->
                    onValueChange(picked.toString())
                    open = false
                }
            }
        }
        if (showDayTitle) {
            Spacer(Modifier.height(3.dp))
            Text(
                when {
                    value.isBlank() -> "未选择日期"
                    selected == null -> "日期无效，请用 yyyy-MM-dd"
                    else -> ScheduleCards.dayTitle(selected, today)
                },
                style = AppType.micro,
                color = if (selected == null && value.isNotBlank()) Ink.dangerText else Ink.muted
            )
        }
    }
}

/** 时间输入 + 时分选择弹层。 */
@Composable
internal fun TimePickerField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    onEnter: (() -> Unit)? = null
) {
    var open by remember { mutableStateOf(false) }
    val triggerFocus = remember { FocusRequester() }
    OverlayLayerEffect("right-time-picker", OverlayKind.Popup, open, "TimePicker") { restoreFocus ->
        open = false
        if (restoreFocus) triggerFocus.requestFocusSafely()
    }
    val valid = value.isBlank() || runCatching { LocalTime.parse(value.trim()) }.isSuccess
    Column(modifier) {
        Box {
            AppTextField(
                value = value,
                onValueChange = onValueChange,
                placeholder = placeholder,
                modifier = Modifier.fillMaxWidth(),
                height = InputTokens.fieldHeight,
                radius = InputTokens.corner,
                onEnter = onEnter,
                trailing = {
                    Box(
                        Modifier.width(InputTokens.iconTarget).fillMaxHeight()
                            .clip(RoundedCornerShape(8.dp))
                            .focusRequester(triggerFocus)
                            .clickable { open = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Glyph(
                            GlyphIcon.CLOCK,
                            if (open) MaterialTheme.colorScheme.primary else Ink.muted,
                            size = 18.dp
                        )
                    }
                }
            )
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                TimePopover(value) { picked ->
                    onValueChange(picked)
                    open = false
                }
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            if (valid) "24 小时制" else "时间无效，请用 HH:mm",
            style = AppType.micro,
            color = if (valid) Ink.muted else Ink.dangerText
        )
    }
}

private fun parseTimeOr09(text: String): Pair<Int, Int> =
    runCatching {
        val t = LocalTime.parse(text.trim())
        t.hour to t.minute
    }.getOrDefault(9 to 0)

@Composable
private fun CalendarPopover(selected: LocalDate?, today: LocalDate, onPick: (LocalDate) -> Unit) {
    var month by remember(selected) { mutableStateOf(YearMonth.from(selected ?: LocalDate.now())) }
    val primary = MaterialTheme.colorScheme.primary
    Column(Modifier.width(260.dp).padding(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MonthNav(GlyphIcon.PREV) { month = month.minusMonths(1) }
            Text(
                "${month.year} 年 ${month.monthValue} 月",
                style = AppType.meta.copy(fontWeight = FontWeight.SemiBold),
                color = Ink.ink,
                textAlign = TextAlign.Center,
                modifier = Modifier.weight(1f)
            )
            MonthNav(GlyphIcon.NEXT) { month = month.plusMonths(1) }
        }
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth()) {
            listOf("一", "二", "三", "四", "五", "六", "日").forEach { w ->
                Text(
                    w, style = AppType.micro, color = Ink.faint,
                    textAlign = TextAlign.Center, modifier = Modifier.weight(1f)
                )
            }
        }
        val first = month.atDay(1)
        val offset = first.dayOfWeek.value - 1
        val days = month.lengthOfMonth()
        val rows = (offset + days + 6) / 7
        for (r in 0 until rows) {
            Row(Modifier.fillMaxWidth()) {
                for (c in 0 until 7) {
                    val day = r * 7 + c - offset + 1
                    if (day in 1..days) {
                        val date = month.atDay(day)
                        val isSelected = date == selected
                        Box(
                            Modifier.weight(1f).height(34.dp).padding(2.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    when {
                                        isSelected -> primary.copy(alpha = 0.25f)
                                        date == today -> primary.copy(alpha = 0.10f)
                                        else -> Color.Transparent
                                    }
                                )
                                .clickable { onPick(date) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "$day",
                                style = AppType.meta,
                                color = if (isSelected || date == today) primary else Ink.ink
                            )
                        }
                    } else {
                        Spacer(Modifier.weight(1f).height(34.dp))
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.End) {
            Text(
                "今天", style = AppType.meta, color = primary,
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .clickable { onPick(today) }
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun MonthNav(icon: GlyphIcon, onClick: () -> Unit) {
    Box(
        Modifier.size(28.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) { Glyph(icon, Ink.muted, size = 14.dp) }
}

@Composable
private fun TimePopover(value: String, onPick: (String) -> Unit) {
    val (hour, minute) = remember(value) { parseTimeOr09(value) }
    val primary = MaterialTheme.colorScheme.primary
    Column(Modifier.width(280.dp).padding(12.dp)) {
        Text("小时", style = AppType.micro, color = Ink.muted)
        Spacer(Modifier.height(4.dp))
        (0..23).chunked(8).forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                row.forEach { h ->
                    TimeCell("$h", h == hour, primary) {
                        onPick("%02d:%02d".format(h, minute))
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("分钟（任意值）", style = AppType.micro, color = Ink.muted)
        Spacer(Modifier.height(4.dp))
        (0 until 60).chunked(10).forEach { row ->
            Row(Modifier.fillMaxWidth()) {
                row.forEach { m ->
                    TimeCell("%02d".format(m), m == minute, primary) {
                        onPick("%02d:%02d".format(hour, m))
                    }
                }
            }
        }
    }
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.TimeCell(
    text: String,
    selected: Boolean,
    primary: Color,
    onClick: () -> Unit
) {
    Box(
        Modifier.weight(1f).height(28.dp).padding(2.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) primary.copy(alpha = 0.22f) else Color.Transparent)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text, style = AppType.meta, color = if (selected) primary else Ink.ink)
    }
}

@Composable
fun ToggleChip(text: String, selected: Boolean, color: Color, onClick: () -> Unit) {
    QSelectionChip(text = text, selected = selected, accent = color, onClick = onClick)
}

@Composable
private fun QuickDate(text: String, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(7.dp)).background(Ink.surfaceHigh)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp, vertical = 4.dp)
    ) {
        Text(text, style = AppType.micro, color = Ink.muted)
    }
}


// ---------------- 回收站（D4 方案 B） ----------------

/**
 * 回收站面板的可测状态：entries 始终来自 Store 权威读，selected 只保留仍存在的条目。
 * 外部 Store 变更（Main 的 refresh tick）到达时用 [withEntries] 重算，
 * 避免“展开期间删除日程后要关掉重开才更新”。
 */
internal data class TrashPanelState(
    val entries: List<Store.TrashEntry> = emptyList(),
    val selected: Set<Long> = emptySet()
) {
    val allSelected: Boolean get() = entries.isNotEmpty() && selected.size == entries.size

    fun withEntries(latest: List<Store.TrashEntry>): TrashPanelState {
        val alive = latest.mapTo(LinkedHashSet()) { it.id }
        return copy(entries = latest, selected = selected.intersect(alive))
    }

    fun toggle(id: Long): TrashPanelState =
        copy(selected = if (id in selected) selected - id else selected + id)

    fun toggleAll(): TrashPanelState =
        copy(selected = if (allSelected) emptySet() else entries.mapTo(LinkedHashSet()) { it.id })
}

/**
 * 本机持久回收站（默认 30 天）：列表 / 单条恢复 / 彻底删除 / 多选批量恢复与删除 / 清空。
 * 恢复带回子任务与全部重复期；原清单已删除时回退收件箱并提示；检测到另一端更新时先确认。
 */
@Composable
fun TrashPanel(
    store: Store,
    onChanged: () -> Unit,
    onClose: () -> Unit,
    onToast: (String) -> Unit,
    trashRevision: Int = 0,
    modifier: Modifier = Modifier
) {
    var state by remember { mutableStateOf(TrashPanelState(store.trashEntries())) }
    var confirmPurge by remember { mutableStateOf<Set<Long>?>(null) }
    var confirmEmpty by remember { mutableStateOf(false) }
    var conflictEntry by remember { mutableStateOf<Store.TrashEntry?>(null) }
    val entries = state.entries

    fun reload() {
        state = state.withEntries(store.trashEntries())
    }

    // 外部 Store 变更（主列表删除/撤销/批量、同步入站、到期清理）后立即按同一权威状态重算；
    // 回收站内部动作仍各自 reload()。Main 的 refresh 已先重算左栏计数，故列表与计数一致。
    LaunchedEffect(trashRevision) {
        // 30 天到期清理只在读取时触发：若这次真清了条目，让左栏计数也走同一个 refresh。
        val purged = store.purgeExpiredTrash()
        reload()
        if (purged > 0) onChanged()
    }

    fun restoreOne(entry: Store.TrashEntry, force: Boolean = false) {
        val result = store.restoreTrash(entry.id, force = force)
        when {
            result == null -> onToast("恢复失败：条目已到期或被清除")
            result.conflict -> conflictEntry = entry
            else -> {
                val fallback = if (result.listFallback) "（原清单已删除）" else ""
                onToast("已恢复「${result.title}」到 ${result.listName ?: "收件箱"}$fallback")
            }
        }
        reload()
        onChanged()
    }

    fun restoreSelected() {
        var restored = 0
        var fallback = 0
        var conflict: Store.TrashEntry? = null
        state.selected.forEach { id ->
            val entry = entries.firstOrNull { it.id == id } ?: return@forEach
            val result = store.restoreTrash(id)
            when {
                result == null -> Unit
                result.conflict -> if (conflict == null) conflict = entry
                else -> {
                    restored++
                    if (result.listFallback) fallback++
                }
            }
        }
        reload()
        onChanged()
        val conflictNow = conflict
        when {
            conflictNow != null -> conflictEntry = conflictNow
            restored > 0 -> onToast(
                if (fallback > 0) "已恢复 $restored 条（$fallback 条原清单已删除，放入收件箱）"
                else "已恢复 $restored 条"
            )
        }
    }

    val now = System.currentTimeMillis()
    Column(modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 16.dp)) {
        PanelBar("回收站", onClose)
        Spacer(Modifier.height(6.dp))
        Text(
            "删除的日程在本机保留 ${Store.TRASH_RETENTION_DAYS} 天，可恢复；回收站不跨设备同步。",
            style = AppType.micro,
            color = Ink.faint
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            ToggleChip(
                "全选",
                state.allSelected,
                MaterialTheme.colorScheme.primary
            ) {
                state = state.toggleAll()
            }
            QButton(
                "恢复",
                ButtonRole.Secondary,
                onClick = { restoreSelected() },
                enabled = state.selected.isNotEmpty()
            )
            QButton(
                "彻底删除",
                ButtonRole.DestructiveTrigger,
                onClick = { if (state.selected.isNotEmpty()) confirmPurge = state.selected },
                enabled = state.selected.isNotEmpty()
            )
            QButton(
                "清空",
                ButtonRole.DestructiveTrigger,
                onClick = { if (entries.isNotEmpty()) confirmEmpty = true },
                enabled = entries.isNotEmpty()
            )
            Spacer(Modifier.weight(1f))
            Text("${entries.size} 条", style = AppType.micro, color = Ink.faint)
        }
        Spacer(Modifier.height(10.dp))
        if (entries.isEmpty()) {
            Text("回收站是空的", style = AppType.body, color = Ink.muted)
        } else {
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                entries.forEach { entry ->
                    TrashRow(
                        entry = entry,
                        now = now,
                        selected = entry.id in state.selected,
                        onToggleSelect = {
                            state = state.toggle(entry.id)
                        },
                        onRestore = { restoreOne(entry) },
                        onPurge = { confirmPurge = setOf(entry.id) }
                    )
                    Spacer(Modifier.height(6.dp))
                }
            }
        }
    }

    confirmPurge?.let { ids ->
        TaskConfirmDialog(
            title = "彻底删除？",
            message = "将永久删除回收站中的 ${ids.size} 条日程快照（含子任务与全部重复历史），不可恢复。",
            confirmText = "彻底删除",
            cancelText = "取消",
            onConfirm = {
                ids.forEach { store.purgeTrash(it) }
                confirmPurge = null
                reload()
                onChanged()
            },
            onDismiss = { confirmPurge = null }
        )
    }
    if (confirmEmpty) {
        TaskConfirmDialog(
            title = "清空回收站？",
            message = "将永久删除回收站中的全部 ${entries.size} 条快照，不可恢复。",
            confirmText = "清空回收站",
            cancelText = "取消",
            onConfirm = {
                store.emptyTrash()
                confirmEmpty = false
                reload()
                onChanged()
            },
            onDismiss = { confirmEmpty = false }
        )
    }
    conflictEntry?.let { entry ->
        TaskConfirmDialog(
            title = "另一端已有更新的改动",
            message = "「${entry.title}」在删除后已被其它设备修改或永久删除。继续恢复会用回收站里的旧快照覆盖，确定恢复？",
            confirmText = "仍然恢复",
            cancelText = "取消",
            onConfirm = {
                conflictEntry = null
                restoreOne(entry, force = true)
            },
            onDismiss = { conflictEntry = null }
        )
    }
}

@Composable
private fun TrashRow(
    entry: Store.TrashEntry,
    now: Long,
    selected: Boolean,
    onToggleSelect: () -> Unit,
    onRestore: () -> Unit,
    onPurge: () -> Unit
) {
    val stamp = DateTimeFormatter.ofPattern("MM-dd HH:mm")
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                else Ink.surfaceHigh.copy(alpha = 0.5f)
            )
            .clickable(onClick = onToggleSelect)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(entry.title, style = AppType.body, color = Ink.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val meta = buildList {
                entry.listName?.takeIf { it.isNotBlank() }?.let { add(it) }
                entry.dueAt?.let { add(Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).format(stamp)) }
                add("删除于 ${Instant.ofEpochMilli(entry.deletedAt).atZone(ZoneId.systemDefault()).format(stamp)}")
                add("剩 ${entry.daysLeft(now)} 天")
                if (entry.subtaskCount > 0) add("${entry.subtaskCount} 个子任务")
                if (entry.repeating) add("重复")
            }.joinToString(" · ")
            Text(meta, style = AppType.micro, color = Ink.faint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Text(
            "恢复",
            style = AppType.micro,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).clickable(onClick = onRestore)
                .padding(horizontal = 6.dp, vertical = 4.dp)
        )
        QButton("彻底删除", ButtonRole.DestructiveTrigger, onClick = onPurge)
    }
}

// ---------------- 重复日程：编辑区与确认弹窗 ----------------

/**
 * 通用确认弹窗（重复/逾期体系的停止、删除确认共用）：模态 DialogScrim + 标题/正文/取消/确认。
 * Esc 与点击遮罩 = 取消（onDismiss）。
 */
@Composable
internal fun TaskConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    cancelText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmDanger: Boolean = true
) {
    QConfirmDialog(
        title = title,
        message = message,
        confirmText = confirmText,
        cancelText = cancelText,
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        danger = confirmDanger
    )
}

/**
 * 完成积压询问弹窗：“本次已完成。还有 N 次逾期未完成，是否全部跳过？”
 * 按钮：暂不跳过（关闭，保留）/ 全部跳过（调用方调 store.skipOverdueBacklog）。
 * Esc / 点击遮罩 = 暂不跳过。
 */
@Composable
internal fun BacklogPromptDialog(
    title: String,
    overdueOthers: Int,
    onKeep: () -> Unit,
    onSkipAll: () -> Unit
) {
    val keepFocus = remember { FocusRequester() }
    val skipFocus = remember { FocusRequester() }
    DialogScrim(
        onClose = onKeep,
        initialFocus = keepFocus,
        firstFocus = keepFocus,
        lastFocus = skipFocus
    ) {
        Column(
            Modifier.width(430.dp).clip(RoundedCornerShape(20.dp))
                .background(Ink.surface).border(1.dp, Ink.outline, RoundedCornerShape(20.dp))
                .padding(20.dp)
        ) {
            Text("重复日程 · 逾期积压", style = AppType.label, color = Ink.faint)
            Spacer(Modifier.height(6.dp))
            Text(
                title,
                style = AppType.section,
                color = Ink.ink,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(10.dp))
            Text(
                TaskRepeatUi.backlogPromptText(overdueOthers),
                style = AppType.body,
                color = Ink.ink.copy(alpha = 0.9f)
            )
            Spacer(Modifier.height(6.dp))
            Text(
                "「全部跳过」只把其余逾期未完成期标记为跳过（不记完成）；今天及未来的期不受影响。可稍后按 Ctrl+Z 撤销。",
                style = AppType.micro,
                color = Ink.muted
            )
            Spacer(Modifier.height(16.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Spacer(Modifier.weight(1f))
                ActionButton(
                    TaskRepeatUi.backlogKeepText(),
                    false,
                    modifier = Modifier.focusRequester(keepFocus),
                    onClick = onKeep
                )
                ActionButton(
                    TaskRepeatUi.backlogSkipText(),
                    true,
                    modifier = Modifier.focusRequester(skipFocus),
                    onClick = onSkipAll
                )
            }
        }
    }
}

/**
 * 编辑器的「重复」区：
 * 不重复 / 每周固定几天（星期圆点，模仿习惯编辑器）/ 每隔 N 天（− N ＋ 步进，1..90）；
 * 结束条件：永不结束 / 截止日期（yyyy-MM-dd 文本）；逾期自动跳过（默认关）；第一期预览；关闭重复时的停止提示。
 * 所有校验与文案在 [TaskRepeatUi] 中（纯函数可测），这里只负责展示与回调。
 */
@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun RepeatEditorSection(
    enabled: Boolean,
    onEnabledChange: (Boolean) -> Unit,
    mode: String,
    onModeChange: (String) -> Unit,
    weekdays: Int,
    onToggleWeekday: (Int) -> Unit,
    intervalDays: Int,
    onIntervalDaysChange: (Int) -> Unit,
    endEnabled: Boolean,
    onEndEnabledChange: (Boolean) -> Unit,
    endText: String,
    onEndTextChange: (String) -> Unit,
    autoSkip: Boolean,
    onAutoSkipChange: (Boolean) -> Unit,
    stopHintShown: Boolean,
    today: LocalDate,
    previewAnchorEpochDay: Long
) {
    val primary = MaterialTheme.colorScheme.primary
    SectionLabel("重复")
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        ToggleChip("不重复", !enabled, primary) { onEnabledChange(false) }
        ToggleChip("重复", enabled, primary) { onEnabledChange(true) }
    }
    if (!enabled) {
        if (stopHintShown) {
            Spacer(Modifier.height(6.dp))
            Text(
                "关闭重复后：保留当前最早一期为普通任务，其余所有待完成期（包括今天及未来的）会跳过，历史保留。保存前会再次确认。",
                style = AppType.micro,
                color = Ink.warning
            )
        }
        return
    }
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        ToggleChip("每周固定几天", mode == RepeatRule.MODE_WEEKLY, primary) { onModeChange(RepeatRule.MODE_WEEKLY) }
        ToggleChip("每隔 N 天", mode == RepeatRule.MODE_INTERVAL, primary) { onModeChange(RepeatRule.MODE_INTERVAL) }
    }
    Spacer(Modifier.height(8.dp))
    if (mode == RepeatRule.MODE_WEEKLY) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TaskRepeatUi.weekdayShortLabels.forEachIndexed { index, label ->
                val on = (weekdays shr index) and 1 == 1
                Box(
                    Modifier.size(32.dp).clip(CircleShape)
                        .background(if (on) primary.copy(alpha = 0.20f) else Ink.surfaceHigh)
                        .border(
                            1.dp,
                            if (on) primary.copy(alpha = 0.6f) else Ink.outline,
                            CircleShape
                        )
                        .clickable { onToggleWeekday(index) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        label,
                        style = AppType.meta,
                        color = if (on) primary else Ink.muted
                    )
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            TaskRepeatUi.weekdaysSummary(weekdays) + "（到期日的时分用于每一期）",
            style = AppType.micro,
            color = Ink.faint
        )
    } else {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("每隔", style = AppType.body, color = Ink.muted)
            Spacer(Modifier.width(8.dp))
            QButton("−", ButtonRole.Stepper, onClick = {
                onIntervalDaysChange((intervalDays - 1).coerceAtLeast(RepeatRule.MIN_INTERVAL_DAYS))
            }, enabled = intervalDays > RepeatRule.MIN_INTERVAL_DAYS)
            Text(
                "$intervalDays",
                style = AppType.section,
                color = Ink.ink,
                modifier = Modifier.padding(horizontal = 14.dp)
            )
            QButton("＋", ButtonRole.Stepper, onClick = {
                onIntervalDaysChange((intervalDays + 1).coerceAtMost(RepeatRule.MAX_INTERVAL_DAYS))
            }, enabled = intervalDays < RepeatRule.MAX_INTERVAL_DAYS)
            Spacer(Modifier.width(8.dp))
            Text("天", style = AppType.body, color = Ink.muted)
        }
        Spacer(Modifier.height(5.dp))
        Text(
            "每 ${intervalDays} 天一期（${RepeatRule.MIN_INTERVAL_DAYS}–${RepeatRule.MAX_INTERVAL_DAYS}）",
            style = AppType.micro,
            color = Ink.faint
        )
    }
    Spacer(Modifier.height(10.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                ToggleChip("永不结束", !endEnabled, primary) { onEndEnabledChange(false) }
        ToggleChip("截止日期", endEnabled, primary) { onEndEnabledChange(true) }
        if (endEnabled) {
            DatePickerField(
                value = endText,
                onValueChange = onEndTextChange,
                placeholder = "yyyy-MM-dd",
                modifier = Modifier.width(132.dp),
                today = today
            )
        }
    }
    Spacer(Modifier.height(8.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        ToggleChip("逾期自动跳过：${if (autoSkip) "开" else "关"}", autoSkip, primary) { onAutoSkipChange(!autoSkip) }
    }
    Spacer(Modifier.height(5.dp))
    Text(
        autoSkipHint(autoSkip),
        style = AppType.micro,
        color = Ink.faint
    )
    val draft = TaskRepeatDraft(
        mode = mode,
        weekdays = if (mode == RepeatRule.MODE_WEEKLY) weekdays else RepeatRule.ALL_WEEKDAYS,
        intervalDays = if (mode == RepeatRule.MODE_INTERVAL) intervalDays else RepeatRule.DEFAULT_INTERVAL_DAYS,
        endEpochDay = null,
        autoSkipOverdue = autoSkip
    )
    val anchor = TaskRepeatRules.anchorEpochDay(
        dueAt = null,
        startAt = null,
        endAt = null,
        zone = ZoneId.systemDefault(),
        todayEpochDay = previewAnchorEpochDay
    )
    // 截止日期早于今天（且会重锚）时预览仍给第一期，但提示以校验错误为准。
    TaskRepeatUi.firstPeriodPreview(draft, anchor, today.toEpochDay())?.let {
        Spacer(Modifier.height(5.dp))
        Text(it, style = AppType.micro, color = Ink.muted)
    }
}
