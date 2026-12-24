package app.quipo.ui.timetable

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.quipo.domain.PeriodTime
import app.quipo.domain.TimetableSettings
import app.quipo.domain.formatMinute
import app.quipo.domain.hasCustomPeriods
import app.quipo.domain.maxPeriodDuration
import app.quipo.domain.periodsWillBeRebuilt
import app.quipo.domain.periodsWithinDay
import app.quipo.domain.reflowAfter
import app.quipo.domain.semesterFromPickerMillis
import app.quipo.domain.semesterPickerMillis
import app.quipo.ui.theme.Space

/**
 * 课表基础设置：学期起点、总周数、是否周末。
 *
 * 这里的「开始上课时间」用户填任意一天，内部会回溯到那一周的周一，
 * 因为周次计算必须从周一起算。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TimetableSettingsScreen(
    settings: TimetableSettings,
    onChange: (TimetableSettings) -> Unit,
    onOpenPeriods: () -> Unit,
    onOpenArchives: () -> Unit,
    /**
     * 开始新课表：先归档再清空。归档成功回调 true；归档失败时课程不会被清空、回调 false。
     * 上层（ScheduleApp）负责把回调接到 `ScheduleViewModel.archiveAndReset`。
     */
    onReset: (onDone: (Boolean) -> Unit) -> Unit,
    /** 另一台设备同步过来的非默认设置刚替换了本机值：显示一次提示。 */
    remoteNotice: Boolean = false,
    onDismissRemoteNotice: () -> Unit = {},
    /** 新保存被拒绝时的中文原因（例如全 0 节 → “至少保留1节”）。 */
    errorMessage: String? = null,
    onBack: () -> Unit
) {
    var showDatePicker by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var resetError by remember { mutableStateOf<String?>(null) }
    val today = app.quipo.ui.repeat.LocalToday.current

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("课表设置") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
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
            if (remoteNotice) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "已采用另一台设备的课表设置",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = onDismissRemoteNotice) { Text("知道了") }
                    }
                }
                Spacer(Modifier.height(Space.s))
            }
            errorMessage?.let { message ->
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s)
                    )
                }
                Spacer(Modifier.height(Space.s))
            }
            Text(
                text = "基本设置",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )

            SettingRow(
                title = "开始上课时间",
                subtitle = "填任意一天都会回溯到那一周的周一",
                value = "${settings.semesterMonday.year}/${
                    "%02d".format(settings.semesterMonday.monthValue)
                }/${"%02d".format(settings.semesterMonday.dayOfMonth)}"
            ) { showDatePicker = true }

            SettingRow(
                title = "当前周数",
                subtitle = "根据开学日期算出来的，今天在第 ${settings.weekOf(today)} 周",
                value = "第 ${settings.weekOf(today)} 周"
            ) { }

            StepperRow(
                title = "本学期总周数",
                subtitle = "确定课表的范围",
                value = settings.totalWeeks,
                range = 1..40,
                onValueChange = {
                    onChange(
                        settings.copy(
                            totalWeeks = it,
                            periods = settings.periods
                        )
                    )
                }
            )
            if (settings.totalWeeks > 40) {
                Text(
                    text = "旧数据超过 40 周：仅保守显示，新设置请调到 40 周以内。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // 开关必须和文字同一行；整行可点，不用精确点中那个小开关
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onChange(settings.copy(showWeekends = !settings.showWeekends)) }
                    .padding(vertical = Space.m),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("是否显示周末", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "周末有课再打开",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.showWeekends,
                    onCheckedChange = { onChange(settings.copy(showWeekends = it)) }
                )
            }

            HorizontalDivider(Modifier.padding(vertical = Space.s))

            // 默认打开：本周没有的课也画出来，灰色占位
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        onChange(settings.copy(showInactiveCourses = !settings.showInactiveCourses))
                    }
                    .padding(vertical = Space.m),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("显示非本周课程", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "本周没有的课也用灰色画在课表上，被本周课程覆盖的位置不显示",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = settings.showInactiveCourses,
                    onCheckedChange = { onChange(settings.copy(showInactiveCourses = it)) }
                )
            }

            HorizontalDivider(Modifier.padding(vertical = Space.s))

            Text(
                text = "节次与作息",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            SettingRow(
                title = "课表设置",
                subtitle = "共 ${settings.periodCount} 节 · 每节 ${settings.periodMinutes} 分钟",
                value = ">"
            ) { onOpenPeriods() }

            SettingRow(
                title = "以往课表",
                subtitle = "开始新课表时自动归档到这里（只保存在本设备，不同步；会进本机备份）",
                value = ">"
            ) { onOpenArchives() }

            Spacer(Modifier.height(Space.s))
            Text(
                text = "课表设置与课程会跨设备同步；以往课表归档只在本机，不参与同步。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(Space.xl))

            Button(
                onClick = { confirmReset = true },
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                    contentColor = MaterialTheme.colorScheme.error
                ),
                modifier = Modifier.fillMaxWidth().height(52.dp)
            ) { Text("开始新课表（归档并清空）") }

            // 归档失败时留在本页并明确告知：课程没有被清空，可以重试
            resetError?.let { message ->
                Spacer(Modifier.height(Space.s))
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics(mergeDescendants = true) {
                            liveRegion = LiveRegionMode.Polite
                        }
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s)
                    )
                }
            }

            Spacer(Modifier.height(Space.xxl))
        }
    }

    if (showDatePicker) {
        val state = rememberDatePickerState(
            initialSelectedDateMillis = semesterPickerMillis(settings.semesterMonday)
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    val millis = state.selectedDateMillis
                    if (millis != null) {
                        val picked = semesterFromPickerMillis(millis)
                        onChange(settings.copy(semesterMonday = TimetableSettings.mondayOf(picked)))
                    }
                    showDatePicker = false
                }) { Text("确定") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("取消") }
            }
        ) {
            DatePicker(state = state)
        }
    }

    if (confirmReset) {
        val keepFocus = remember { FocusRequester() }
        androidx.compose.runtime.LaunchedEffect(Unit) { keepFocus.requestFocus() }
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("开始新课表") },
            text = {
                Text(
                    "当前课表里的所有课程会被清空，课程提醒也会一并取消（课程只是虚拟展示，不会生成日程任务）。" +
                        "旧课表会归档到「以往课表」，但历史只保存在本设备（不同步到 PC，会进本机备份），" +
                        "建议重要课表先截图留档。清空课程会同步到其它已登录设备。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    resetError = null
                    onReset { archived ->
                        if (!archived) {
                            resetError = "归档失败，课程未清空，请重试。"
                        }
                    }
                }) { Text("清空并开始", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmReset = false },
                    modifier = Modifier.focusRequester(keepFocus)
                ) { Text("取消") }
            }
        )
    }
}

