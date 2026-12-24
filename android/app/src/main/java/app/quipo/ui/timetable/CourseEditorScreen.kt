package app.quipo.ui.timetable

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.quipo.data.Course
import app.quipo.domain.CourseRules
import app.quipo.domain.editorWeeks
import app.quipo.domain.encodeWeeks
import app.quipo.ui.theme.ButtonRole
import app.quipo.ui.theme.ButtonTokens
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space

/**
 * 单个格子的课程编辑页。
 *
 * 从课表点某个空格进来时 [existing] 为空、直接以被点的星期/节次预填；
 * 点已有课程则载入它的全部字段。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CourseEditorScreen(
    existing: Course?,
    defaultWeekday: Int,
    defaultStartPeriod: Int,
    periodCount: Int,
    totalWeeks: Int,
    /** 用于保存前的重叠提示（允许重叠，但要明确确认）。 */
    allCourses: List<Course> = emptyList(),
    /** 周末列当前是否可见：新建/改到周末时自动打开，避免生成"看不见的课"。 */
    showWeekends: Boolean = true,
    onRequestShowWeekends: () -> Unit = {},
    onSave: (Course) -> Unit,
    onDelete: (Course) -> Unit,
    onBack: () -> Unit
) {
    // 复制课程时把 editingExisting 置空：保存会生成新 id/uuid/HLC，取消不落库。
    var editingExisting by remember { mutableStateOf(existing) }
    var name by remember { mutableStateOf(existing?.name ?: "") }
    var room by remember { mutableStateOf(existing?.room ?: "") }
    var teacher by remember { mutableStateOf(existing?.teacher ?: "") }
    var note by remember { mutableStateOf(existing?.note ?: "") }
    var weekday by remember { mutableStateOf(existing?.weekday ?: defaultWeekday) }
    var startPeriod by remember { mutableStateOf(existing?.startPeriod ?: defaultStartPeriod) }
    var endPeriod by remember { mutableStateOf(existing?.endPeriod ?: defaultStartPeriod) }
    // 旧数据 weeks="" 表示"每周"：编辑时显式展开成全周，保存后变成显式集合。
    var weeks by remember {
        mutableStateOf(editorWeeks(existing?.weeks.orEmpty(), totalWeeks))
    }
    var color by remember { mutableStateOf(existing?.color ?: 0) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showDiscardConfirm by remember { mutableStateOf(false) }
    var errors by remember { mutableStateOf(emptyList<String>()) }
    var pendingConflicts by remember { mutableStateOf<List<Course>?>(null) }

    /*
     * 编辑已有课程时，courses 流可能晚于本页到达（冷启动/进程恢复）。
     * 之前 remember 没有 key，existing 晚到也不会回填，点保存甚至会新建一条课。
     * 按 existing.id 变化回填一次；用户已经动过的字段不覆盖，避免把正在输入的内容冲掉。
     */
    var touched by remember { mutableStateOf(emptySet<CourseEditorField>()) }
    fun touch(field: CourseEditorField) {
        touched = touched + field
    }
    var syncedId by remember { mutableStateOf(existing?.id) }
    LaunchedEffect(existing?.id) {
        val loaded = existing ?: return@LaunchedEffect
        if (syncedId == loaded.id) return@LaunchedEffect
        syncedId = loaded.id
        editingExisting = loaded
        if (CourseEditorField.Name !in touched) name = loaded.name
        if (CourseEditorField.Room !in touched) room = loaded.room
        if (CourseEditorField.Teacher !in touched) teacher = loaded.teacher
        if (CourseEditorField.Time !in touched) {
            weekday = loaded.weekday
            startPeriod = loaded.startPeriod
            endPeriod = loaded.endPeriod
        }
        if (CourseEditorField.Weeks !in touched) {
            // 旧数据 weeks="" 表示每周：晚到回填必须展开成全周，不能变成空集
            weeks = editorWeeks(loaded.weeks, totalWeeks)
        }
        if (CourseEditorField.Color !in touched) color = loaded.color
        if (CourseEditorField.Note !in touched) note = loaded.note
    }
    val dirty = hasUnsavedCourseEdits(touched)

    val allWeeks = (1..totalWeeks).toSet()
    val weekdayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    val noteCounter = courseNoteCounter(note)

    fun buildCandidate(): Course = (editingExisting ?: Course(name = name)).copy(
        name = CourseRules.truncate(name.trim(), CourseRules.MAX_NAME),
        room = CourseRules.truncate(room.trim(), CourseRules.MAX_ROOM),
        teacher = CourseRules.truncate(teacher.trim(), CourseRules.MAX_TEACHER),
        note = CourseRules.truncate(note.trim(), CourseRules.MAX_NOTE),
        weekday = weekday.coerceIn(1, 7),
        startPeriod = startPeriod.coerceIn(1, periodCount.coerceAtLeast(1)),
        endPeriod = endPeriod.coerceIn(1, periodCount.coerceAtLeast(1))
            .coerceAtLeast(startPeriod.coerceIn(1, periodCount.coerceAtLeast(1))),
        // 校验已保证至少一周且都在学期范围内；保存显式集合，不再写空串“每周”。
        weeks = encodeWeeks(weeks),
        color = color.coerceIn(0, CourseRules.COLOR_COUNT - 1)
    )

    fun trySave() {
        val candidate = buildCandidate()
        val validation = CourseRules.validate(
            name = name, room = room, teacher = teacher, note = note,
            weekday = weekday, startPeriod = startPeriod, endPeriod = endPeriod,
            periodCount = periodCount, color = color, weeks = weeks, totalWeeks = totalWeeks
        )
        errors = validation
        if (validation.isNotEmpty()) return
        val conflicts = CourseRules.conflicts(candidate, allCourses)
        if (conflicts.isNotEmpty()) {
            pendingConflicts = conflicts
        } else {
            onSave(candidate)
        }
    }

    /** 顶栏返回/系统返回：有改动先确认，避免草稿被静默丢弃。 */
    fun requestExit() {
        if (dirty) showDiscardConfirm = true else onBack()
    }

    BackHandler(
        enabled = !showDiscardConfirm && pendingConflicts == null && !confirmDelete
    ) { requestExit() }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        when {
                            editingExisting == null && existing != null -> "复制课程"
                            editingExisting == null -> "添加课程"
                            else -> "编辑课程"
                        }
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
                    if (errors.isNotEmpty()) {
                        Surface(
                            color = MaterialTheme.colorScheme.errorContainer,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = Space.pageGutter, vertical = Space.s)
                                .semantics(mergeDescendants = true) {
                                    liveRegion = LiveRegionMode.Polite
                                }
                        ) {
                            Column(Modifier.padding(horizontal = Space.m, vertical = Space.s)) {
                                Text(
                                    text = "无法保存，请检查：",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                errors.forEach { message ->
                                    Text(
                                        text = "• $message",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                    }
                    Box(Modifier.padding(horizontal = Space.pageGutter, vertical = Space.m)) {
                        val saveSpec = ButtonTokens.spec(ButtonRole.Primary)
                        val saveColors = ButtonTokens.colors(ButtonRole.Primary)
                        Button(
                            onClick = { trySave() },
                            shape = RoundedCornerShape(saveSpec.corner),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = saveColors.container,
                                contentColor = saveColors.content
                            ),
                            modifier = Modifier.fillMaxWidth().height(saveSpec.minHeight)
                        ) { Text("保存课程") }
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
                .padding(horizontal = Space.pageGutter)
        ) {
            Spacer(Modifier.height(Space.s))

            OutlinedTextField(
                value = name,
                onValueChange = {
                    name = it
                    touch(CourseEditorField.Name)
                },
                label = { Text("课程名（必填）") },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(Space.s))
            OutlinedTextField(
                value = room,
                onValueChange = {
                    room = it
                    touch(CourseEditorField.Room)
                },
                label = { Text("教室（可选）") },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(Space.s))
            OutlinedTextField(
                value = teacher,
                onValueChange = {
                    teacher = it
                    touch(CourseEditorField.Teacher)
                },
                label = { Text("老师（可选）") },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(Space.l))

            // ---------- 星期 + 节次范围 ----------
            SectionLabel("上课时间")
            Spacer(Modifier.height(Space.s))
            WeekdayPicker(
                weekday = weekday,
                modifier = Modifier.fillMaxWidth(),
                onPick = {
                    weekday = it
                    touch(CourseEditorField.Time)
                    // 周末列被隐藏时，改到周六/周日要自动打开，不能静默生成看不见的课
                    if (app.quipo.domain.TimetableWire.shouldAutoShowWeekends(it, showWeekends)) {
                        onRequestShowWeekends()
                    }
                }
            )
            Spacer(Modifier.height(Space.s))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                PeriodPicker(
                    label = "起始节",
                    value = startPeriod,
                    range = 1..periodCount,
                    modifier = Modifier.weight(1f),
                    onPick = {
                        startPeriod = it
                        touch(CourseEditorField.Time)
                        if (endPeriod < it) {
                            endPeriod = it
                        }
                    }
                )
                PeriodPicker(
                    label = "结束节",
                    value = endPeriod,
                    range = startPeriod..periodCount,
                    modifier = Modifier.weight(1f),
                    onPick = {
                        endPeriod = it
                        touch(CourseEditorField.Time)
                    }
                )
            }

            Spacer(Modifier.height(Space.l))

            // ---------- 周次 ----------
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("上课周数")
                Spacer(Modifier.weight(1f))
                FilterChip(
                    selected = weeks == allWeeks,
                    onClick = {
                        weeks = allWeeks
                        touch(CourseEditorField.Weeks)
                    },
                    label = { Text("全选") },
                    shape = MaterialTheme.shapes.small
                )
                Spacer(Modifier.width(Space.xs))
                FilterChip(
                    selected = weeks.isNotEmpty() && weeks.all { it % 2 == 1 },
                    onClick = {
                        weeks = (1..totalWeeks).filter { it % 2 == 1 }.toSet()
                        touch(CourseEditorField.Weeks)
                    },
                    label = { Text("单周") },
                    shape = MaterialTheme.shapes.small
                )
                Spacer(Modifier.width(Space.xs))
                FilterChip(
                    selected = weeks.isNotEmpty() && weeks.all { it % 2 == 0 },
                    onClick = {
                        weeks = (1..totalWeeks).filter { it % 2 == 0 }.toSet()
                        touch(CourseEditorField.Weeks)
                    },
                    label = { Text("双周") },
                    shape = MaterialTheme.shapes.small
                )
            }
            Spacer(Modifier.height(Space.s))
            WeekPicker(
                totalWeeks = totalWeeks,
                selected = weeks,
                onToggle = { week ->
                    weeks = if (week in weeks) weeks - week else weeks + week
                    touch(CourseEditorField.Weeks)
                }
            )

            Spacer(Modifier.height(Space.l))

            // ---------- 配色 ----------
            SectionLabel("颜色")
            Spacer(Modifier.height(Space.s))
            Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
                ListPalette.colors.indices.chunked(6).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.xs)) {
                        row.forEach { index ->
                            ColorDot(
                                index = index,
                                selected = index == color
                            ) {
                                color = index
                                touch(CourseEditorField.Color)
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(Space.l))

            // ---------- 备注（最后，多行） ----------
            OutlinedTextField(
                value = note,
                onValueChange = {
                    note = it
                    touch(CourseEditorField.Note)
                },
                label = { Text("备注（可选）") },
                placeholder = { Text("多行纯文本，例如作业、教室变更") },
                minLines = 2,
                maxLines = 6,
                supportingText = {
                    Text(
                        text = noteCounter.text,
                        color = if (noteCounter.overLimit) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                },
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(Space.xl))

            if (editingExisting != null) {
                OutlinedButton(
                    onClick = {
                        val source = editingExisting ?: return@OutlinedButton
                        // 复制：全部字段已在本地状态里；换标题、清 id（未保存的新课程）
                        name = CourseRules.copyName(source.name)
                        touch(CourseEditorField.Name)
                        touch(CourseEditorField.Actions)
                        editingExisting = null
                        syncedId = null
                        confirmDelete = false
                        errors = emptyList()
                    },
                    shape = RoundedCornerShape(ButtonTokens.spec(ButtonRole.Secondary).corner),
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) { Text("复制课程") }
                Spacer(Modifier.height(Space.s))
            }

            if (editingExisting != null) {
                TextButton(
                    onClick = { confirmDelete = true },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = MaterialTheme.colorScheme.error
                    ),
                    modifier = Modifier.fillMaxWidth().height(48.dp)
                ) { Text("删除课程") }
            }

            Spacer(Modifier.height(Space.xxl))
        }
    }

    if (confirmDelete && editingExisting != null) {
        val deleting = editingExisting ?: return
        val keepCourseFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { keepCourseFocus.requestFocus() }
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除课程") },
            text = {
                Text(
                    "「${deleting.name}」会从课表里移除，它的课程提醒也会一并取消。" +
                        "课表里的课程只是虚拟展示，不会生成日程任务。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    onDelete(deleting)
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmDelete = false },
                    modifier = Modifier.focusRequester(keepCourseFocus)
                ) { Text("取消") }
            }
        )
    }

    pendingConflicts?.let { conflicts ->
        val keepEditingFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { keepEditingFocus.requestFocus() }
        AlertDialog(
            onDismissRequest = { pendingConflicts = null },
            title = { Text("课程时间重叠") },
            text = {
                Column {
                    Text("与以下课程在相同星期、相邻节次且周次有交集（仍可继续保存）：")
                    Spacer(Modifier.height(Space.s))
                    conflicts.forEach { course ->
                        Text(
                            text = "• " + CourseRules.describe(course, weekdayNames),
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingConflicts = null
                    onSave(buildCandidate())
                }) { Text("仍然保存", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingConflicts = null },
                    modifier = Modifier.focusRequester(keepEditingFocus)
                ) { Text("返回修改") }
            }
        )
    }

    if (showDiscardConfirm) {
        val keepEditingFocus = remember { FocusRequester() }
        LaunchedEffect(Unit) { keepEditingFocus.requestFocus() }
        AlertDialog(
            onDismissRequest = { showDiscardConfirm = false },
            title = { Text("有未保存的修改") },
            text = { Text("返回会丢弃这些修改。") },
            confirmButton = {
                TextButton(onClick = {
                    showDiscardConfirm = false
                    onBack()
                }) {
                    Text("放弃修改", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDiscardConfirm = false },
                    modifier = Modifier.focusRequester(keepEditingFocus)
                ) { Text("继续编辑") }
            }
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface
    )
}

@Composable
private fun PeriodPicker(
    label: String,
    value: Int,
    range: IntRange,
    modifier: Modifier = Modifier,
    onPick: (Int) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        Surface(
            onClick = { expanded = true },
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(horizontal = Space.m, vertical = Space.s)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "第 $value 节",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Icon(
                        Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            range.forEach { p ->
                DropdownMenuItem(
                    text = { Text("第 $p 节") },
                    onClick = {
                        expanded = false
                        onPick(p)
                    }
                )
            }
        }
    }
}

@Composable
private fun WeekdayPicker(
    weekday: Int,
    modifier: Modifier = Modifier,
    onPick: (Int) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val names = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    Box(modifier = modifier) {
        Surface(
            onClick = { expanded = true },
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(horizontal = Space.m, vertical = Space.s)) {
                Text(
                    text = "星期",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = names[weekday - 1],
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Icon(
                        Icons.Default.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            names.forEachIndexed { index, label ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = {
                        expanded = false
                        onPick(index + 1)
                    }
                )
            }
        }
    }
}

/** 周次多选：每行 7 个。 */
@Composable
private fun WeekPicker(totalWeeks: Int, selected: Set<Int>, onToggle: (Int) -> Unit) {
    Column {
        (1..totalWeeks).chunked(7).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Space.xs)
            ) {
                row.forEach { week ->
                    val checked = week in selected
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .selectable(
                                selected = checked,
                                role = Role.Checkbox,
                                onClick = { onToggle(week) }
                            )
                            .semantics { contentDescription = "第 $week 周" },
                        contentAlignment = Alignment.Center
                    ) {
                        // 视觉仍是 36dp 小方块，可点区域扩到整格 44dp 高
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .background(
                                    color = if (checked) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.surfaceContainerLow,
                                    shape = RoundedCornerShape(10.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "$week",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (checked) MaterialTheme.colorScheme.onPrimary
                                else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(Space.xs))
        }
    }
}

@Composable
private fun ColorDot(index: Int, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(44.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = "颜色 ${index + 1}" },
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .background(ListPalette.color(index), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Text(
                    text = "✓",
                    style = MaterialTheme.typography.labelLarge,
                    color = ListPalette.textOn(index)
                )
            }
        }
    }
}