/** 课表设置 · 节次与作息：先按参数生成，再逐节微调。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PeriodSettingsScreen(
    settings: TimetableSettings,
    onChange: (TimetableSettings) -> Unit,
    errorMessage: String? = null,
    onBack: () -> Unit
) {
    var editing by remember { mutableStateOf<Int?>(null) }
    var confirmRegenerate by remember { mutableStateOf(false) }
    var pendingPeriodChange by remember { mutableStateOf<TimetableSettings?>(null) }

    /** 会触发 normalize 重建节次的改动先确认；普通字段改动即时生效。 */
    fun requestChange(next: TimetableSettings) {
        if (periodsWillBeRebuilt(next)) {
            pendingPeriodChange = next
        } else {
            onChange(next)
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("课表设置") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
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
            Text(
                text = "每天节数",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            StepperRow("上午", "从 08:00 开始", settings.morningCount, 0..8) {
                requestChange(settings.copy(morningCount = it))
            }
            StepperRow("下午", "从 14:00 开始", settings.afternoonCount, 0..8) {
                requestChange(settings.copy(afternoonCount = it))
            }
            StepperRow("晚上", "从 19:00 开始", settings.eveningCount, 0..8) {
                requestChange(settings.copy(eveningCount = it))
            }

            errorMessage?.let { message ->
                Spacer(Modifier.height(Space.s))
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s)
                    )
                }
            }

            Text(
                text = "每天共 ${settings.morningCount + settings.afternoonCount + settings.eveningCount} 节（至少 1 节、最多 24 节）。" +
                    "改上午/下午/晚上节数会重建作息并重置逐节自定义；只改时长/课间不会自动重排，请点下方按钮重新生成。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(Space.m))
            Text(
                text = "时长",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            StepperRow(
                title = "每节课",
                subtitle = "5 分钟一档",
                value = settings.periodMinutes,
                range = TimetableSettings.MIN_PERIOD_MINUTES..TimetableSettings.MAX_PERIOD_MINUTES,
                step = 5,
                unit = "分钟"
            ) { requestChange(settings.copy(periodMinutes = it)) }
            StepperRow(
                title = "课间休息",
                subtitle = "5 分钟一档",
                value = settings.breakMinutes,
                range = 0..30,
                step = 5,
                unit = "分钟"
            ) { requestChange(settings.copy(breakMinutes = it)) }

            Spacer(Modifier.height(Space.m))
            Button(
                onClick = { confirmRegenerate = true },
                modifier = Modifier.fillMaxWidth().height(48.dp)
            ) { Text("按上面参数重新生成作息") }
            Spacer(Modifier.height(Space.xs))
            Text(
                text = if (hasCustomPeriods(settings)) {
                    "当前有逐节自定义时间；重新生成会全部重置。"
                } else {
                    "会按上面的参数重排全部节次时间。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(Modifier.height(Space.m))
            Text(
                text = "生成的作息（可逐节修改）",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(Space.xs))

            settings.periods.forEachIndexed { index, period ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 2.dp)
                        .heightIn(min = 48.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerLow,
                            RoundedCornerShape(12.dp)
                        )
                        .clickable { editing = index }
                        .padding(horizontal = Space.m, vertical = Space.s),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${index + 1}",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.width(28.dp)
                    )
                    Text(
                        text = settings.sectionOf(index),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.width(34.dp)
                    )
                    Text(
                        text = "${period.startText} – ${period.endText}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.weight(1f))
                    Text(
                        text = "修改",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }

            Spacer(Modifier.height(Space.xxl))
        }
    }

    editing?.let { index ->
        PeriodEditDialog(
            index = index,
            period = settings.periods[index],
            onDismiss = { editing = null },
            onConfirm = { updated ->
                val list = settings.periods.toMutableList()
                list[index] = updated
                // 这一节变长/推迟后，后面几节必须跟着顺延，否则会出现时间重叠
                val reflowed = reflowAfter(list, index, settings.breakMinutes)
                if (!periodsWithinDay(reflowed)) {
                    "后面的节次会超过 24:00，请缩短时长或提前开始时间"
                } else {
                    onChange(settings.copy(periods = reflowed))
                    editing = null
                    null
                }
            }
        )
    }

    if (confirmRegenerate) {
        val keepFocus = remember { FocusRequester() }
        androidx.compose.runtime.LaunchedEffect(Unit) { keepFocus.requestFocus() }
        AlertDialog(
            onDismissRequest = { confirmRegenerate = false },
            title = { Text("重新生成作息？") },
            text = {
                Text(
                    if (hasCustomPeriods(settings)) {
                        "会按当前参数重建全部节次时间，已有的逐节自定义时间会被重置。取消不会改动。"
                    } else {
                        "会按当前参数重建全部节次时间。取消不会改动。"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRegenerate = false
                    onChange(
                        settings.copy(
                            periods = TimetableSettings.generatePeriods(
                                morning = settings.morningCount,
                                afternoon = settings.afternoonCount,
                                evening = settings.eveningCount,
                                periodMinutes = settings.periodMinutes,
                                breakMinutes = settings.breakMinutes
                            )
                        )
                    )
                }) { Text("重新生成", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmRegenerate = false },
                    modifier = Modifier.focusRequester(keepFocus)
                ) { Text("取消") }
            }
        )
    }

    pendingPeriodChange?.let { next ->
        val keepFocus = remember { FocusRequester() }
        androidx.compose.runtime.LaunchedEffect(Unit) { keepFocus.requestFocus() }
        AlertDialog(
            onDismissRequest = { pendingPeriodChange = null },
            title = { Text("重建作息？") },
            text = {
                Text(
                    if (hasCustomPeriods(settings)) {
                        "这次改动会按新参数重建全部节次时间，已有的逐节自定义时间会被重置。取消不会修改。"
                    } else {
                        "这次改动会按新参数重建全部节次时间。取消不会修改。"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingPeriodChange = null
                    onChange(next)
                }) { Text("继续并重建", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingPeriodChange = null },
                    modifier = Modifier.focusRequester(keepFocus)
                ) { Text("取消") }
            }
        )
    }
}

@Composable
private fun PeriodEditDialog(
    index: Int,
    period: PeriodTime,
    onDismiss: () -> Unit,
    /** 返回 null = 已保存；非 null = 显示在弹窗里的错误，不关闭。 */
    onConfirm: (PeriodTime) -> String?
) {
    // 按节次索引用 key：切到另一节时重新取该节的起止，不会沿用上一节改到一半的值
    var start by remember(index) { mutableStateOf(period.startMinute) }
    var duration by remember(index) {
        mutableStateOf(
            (period.endMinute - period.startMinute).coerceAtMost(maxPeriodDuration(period.startMinute))
        )
    }
    var error by remember(index) { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("第 ${index + 1} 节") },
        text = {
            Column {
                StepperLine(
                    label = "开始",
                    text = formatMinute(start),
                    onMinus = {
                        start = (start - 5).coerceAtLeast(0)
                        duration = duration.coerceAtMost(maxPeriodDuration(start))
                    },
                    onPlus = {
                        start = (start + 5).coerceAtMost(23 * 60)
                        duration = duration.coerceAtMost(maxPeriodDuration(start))
                    }
                )
                StepperLine(
                    label = "时长",
                    text = "$duration 分钟",
                    onMinus = { duration = (duration - 5).coerceAtLeast(5) },
                    onPlus = {
                        duration = (duration + 5).coerceAtMost(
                            minOf(180, maxPeriodDuration(start))
                        )
                    }
                )
                error?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                error = onConfirm(
                    PeriodTime(start, (start + duration).coerceAtMost(1440))
                )
            }) {
                Text("保存")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

@Composable
private fun StepperLine(label: String, text: String, onMinus: () -> Unit, onPlus: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(48.dp))
        TextButton(onClick = onMinus) { Text("−") }
        Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.width(88.dp))
        TextButton(onClick = onPlus) { Text("+") }
    }
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    value: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (value.isNotBlank()) {
            Text(
                value,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun StepperRow(
    title: String,
    subtitle: String,
    value: Int,
    range: IntRange,
    step: Int = 1,
    unit: String = "",
    onValueChange: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        StepperButton(
            text = "−",
            contentDescription = "减少$title",
            enabled = value - step >= range.first
        ) {
            onValueChange((value - step).coerceIn(range))
        }
        Text(
            text = if (unit.isBlank()) "$value" else "$value $unit",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.width(72.dp),
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        StepperButton(
            text = "+",
            contentDescription = "增加$title",
            enabled = value + step <= range.last
        ) {
            onValueChange((value + step).coerceIn(range))
        }
    }
}

@Composable
private fun StepperButton(
    text: String,
    contentDescription: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    // 视觉仍是 34dp 的小方键，可点区域扩到 44dp
    Box(
        modifier = Modifier
            .size(44.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.size(34.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text,
                    style = MaterialTheme.typography.titleMedium,
                    color = if (enabled) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
                )
            }
        }
    }
}
