package app.quipo.desktop

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.sync.Json
import app.quipo.core.Merger
import app.quipo.core.Store
import app.quipo.core.PomodoroContribution
import app.quipo.core.PomodoroStats
import app.quipo.core.PomodoroTaskStat
import app.quipo.core.computePomodoroStats
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 番茄钟。
 *
 * 布局对齐安卓：中间一张大卡片（环 + 倒计时 + 阶段名 + 任务条），卡片下面两格时长、
 * 主按钮、跳过/重置。左栏放统计（点钟下面的任务文字时临时切成日程选择），
 * 右栏是白噪音信息流（封面卡片，一张一张往下排）。
 */

enum class PomoPhase(val label: String) {
    IDLE("准备开始"), WORK("专注中"), SHORT("短休息"), LONG("长休息")
}

internal const val ROUNDS_BEFORE_LONG = 4

private enum class PomoLeft { STATS, PICK }

@Composable
fun PomodoroPage(
    engine: PomodoroEngine,
    tasks: List<Merger.Entity>,
    contributions: List<PomodoroContribution>,
    noiseScenes: List<NoiseScene>,
    noiseRoot: java.io.File,
    onSelectTask: (String?) -> Unit,
    onToggleDone: (Merger.Entity) -> Unit,
    onNewTask: () -> Unit,
    onResetRequest: () -> Unit,
    deviceLabels: Map<String, String> = emptyMap(),
    /** 本机 origin；最近记录据此显示“本机”，与 Android 同义。 */
    deviceOrigin: String = "",
    deletedTaskIds: Set<String> = emptySet(),
    /** 点统计里的任务/记录时打开对应详情；无对应任务时不动作。 */
    onOpenTask: (String) -> Unit = {},
    onOpenPhoneResources: () -> Unit = {},
    onOpenWhiteNoiseLibrary: () -> Unit = {},
    /** 今天的本地日期（由 App 的 today 传入）；默认取本地今天保持旧调用兼容。 */
    today: LocalDate = LocalDate.now(),
    /** taskId → occurrence 计数（来自 Main 的 occInfoMap，与 today 同源）；默认空保持旧调用兼容。 */
    occInfoMap: Map<String, TaskRepeatUi.OccurrenceInfo> = emptyMap(),
    modifier: Modifier = Modifier
) {
    var left by remember { mutableStateOf(PomoLeft.STATS) }
    val current = engine.taskUuid?.let { id -> tasks.firstOrNull { it.id == id } }
    val stats = remember(contributions, today) { computePomodoroStats(contributions, today) }

    Column(modifier.fillMaxSize()) {
        PageHeader(
            title = "番茄钟",
            subtitle = "今日 ${stats.todayCount} 个 · 本轮 ${engine.rounds} 个"
        ) {
            PhasePill(engine.phase, engine.running)
        }

        // 三栏：两侧统计 / 白噪音各占 0.25（比 0.2 宽约 1/4，收紧中间两侧的空隙），
        // 中间 0.5 居中；中间卡片本身仍限制最大 520dp 宽，宽窗口不会拉成一条
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Box(
                Modifier.weight(0.25f).fillMaxHeight()
                    .padding(start = 20.dp, end = 12.dp, top = 4.dp, bottom = 12.dp)
            ) {
                when (left) {
                    PomoLeft.STATS -> StatsColumn(
                        stats = stats,
                        tasks = tasks,
                        deletedTaskIds = deletedTaskIds,
                        deviceLabels = deviceLabels,
                        deviceOrigin = deviceOrigin,
                        onOpenTask = onOpenTask,
                        nextWorkMinutes = engine.workMinutes,
                        modifier = Modifier.fillMaxSize()
                    )
                    PomoLeft.PICK -> PickerColumn(
                        tasks = tasks,
                        today = today,
                        occInfoMap = occInfoMap,
                        currentId = engine.taskUuid,
                        currentStatus = when {
                            engine.taskUuid == null -> null
                            engine.phase == PomoPhase.WORK && engine.running -> "专注中"
                            engine.phase != PomoPhase.IDLE && !engine.running -> "已暂停"
                            else -> "已选"
                        },
                        onPick = { id ->
                            onSelectTask(id)
                            left = PomoLeft.STATS
                        },
                        onBack = { left = PomoLeft.STATS },
                        onNewTask = onNewTask,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            Stage(
                engine = engine,
                task = current,
                onPickTask = {
                    if (engine.canChangeTask) left = PomoLeft.PICK
                },
                onDone = onToggleDone,
                onResetRequest = onResetRequest,
                modifier = Modifier.weight(0.5f).fillMaxHeight()
                    .padding(top = 4.dp, bottom = 12.dp)
            )

            Box(
                Modifier.weight(0.25f).fillMaxHeight()
                    .padding(start = 12.dp, end = 20.dp, top = 4.dp, bottom = 12.dp)
            ) {
                NoiseFeed(
                    scenes = noiseScenes,
                    root = noiseRoot,
                    onOpenPhoneResources = onOpenPhoneResources,
                    onOpenWhiteNoiseLibrary = onOpenWhiteNoiseLibrary,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }
}

// ---------------- 中间：钟 ----------------

@Composable
private fun Stage(
    engine: PomodoroEngine,
    task: Merger.Entity?,
    onPickTask: () -> Unit,
    onDone: (Merger.Entity) -> Unit,
    onResetRequest: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = phaseAccent(engine.phase)
    val progress by animateFloatAsState(
        targetValue = engine.progress,
        animationSpec = tween(if (engine.running) 320 else 120, easing = LinearEasing),
        label = "progress"
    )

    BoxWithConstraints(modifier) {
        // 中间卡片铺满中间栏，左右只留栏内 12dp 边距，和两侧栏贴紧
        val cardWidth = maxWidth
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // 整块舞台卡片占满可用高度：表盘在卡片上半部自由居中，控制区贴卡片底部。
            // 窗口拉高时卡片一起长高，表盘保持居中；拉矮时表盘按剩余高度收缩，不再浮在半空。
            Column(
                Modifier.width(cardWidth).weight(1f)
                    .clip(RoundedCornerShape(30.dp))
                    .background(Ink.surface)
                    .border(1.dp, Ink.outline, RoundedCornerShape(30.dp))
                    .padding(top = 22.dp, bottom = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                BoxWithConstraints(
                    Modifier.weight(1f).fillMaxWidth(),
                    contentAlignment = Alignment.Center
                ) {
                    val ringSize = minOf(340.dp, maxWidth - 56.dp, maxHeight - 16.dp)
                        .coerceAtLeast(140.dp)
                    Box(Modifier.size(ringSize), contentAlignment = Alignment.Center) {
                        Ring(progress, accent, showPoint = engine.phase != PomoPhase.IDLE)
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                formatSeconds(engine.remainingSeconds),
                                style = AppType.display.copy(
                                    fontSize = 54.sp,
                                    letterSpacing = (-1.6).sp,
                                    fontFeatureSettings = "tnum"
                                ),
                                color = Ink.ink
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                PomodoroUi.phaseText(engine.phase, engine.running),
                                style = AppType.label.copy(fontSize = 12.sp),
                                color = accent
                            )
                        }
                    }
                }
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    TaskBar(task = task, onPick = onPickTask, onDone = onDone, canPick = engine.canChangeTask)
                    if (!engine.canChangeTask) {
                        Text(
                            "专注进行中：本轮日程已锁定，结束后可更换",
                            style = AppType.micro, color = Ink.muted,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    engine.lastTransition?.let { transition ->
                        Text(transition, style = AppType.micro, color = Ink.muted)
                    }
                    Spacer(Modifier.height(10.dp))
                    DurationRow(engine)
                    Spacer(Modifier.height(10.dp))
                    PrimaryAction(engine)
                    Spacer(Modifier.height(2.dp))
                    SecondaryRow(
                        engine = engine,
                        onResetRequest = onResetRequest
                    )
                }
            }
        }
    }
}

@Composable
private fun Ring(progress: Float, accent: Color, showPoint: Boolean = true) {
    Canvas(Modifier.fillMaxSize()) {
        val stroke = 11.dp.toPx()
        val inset = stroke / 2 + 2.dp.toPx()
        val d = size.minDimension - inset * 2
        val topLeft = Offset((size.width - d) / 2, (size.height - d) / 2)
        drawArc(
            color = Ink.surfaceHover,
            startAngle = 0f,
            sweepAngle = 360f,
            useCenter = false,
            topLeft = topLeft,
            size = Size(d, d),
            style = Stroke(stroke)
        )
        if (progress > 0.0008f) {
            drawArc(
                brush = Brush.sweepGradient(
                    0f to accent.copy(alpha = 0.55f),
                    0.55f to accent,
                    1f to accent.copy(alpha = 0.55f)
                ),
                startAngle = -90f,
                sweepAngle = 360f * progress,
                useCenter = false,
                topLeft = topLeft,
                size = Size(d, d),
                style = Stroke(stroke, cap = StrokeCap.Round)
            )
        } else if (showPoint) {
            // 圆头笔帽下弧长趋近 0 会变成胶囊，干脆画一个点
            drawCircle(accent, stroke / 2, Offset(size.width / 2, topLeft.y))
        }
    }
}

@Composable
private fun TaskBar(
    task: Merger.Entity?,
    onPick: () -> Unit,
    onDone: (Merger.Entity) -> Unit,
    canPick: Boolean = true
) {
    val shape = RoundedCornerShape(16.dp)
    if (task == null) {
        Row(
            Modifier.fillMaxWidth().height(46.dp)
                .clip(shape)
                .border(1.dp, Ink.outline.copy(alpha = 0.75f), shape)
                .clickable(enabled = canPick, onClick = onPick),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Glyph(GlyphIcon.PLUS, Ink.muted, size = 13.dp)
            Spacer(Modifier.width(7.dp))
            Text("选择要专注的日程", style = AppType.meta, color = Ink.muted)
        }
        return
    }
    BoxWithConstraints(
        Modifier.fillMaxWidth().height(46.dp),
        contentAlignment = Alignment.Center
    ) {
        val labelMaxWidth = focusTaskLabelMaxWidth(maxWidth)
        Row(
            Modifier.height(46.dp)
                .clip(shape)
                .background(Ink.surfaceHigh),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier.size(44.dp).fillMaxHeight().clickable { onDone(task) },
                contentAlignment = Alignment.Center
            ) {
                Glyph(GlyphIcon.CHECK, quadrantColor(task).copy(alpha = 0.9f), size = 20.dp)
            }
            Row(
                Modifier.clickable(enabled = canPick, onClick = onPick)
                    .padding(start = 4.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(quadrantColor(task)))
                Spacer(Modifier.width(8.dp))
                Text(
                    task.data["title"]?.toString() ?: "",
                    style = AppType.rowTitle, color = Ink.ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = labelMaxWidth)
                )
            }
        }
    }
}

/** 居中任务标签的最大文字宽：44dp 完成区 + 4/14dp 内边距 + 色点与间距 16dp，至少 80dp。 */
internal fun focusTaskLabelMaxWidth(available: Dp): Dp =
    (available - 78.dp).coerceAtLeast(80.dp)

@Composable
private fun DurationRow(engine: PomodoroEngine) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        DurationTile(
            label = "专注",
            minutes = engine.workMinutes,
            options = PomodoroDurations.WORK,
            onPick = engine::changeWorkMinutes,
            modifier = Modifier.weight(1f)
        )
        DurationTile(
            label = "休息",
            minutes = engine.breakMinutes,
            options = PomodoroDurations.BREAK,
            onPick = engine::changeBreakMinutes,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun DurationTile(
    label: String,
    minutes: Int,
    options: List<Int>,
    onPick: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var open by remember { mutableStateOf(false) }
    val triggerFocus = remember { FocusRequester() }
    OverlayLayerEffect("pomodoro-duration", OverlayKind.Popup, open, "PomodoroDuration") { restoreFocus ->
        open = false
        if (restoreFocus) triggerFocus.requestFocusSafely()
    }
    Box(modifier) {
        Row(
            Modifier.fillMaxWidth().height(58.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(18.dp))
                .focusRequester(triggerFocus)
                .trackInteractiveFocus()
                .clickable { open = true }
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(label, style = AppType.label, color = Ink.faint)
                Text("$minutes 分钟", style = AppType.section, color = Ink.ink)
            }
            Glyph(GlyphIcon.CHEVRON_DOWN, Ink.faint, size = 14.dp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("$option 分钟", style = AppType.body, color = Ink.ink)
                            Spacer(Modifier.weight(1f))
                            if (option == minutes) {
                                Text("✓", style = AppType.meta, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    },
                    onClick = {
                        onPick(option)
                        open = false
                    }
                )
            }
        }
    }
}

@Composable
private fun PrimaryAction(engine: PomodoroEngine) {
    val primary = MaterialTheme.colorScheme.primary
    val brush = Brush.horizontalGradient(Palette.gradientStops(colorIndex(primary)))
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier.fillMaxWidth().height(52.dp)
            .focusRing(
                visible = focused,
                color = primary.copy(alpha = ButtonTokens.focusRingAlpha),
                radius = 18.dp,
                width = ButtonTokens.focusRingWidth,
                offset = ButtonTokens.focusRingOffset
            )
            .onFocusChanged { focused = it.isFocused }
            .clip(RoundedCornerShape(18.dp))
            .background(brush)
            .trackInteractiveFocus()
            .clickable { engine.toggle() },
        contentAlignment = Alignment.Center
    ) {
        Text(
            engine.primaryLabel,
            style = AppType.section.copy(fontSize = 16.sp),
            color = BrandOnColor
        )
    }
}

@Composable
private fun SecondaryRow(engine: PomodoroEngine, onResetRequest: () -> Unit) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            QButton(
                text = "跳过本轮",
                role = ButtonRole.Link,
                onClick = { engine.skip() },
                enabled = engine.canSkip
            )
            Spacer(Modifier.width(4.dp))
            Text("·", style = AppType.body, color = Ink.faint)
            Spacer(Modifier.width(4.dp))
            QButton(
                text = "重置",
                role = ButtonRole.Link,
                onClick = onResetRequest,
                enabled = engine.canDiscard
            )
        }
        Text(
            "Space 开始/暂停 · R 重置 · S 跳过",
            style = AppType.micro,
            color = Ink.muted
        )
        if (!engine.canDiscard) {
            Text(
                "上一轮结算中，暂不能跳过或重置",
                style = AppType.micro,
                color = Ink.overdue
            )
        }
    }
}

@Composable
private fun PhasePill(phase: PomoPhase, running: Boolean) {
    val c = phaseAccent(phase)
    Row(
        Modifier.height(30.dp)
            .clip(RoundedCornerShape(15.dp))
            .background(c.copy(alpha = 0.14f))
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(c))
        Spacer(Modifier.width(7.dp))
        Text(PomodoroUi.phaseText(phase, running), style = AppType.label.copy(fontSize = 12.sp), color = c)
    }
}

@Composable
private fun phaseAccent(phase: PomoPhase): Color = when (phase) {
    PomoPhase.IDLE, PomoPhase.WORK -> MaterialTheme.colorScheme.primary
    PomoPhase.SHORT -> Color(0xFF12A594)
    PomoPhase.LONG -> Color(0xFF0090FF)
}

// ---------------- 左栏：统计 ----------------

@Composable
private fun StatsColumn(
    stats: PomodoroStats,
    tasks: List<Merger.Entity>,
    deletedTaskIds: Set<String>,
    deviceLabels: Map<String, String>,
    deviceOrigin: String,
    onOpenTask: (String) -> Unit,
    nextWorkMinutes: Int,
    modifier: Modifier = Modifier
) {
    var selectedDay by remember(stats.anchorEpochDay) {
        mutableStateOf<Long?>(PomodoroUi.defaultTrendDay(stats))
    }
    var period by remember { mutableStateOf(PomodoroUi.FocusPeriod.TODAY) }
    val scroll = rememberScrollState()
    Box(modifier) {
        Column(
            Modifier.fillMaxHeight().verticalScroll(scroll).padding(end = 6.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatsHeading("周期")
            PeriodStatCard(
                stats = stats,
                period = period,
                onPeriod = { period = it },
                nextWorkMinutes = nextWorkMinutes
            )
            StatsHeading("趋势")
            WeekStatCard(stats)
            Trend28Card(
                stats = stats,
                selectedDay = selectedDay,
                onSelectDay = { selectedDay = if (selectedDay == it) null else it },
                tasks = tasks,
                deletedTaskIds = deletedTaskIds,
                deviceOrigin = deviceOrigin,
                deviceLabels = deviceLabels,
                onOpenTask = onOpenTask
            )
            HourStatCard(stats)
            StatsHeading("投入去向")
            TopTaskCard("近 28 天 Top10", stats.topTasks28, tasks, deletedTaskIds, onOpenTask)
            TopTaskCard("近 7 天 Top3", stats.topTasks7, tasks, deletedTaskIds, onOpenTask)
            ByTaskCard(stats, tasks, deletedTaskIds, onOpenTask)
            StatsHeading("最近")
            RecentFourCard(stats, tasks, deletedTaskIds, deviceLabels, deviceOrigin, onOpenTask)
            RecentLogCard(stats, tasks, deletedTaskIds, deviceLabels, deviceOrigin, onOpenTask)
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(scroll),
            style = ScrollbarStyle(
                minimalHeight = 28.dp,
                thickness = 5.dp,
                shape = RoundedCornerShape(3.dp),
                hoverDurationMillis = 160,
                unhoverColor = Ink.faint.copy(alpha = 0.45f),
                hoverColor = Ink.muted.copy(alpha = 0.9f)
            ),
            modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight()
                .padding(vertical = 10.dp)
        )
    }
}

@Composable
private fun StatsHeading(text: String) {
    Text(
        text,
        style = AppType.label.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold),
        color = Ink.muted,
        modifier = Modifier.padding(top = 4.dp, start = 2.dp)
    )
}

@Composable
private fun PeriodStatCard(
    stats: PomodoroStats,
    period: PomodoroUi.FocusPeriod,
    onPeriod: (PomodoroUi.FocusPeriod) -> Unit,
    nextWorkMinutes: Int
) {
    val primary = MaterialTheme.colorScheme.primary
    val summary = PomodoroUi.periodSummary(stats, period)
    StatCard(title = "专注周期", trailing = "目标 ${stats.goal} 个") {
        QSegmented(
            options = PomodoroUi.FocusPeriod.values().toList(),
            selected = period,
            label = { it.label },
            onSelect = onPeriod
        )
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                "${summary.count}",
                style = AppType.display.copy(fontSize = 34.sp, letterSpacing = (-1).sp),
                color = if (summary.count > 0) primary else Ink.muted
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "个 · ${summary.minutes} 分钟",
                style = AppType.meta, color = Ink.muted,
                modifier = Modifier.padding(bottom = 5.dp)
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "日均 ${summary.dailyAverageMinutes} 分 · 连续 ${stats.streak} 天 · 最长 ${stats.longest} 天",
            style = AppType.micro,
            color = Ink.muted
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            repeat(stats.goal) { index ->
                val filled = index < stats.todayGoalFilled
                Box(
                    Modifier.height(6.dp).weight(1f)
                        .clip(RoundedCornerShape(3.dp))
                        .background(if (filled) primary else Ink.surfaceHover)
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Text(
            if (period == PomodoroUi.FocusPeriod.TODAY) {
                when {
                    stats.todayCount == 0 -> "还没有开始，$nextWorkMinutes 分钟后这里会亮一格"
                    stats.todayCount >= stats.goal -> "今天的目标已经达成"
                    else -> "还差 ${stats.goal - stats.todayCount} 个到今日目标"
                }
            } else {
                "今日目标进度见「今日」"
            },
            style = AppType.micro, color = Ink.muted
        )
        Spacer(Modifier.height(2.dp))
        Text(
            "全部累计 ${stats.totalCount} 个 · ${stats.totalMinutes} 分",
            style = AppType.micro,
            color = Ink.muted
        )
    }
}

@Composable
private fun StatCard(
    title: String? = null,
    trailing: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit
) {
    Column(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(Ink.surface)
            .border(1.dp, Ink.outline, RoundedCornerShape(18.dp))
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        if (title != null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = AppType.label, color = Ink.faint)
                Spacer(Modifier.weight(1f))
                if (trailing != null) Text(trailing, style = AppType.micro, color = Ink.faint)
            }
            Spacer(Modifier.height(10.dp))
        }
        content()
    }
}

@Composable
private fun WeekStatCard(stats: PomodoroStats) {
    val primary = MaterialTheme.colorScheme.primary
    val max = (stats.last7Days.maxOfOrNull { it.count } ?: 0).coerceAtLeast(1)
    StatCard(title = "近 7 天趋势", trailing = "本周 ${stats.weekCount} 个 · ${stats.weekMinutes} 分") {
        Row(
            Modifier.fillMaxWidth().height(58.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            stats.last7Days.forEach { day ->
                val count = day.count
                Column(
                    Modifier.weight(1f).fillMaxHeight(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Bottom
                ) {
                    Box(
                        Modifier.fillMaxWidth()
                            .height((6 + 34f * count / max).dp)
                            .clip(RoundedCornerShape(4.dp))
                            .background(if (count > 0) primary.copy(alpha = 0.9f) else Ink.surfaceHover)
                    )
                    Spacer(Modifier.height(5.dp))
                    Text(
                        weekdayShort(day, stats.anchorEpochDay),
                        style = AppType.micro.copy(fontSize = 11.sp),
                        color = Ink.muted
                    )
                }
            }
        }
    }
}

@Composable
private fun Trend28Card(
    stats: PomodoroStats,
    selectedDay: Long?,
    onSelectDay: (Long) -> Unit,
    tasks: List<Merger.Entity>,
    deletedTaskIds: Set<String>,
    deviceOrigin: String,
    deviceLabels: Map<String, String>,
    onOpenTask: (String) -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val max = (stats.last28Days.maxOfOrNull { it.count } ?: 0).coerceAtLeast(1)
    val selected = stats.last28Days.firstOrNull { it.epochDay == selectedDay }
    StatCard(
        title = "近 28 天",
        trailing = selected?.let { "${it.date().monthValue}/${it.date().dayOfMonth} · ${it.count} 个 · ${it.minutes} 分" }
    ) {
        Row(
            Modifier.fillMaxWidth().height(44.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            stats.last28Days.forEach { day ->
                val chosen = day.epochDay == selectedDay
                Box(
                    Modifier.weight(1f)
                        .height((4 + 32f * day.count / max).dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(
                            when {
                                chosen -> primary
                                day.count > 0 -> primary.copy(alpha = 0.55f)
                                else -> Ink.surfaceHover
                            }
                        )
                        .clickable { onSelectDay(day.epochDay) }
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth()) {
            Text("28 天前", style = AppType.micro.copy(fontSize = 11.sp), color = Ink.muted)
            Spacer(Modifier.weight(1f))
            Text("今天", style = AppType.micro.copy(fontSize = 11.sp), color = Ink.muted)
        }
        if (selected != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                "${PomodoroUi.trendDayTitle(selected.epochDay)} · ${selected.count} 个 · ${selected.minutes} 分钟",
                style = AppType.meta,
                color = Ink.ink
            )
            val entries = PomodoroUi.trendEntries(stats, selected.epochDay)
            Spacer(Modifier.height(6.dp))
            if (entries.isEmpty()) {
                Text("这天没有专注记录", style = AppType.micro, color = Ink.muted)
            }
            entries.forEach { c ->
                val taskUuid = c.taskUuid
                Row(
                    Modifier.fillMaxWidth()
                        .then(
                            if (taskUuid != null) Modifier.clickable { onOpenTask(taskUuid) }
                            else Modifier
                        )
                        .padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        c.timeLabel,
                        style = AppType.micro.copy(fontFeatureSettings = "tnum"),
                        color = Ink.muted,
                        modifier = Modifier.width(42.dp)
                    )
                    Text(
                        taskDisplayName(c.taskUuid, tasks, deletedTaskIds),
                        style = AppType.micro,
                        color = Ink.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    PomodoroUi.deviceLabel(c.origin, deviceOrigin, deviceLabels)?.let { label ->
                        Text(label, style = AppType.micro, color = Ink.muted)
                    }
                    Spacer(Modifier.width(6.dp))
                    Text("${c.minutes} 分", style = AppType.micro, color = Ink.muted)
                }
            }
        }
    }
}

/** 近 7 天柱子下面的字：锚点当天是「今」，其余按该天真实星期几（用传入 today，不用系统当前日）。 */
private fun weekdayShort(day: app.quipo.core.PomodoroDay, todayEpochDay: Long): String {
    if (day.epochDay == todayEpochDay) return "今"
    return listOf("一", "二", "三", "四", "五", "六", "日")[day.date().dayOfWeek.value - 1]
}

@Composable
private fun HourStatCard(stats: PomodoroStats) {
    val primary = MaterialTheme.colorScheme.primary
    val bars = PomodoroUi.hourBars(stats)
    val max = (bars.maxOrNull() ?: 0).coerceAtLeast(1)
    StatCard(
        title = "时段分布",
        trailing = stats.bestHour?.let { "%02d:00".format(it) }
    ) {
        Row(
            Modifier.fillMaxWidth().height(42.dp),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            bars.forEach { count ->
                Box(
                    Modifier.weight(1f).height((3 + 30f * count / max).dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(if (count > 0) primary else Ink.surfaceHover)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            PomodoroUi.hourAxisLabels.forEach { hour ->
                Text("$hour", style = AppType.micro.copy(fontSize = 11.sp), color = Ink.muted)
            }
        }
    }
}

@Composable
private fun RecentFourCard(
    stats: PomodoroStats,
    tasks: List<Merger.Entity>,
    deletedTaskIds: Set<String>,
    deviceLabels: Map<String, String>,
    deviceOrigin: String,
    onOpenTask: (String) -> Unit
) {
    val rows = PomodoroUi.recentFour(stats)
    StatCard(title = "最近 4 条", trailing = if (rows.isNotEmpty()) "最新在前" else null) {
        if (rows.isEmpty()) {
            Text(
                "还没有番茄记录",
                style = AppType.meta, color = Ink.muted,
                modifier = Modifier.padding(vertical = 8.dp)
            )
            return@StatCard
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rows.forEach { session ->
                FocusRecordRow(session, tasks, deletedTaskIds, deviceLabels, deviceOrigin, onOpenTask)
            }
        }
    }
}

@Composable
private fun RecentLogCard(
    stats: PomodoroStats,
    tasks: List<Merger.Entity>,
    deletedTaskIds: Set<String>,
    deviceLabels: Map<String, String>,
    deviceOrigin: String,
    onOpenTask: (String) -> Unit
) {
    val rows = PomodoroUi.recentThirty(stats)
    StatCard(title = "最近记录", trailing = if (rows.isNotEmpty()) "共 ${stats.recent.size} 条" else null) {
        if (rows.isEmpty()) {
            Text(
                "第一轮结束后会出现在这里",
                style = AppType.meta, color = Ink.muted,
                modifier = Modifier.padding(vertical = 8.dp)
            )
            return@StatCard
        }
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            rows.forEach { session ->
                FocusRecordRow(session, tasks, deletedTaskIds, deviceLabels, deviceOrigin, onOpenTask)
            }
        }
    }
}

@Composable
private fun FocusRecordRow(
    session: app.quipo.core.PomodoroContribution,
    tasks: List<Merger.Entity>,
    deletedTaskIds: Set<String>,
    deviceLabels: Map<String, String>,
    deviceOrigin: String,
    onOpenTask: (String) -> Unit
) {
    val taskUuid = session.taskUuid
    Row(
        Modifier.fillMaxWidth()
            .then(
                if (taskUuid != null) {
                    Modifier.clickable { onOpenTask(taskUuid) }
                } else {
                    Modifier
                }
            )
            .padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                taskDisplayName(session.taskUuid, tasks, deletedTaskIds),
                style = AppType.meta, color = Ink.ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                buildString {
                    append(PomodoroUi.recordWhen(session))
                    PomodoroUi.deviceLabel(session.origin, deviceOrigin, deviceLabels)?.let {
                        append(" · ")
                        append(it)
                    }
                },
                style = AppType.micro,
                color = Ink.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.width(6.dp))
        Text("${session.minutes} 分", style = AppType.micro, color = Ink.muted)
    }
}

@Composable
private fun TopTaskCard(
    title: String,
    rows: List<PomodoroTaskStat>,
    tasks: List<Merger.Entity>,
    deletedTaskIds: Set<String>,
    onOpenTask: (String) -> Unit
) {
    if (rows.isEmpty()) return
    StatCard(title = title) {
        rows.forEach { row ->
            val taskUuid = row.taskUuid
            Row(
                Modifier.fillMaxWidth()
                    .then(
                        if (taskUuid != null) Modifier.clickable { onOpenTask(taskUuid) }
                        else Modifier
                    )
                    .padding(vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    taskDisplayName(row.taskUuid, tasks, deletedTaskIds),
                    style = AppType.meta, color = Ink.ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                Text("${row.count} 个 · ${row.minutes} 分", style = AppType.micro, color = Ink.muted)
            }
        }
    }
}

/** 按任务累计（全时间，minutes desc、taskUuid 升序）：与 Android 口径一致。 */
@Composable
private fun ByTaskCard(
    stats: PomodoroStats,
    tasks: List<Merger.Entity>,
    deletedTaskIds: Set<String>,
    onOpenTask: (String) -> Unit
) {
    if (stats.byTask.isEmpty()) return
    StatCard(title = "按任务累计", trailing = "${stats.byTask.size} 个任务") {
        stats.byTask.forEach { row ->
            val taskUuid = row.taskUuid
            Row(
                Modifier.fillMaxWidth()
                    .then(
                        if (taskUuid != null) Modifier.clickable { onOpenTask(taskUuid) }
                        else Modifier
                    )
                    .padding(vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    taskDisplayName(row.taskUuid, tasks, deletedTaskIds),
                    style = AppType.meta, color = Ink.ink,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                Text("${row.count} 个 · ${row.minutes} 分", style = AppType.micro, color = Ink.muted)
            }
        }
    }
}

/** 任务名实时解析：存在→当前标题；已删→原日程已删除；未同步→日程未同步；无→自由专注。 */
private fun taskDisplayName(
    taskUuid: String?,
    tasks: List<Merger.Entity>,
    deletedTaskIds: Set<String>
): String {
    if (taskUuid == null) return "自由专注"
    val task = tasks.firstOrNull { it.id == taskUuid }
    if (task != null) return task.data["title"]?.toString() ?: ""
    return if (taskUuid in deletedTaskIds) "原日程已删除" else "日程未同步"
}

// ---------------- 左栏：日程选择 ----------------

@Composable
private fun PickerColumn(
    tasks: List<Merger.Entity>,
    today: LocalDate = LocalDate.now(),
    occInfoMap: Map<String, TaskRepeatUi.OccurrenceInfo> = emptyMap(),
    currentId: String?,
    currentStatus: String?,
    onPick: (String?) -> Unit,
    onBack: () -> Unit,
    onNewTask: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pending = remember(tasks, today) { tasks.filter { !isDone(it) } }
    val groups = remember(pending, today) {
        val dated = pending.filter { dueDate(it) != null }
        listOf(
            "逾期" to dated.filter { dueDate(it)!!.isBefore(today) }.sortedBy { dueInstant(it) },
            "今天" to dated.filter { dueDate(it) == today }.sortedBy { dueInstant(it) },
            "接下来" to dated.filter { dueDate(it)!!.isAfter(today) }.sortedBy { dueInstant(it) }
        )
    }

    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(28.dp).clip(CircleShape).clickable(onClick = onBack),
                contentAlignment = Alignment.Center
            ) { Glyph(GlyphIcon.BACK, Ink.muted, size = 15.dp) }
            Spacer(Modifier.width(4.dp))
            Text("选择日程", style = AppType.section, color = Ink.ink)
            Spacer(Modifier.weight(1f))
            Text("${pending.size} 条", style = AppType.micro, color = Ink.faint)
        }
        Spacer(Modifier.height(10.dp))

        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            groups.forEach { (title, items) ->
                if (items.isEmpty()) return@forEach
                Text(
                    "$title  ${items.size}",
                    style = AppType.label, color = Ink.faint,
                    modifier = Modifier.padding(start = 2.dp, top = 10.dp, bottom = 6.dp)
                )
                items.forEach { task ->
                    PickerRow(
                        task = task,
                        today = today,
                        info = occInfoMap[task.id] ?: TaskRepeatUi.OccurrenceInfo.EMPTY,
                        selected = task.id == currentId,
                        status = if (task.id == currentId) currentStatus else null,
                        onClick = { onPick(task.id) }
                    )
                }
            }
            if (pending.isEmpty()) {
                Column(Modifier.padding(vertical = 16.dp)) {
                    Text("没有待完成的日程", style = AppType.meta, color = Ink.muted)
                    Spacer(Modifier.height(4.dp))
                    Text("先在日程页新建一条，或选择「自由专注」不关联任务。", style = AppType.micro, color = Ink.muted)
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth().height(46.dp)
                .clip(RoundedCornerShape(14.dp))
                .border(
                    1.dp,
                    if (currentId == null) MaterialTheme.colorScheme.primary.copy(alpha = 0.7f) else Ink.outline,
                    RoundedCornerShape(14.dp)
                )
                .clickable { onPick(null) }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("自由专注", style = AppType.rowTitle, color = Ink.ink)
            Spacer(Modifier.weight(1f))
            Text("不关联日程", style = AppType.micro, color = Ink.faint)
        }
        Spacer(Modifier.height(8.dp))
        Row(
            Modifier.fillMaxWidth().height(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onNewTask),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Glyph(GlyphIcon.PLUS, Ink.muted, size = 12.dp)
            Spacer(Modifier.width(6.dp))
            Text("新建日程", style = AppType.meta, color = Ink.muted)
        }
    }
}

@Composable
private fun PickerRow(
    task: Merger.Entity,
    today: LocalDate,
    info: TaskRepeatUi.OccurrenceInfo,
    selected: Boolean,
    status: String?,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(14.dp)
    // 逾期/积压标签：仅未完成的任务显示（与 Agenda 卡片同口径）；选中态仍保留标签。
    val overdueDays = TaskRepeatUi.overdueDaysOf(task, today)
    val overdueTag = TaskRepeatUi.overdueLabel(overdueDays)
    val backlogTag = TaskRepeatUi.backlogLabel(info.pendingOverdue)
    Row(
        Modifier.fillMaxWidth().height(46.dp)
            .clip(shape)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        val role = quadrantRole(task)
        QuadrantBadge(quadrantIndex(task), role)
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Text(
                task.data["title"]?.toString() ?: "",
                style = AppType.body,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Ink.ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            val meta = buildList {
                dueTimeLabel(task)?.let { add(it) }
                add(listLabel(task))
                overdueTag?.let { add(it) }
                backlogTag?.let { add(it) }
            }.joinToString(" · ")
            Text(
                meta,
                style = AppType.micro,
                color = when {
                    selected -> MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.82f)
                    overdueTag != null || backlogTag != null -> Ink.overdue
                    else -> Ink.muted
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selected && status != null) {
            Text(
                status, style = AppType.micro,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

// ---------------- 右栏：白噪音（总控 + 两列错落信息流） ----------------

/** 一个白噪音场景 = 一个目录：里面的音频是轨道，目录里的图片是封面。 */
data class NoiseScene(
    val id: String,
    val name: String,
    val dir: java.io.File,
    val tracks: List<java.io.File>,
    val cover: java.io.File?
) {
    /** 本机能真正解码的曲目；其余仍保留在 tracks 里供管理和发送到手机。 */
    val playableTracks: List<java.io.File>
        get() = tracks.filter { pcCanPreview(it.name) }
}

private val AUDIO_EXTS: Set<String> = PC_KNOWN_AUDIO_EXTS
private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "webp")
private val MODE_LABELS = listOf("顺序", "随机", "单曲")

/** 错落的封面比例（宽 / 高）：卡片越往后越矮，模拟安卓瀑布流的呼吸感。 */
private val CARD_RATIOS = listOf(0.80f, 0.66f, 0.72f, 0.86f, 0.70f, 0.78f)

/** 扫 `<数据目录>/whitenoise/<场景>/`，和安卓端的目录约定一致。 */
fun loadNoiseScenes(root: java.io.File): List<NoiseScene> {
    // 以 "." 开头的是写入中的临时目录，不能当成场景扫进来。
    val dirs = root.listFiles()
        ?.filter { it.isDirectory && !it.name.startsWith(".") }
        ?.sortedBy { it.name }
        ?: return emptyList()
    return dirs.mapNotNull { dir ->
        val files = dir.listFiles()?.filter { it.isFile } ?: return@mapNotNull null
        // 稳定排序：先忽略大小写，再按原名，避免同一场景的曲目顺序在不同文件系统上乱跳。
        val tracks = files
            .filter { it.extension.lowercase() in AUDIO_EXTS }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.name }))
        if (tracks.isEmpty()) return@mapNotNull null
        // 封面优先 cover.*（库编辑写出的标准名），否则取文件名排序后的第一张图。
        val images = files
            .filter { it.extension.lowercase() in IMAGE_EXTS }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.name }))
        val cover = images.firstOrNull { it.nameWithoutExtension.equals("cover", ignoreCase = true) }
            ?: images.firstOrNull()
        NoiseScene(id = dir.name, name = dir.name, dir = dir, tracks = tracks, cover = cover)
    }
}

internal fun loadCover(file: java.io.File?): ImageBitmap? = runCatching {
    file?.takeIf { it.exists() }?.readBytes()?.let {
        org.jetbrains.skia.Image.makeFromEncoded(it).toComposeImageBitmap()
    }
}.getOrNull()

@Composable
private fun NoiseFeed(
    scenes: List<NoiseScene>,
    root: java.io.File,
    onOpenPhoneResources: () -> Unit,
    onOpenWhiteNoiseLibrary: () -> Unit,
    modifier: Modifier = Modifier
) {
    var playing by remember { mutableStateOf(NoiseEngine.playingIds()) }
    var paused by remember { mutableStateOf(NoiseEngine.pausedIds()) }
    val errors = remember { mutableStateMapOf<String, String>() }
    val volumes = remember(scenes) {
        mutableStateMapOf<String, Float>().apply { scenes.forEach { put(it.id, NoiseEngine.volumeOf(it.id)) } }
    }
    val trackIndex = remember(scenes) {
        mutableStateMapOf<String, Int>().apply { scenes.forEach { put(it.id, NoiseEngine.trackOf(it.id)) } }
    }
    val modes = remember(scenes) {
        mutableStateMapOf<String, Int>().apply { scenes.forEach { put(it.id, NoiseEngine.modeOf(it.id)) } }
    }
    var master by remember { mutableStateOf(NoiseEngine.master) }
    val primary = MaterialTheme.colorScheme.primary

    // 播放线程遇到坏文件/无声卡会异步结束；轮询让错误和「幽灵播放中」及时消失。
    LaunchedEffect(scenes) {
        while (true) {
            playing = NoiseEngine.playingIds()
            paused = NoiseEngine.pausedIds()
            scenes.forEach { scene ->
                val error = NoiseEngine.errorOf(scene.id)
                if (error == null) errors.remove(scene.id) else errors[scene.id] = error
                trackIndex[scene.id] = NoiseEngine.trackOf(scene.id)
            }
            kotlinx.coroutines.delay(350)
        }
    }

    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("白噪音", style = AppType.section, color = Ink.ink)
            Spacer(Modifier.weight(1f))
            Text(
                when {
                    playing.isNotEmpty() -> "${playing.size} 层播放中"
                    paused.isNotEmpty() -> "${paused.size} 层已暂停"
                    else -> "未播放"
                },
                style = AppType.micro, color = Ink.faint
            )
            Spacer(Modifier.width(8.dp))
            NoisePill("手机", primary = false, onClick = onOpenPhoneResources)
            Spacer(Modifier.width(6.dp))
            NoisePill("管理场景", primary = true, onClick = onOpenWhiteNoiseLibrary)
        }
        Spacer(Modifier.height(12.dp))

        // 顶部总控：总音量 + 全部播放/暂停
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("总音量", style = AppType.micro, color = Ink.muted)
            Spacer(Modifier.width(10.dp))
            NoiseVolumeBar(
                value = master,
                onValue = {
                    master = it
                    NoiseEngine.setMasterVolume(it)
                },
                tint = primary,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(10.dp))
            Text(
                "${(master * 100).toInt()}",
                style = AppType.micro.copy(fontFeatureSettings = "tnum"),
                color = Ink.muted,
                modifier = Modifier.width(22.dp)
            )
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier.size(30.dp).clip(CircleShape)
                    .background(if (playing.isEmpty() && paused.isEmpty()) Ink.surfaceHigh else primary)
                    .clickable {
                        errors.putAll(NoiseEngine.toggleAll(scenes))
                        playing = NoiseEngine.playingIds()
                        paused = NoiseEngine.pausedIds()
                    },
                contentAlignment = Alignment.Center
            ) {
                Glyph(
                    if (playing.isEmpty()) GlyphIcon.PLAY else GlyphIcon.PAUSE,
                    if (playing.isEmpty() && paused.isEmpty()) Ink.muted else Color.White,
                    size = 13.dp
                )
            }
        }
        Spacer(Modifier.height(14.dp))

        if (scenes.isEmpty()) {
            EmptyNoise(
                root = root,
                onCreateScene = onOpenWhiteNoiseLibrary,
                onImportFromPhone = onOpenPhoneResources
            )
            return@Column
        }

        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            // 右栏收窄到主界面左栏同宽后，两列封面卡会太挤；窄于 300dp 改单列
            val gridColumns = if (maxWidth < 300.dp) 1 else 2
            LazyVerticalStaggeredGrid(
                columns = StaggeredGridCells.Fixed(gridColumns),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalItemSpacing = 12.dp,
                contentPadding = PaddingValues(bottom = 8.dp)
            ) {
            itemsIndexed(scenes, key = { _, scene -> scene.id }) { index, scene ->
                SceneCard(
                    scene = scene,
                    index = index,
                    playing = scene.id in playing,
                    paused = scene.id in paused,
                    volume = volumes[scene.id] ?: 0.7f,
                    trackIndex = trackIndex[scene.id] ?: 0,
                    mode = MODE_LABELS[modes[scene.id] ?: 1],
                    error = errors[scene.id],
                    onToggle = {
                        val error = NoiseEngine.toggle(scene)
                        if (error == null) {
                            errors.remove(scene.id)
                        } else {
                            errors[scene.id] = error
                        }
                        playing = NoiseEngine.playingIds()
                        paused = NoiseEngine.pausedIds()
                    },
                    onPrev = {
                        NoiseEngine.previous(scene)?.let { errors[scene.id] = it }
                        trackIndex[scene.id] = NoiseEngine.trackOf(scene.id)
                    },
                    onNext = {
                        NoiseEngine.next(scene)?.let { errors[scene.id] = it }
                        trackIndex[scene.id] = NoiseEngine.trackOf(scene.id)
                    },
                    onMode = {
                        NoiseEngine.cycleMode(scene.id)
                        modes[scene.id] = NoiseEngine.modeOf(scene.id)
                    },
                    onVolume = {
                        volumes[scene.id] = it
                        NoiseEngine.setVolume(scene.id, it)
                    }
                )
            }
        }
        }
    }
}

@Composable
private fun EmptyNoise(
    root: java.io.File,
    onCreateScene: () -> Unit,
    onImportFromPhone: () -> Unit
) {
    Column(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .border(1.dp, Ink.outline, RoundedCornerShape(18.dp))
            .padding(16.dp)
    ) {
        Text("还没有白噪音", style = AppType.section, color = Ink.ink)
        Spacer(Modifier.height(6.dp))
        Text("新建一个场景（封面 + 音频），或从手机导入。", style = AppType.meta, color = Ink.muted)
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            NoisePill("新建场景", primary = true, onClick = onCreateScene, big = true)
            Spacer(Modifier.width(8.dp))
            NoisePill("从手机导入", primary = false, onClick = onImportFromPhone, big = true)
        }
        Spacer(Modifier.height(10.dp))
        Text("数据目录：${root.absolutePath}", style = AppType.micro, color = Ink.faint)
    }
}

/** 白噪音标题行/空态的小药丸按钮：primary 用主色突出电脑库入口。 */
@Composable
private fun NoisePill(
    text: String,
    primary: Boolean,
    onClick: () -> Unit,
    big: Boolean = false
) {
    val shape = RoundedCornerShape(50)
    Box(
        Modifier.clip(shape)
            .background(if (primary) MaterialTheme.colorScheme.primary else Ink.surfaceHigh)
            .then(if (primary) Modifier else Modifier.border(1.dp, Ink.outline, shape))
            .clickable(onClick = onClick)
            .padding(
                horizontal = if (big) 11.dp else 9.dp,
                vertical = if (big) 5.dp else 3.dp
            )
    ) {
        Text(
            text,
            style = AppType.micro,
            color = if (primary) MaterialTheme.colorScheme.onPrimary else Ink.muted
        )
    }
}

@Composable
private fun SceneCard(
    scene: NoiseScene,
    index: Int,
    playing: Boolean,
    paused: Boolean,
    volume: Float,
    trackIndex: Int,
    mode: String,
    error: String?,
    onToggle: () -> Unit,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onMode: () -> Unit,
    onVolume: (Float) -> Unit
) {
    val shape = RoundedCornerShape(20.dp)
    val primary = MaterialTheme.colorScheme.primary
    val cover = remember(scene.dir, scene.cover) { loadCover(scene.cover) }
    val gradient = Palette.gradientStops(index % Palette.size)
    val ratio = CARD_RATIOS[index % CARD_RATIOS.size]

    Box(
        Modifier.fillMaxWidth()
            .aspectRatio(ratio)
            .clip(shape)
            .then(if (playing) Modifier.border(1.5.dp, primary.copy(alpha = 0.85f), shape) else Modifier)
    ) {
        if (cover != null) {
            Image(
                bitmap = cover,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Canvas(Modifier.fillMaxSize()) {
                drawRect(Brush.linearGradient(gradient))
                val center = Offset(size.width * 0.78f, size.height * 0.2f)
                repeat(4) { i ->
                    drawCircle(
                        color = Color.White.copy(alpha = 0.06f),
                        radius = size.minDimension * (0.2f + i * 0.15f),
                        center = center,
                        style = Stroke(1.2f)
                    )
                }
            }
        }

        // 底部渐变蒙版：控制区不再是一块实心灰，直接压在封面暗角上
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0.42f to Color.Transparent,
                    0.66f to Color.Black.copy(alpha = 0.28f),
                    1f to Color.Black.copy(alpha = 0.86f)
                )
            )
        )

        Column(
            Modifier.align(Alignment.BottomStart).fillMaxWidth().padding(11.dp)
        ) {
            Text(
                scene.name,
                style = AppType.section.copy(fontSize = 15.sp),
                color = Color.White,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                error ?: when {
                    scene.playableTracks.isEmpty() -> "电脑不支持此格式 · $mode"
                    else -> "${trackIndex + 1}/${scene.playableTracks.size} · $mode"
                },
                style = AppType.micro.copy(fontSize = 9.sp),
                color = if (error != null) Color(0xFFFF9B9B) else Color.White.copy(alpha = 0.72f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(9.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                TransportButton(GlyphIcon.PREV, 22.dp, onPrev)
                Spacer(Modifier.width(5.dp))
                TransportButton(
                    icon = if (playing) GlyphIcon.PAUSE else GlyphIcon.PLAY,
                    size = 28.dp,
                    onClick = onToggle,
                    filled = playing || paused
                )
                Spacer(Modifier.width(5.dp))
                TransportButton(GlyphIcon.NEXT, 22.dp, onNext)
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.clip(RoundedCornerShape(50))
                        .background(Color.Black.copy(alpha = 0.32f))
                        .clickable(onClick = onMode)
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(mode, style = AppType.micro.copy(fontSize = 9.sp), color = Color.White.copy(alpha = 0.85f))
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("音量", style = AppType.micro.copy(fontSize = 9.sp), color = Color.White.copy(alpha = 0.7f))
                Spacer(Modifier.width(7.dp))
                NoiseVolumeBar(volume, onVolume, Color.White, Modifier.weight(1f))
                Spacer(Modifier.width(7.dp))
                Text(
                    "${(volume * 100).toInt()}",
                    style = AppType.micro.copy(fontSize = 9.sp, fontFeatureSettings = "tnum"),
                    color = Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.width(18.dp)
                )
            }
        }

        if (playing || paused) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(9.dp)
                    .clip(RoundedCornerShape(50))
                    .background(primary)
                    .padding(horizontal = 7.dp, vertical = 2.dp)
            ) {
                Text(
                    if (paused) "已暂停" else "播放中",
                    style = AppType.micro.copy(fontSize = 9.sp),
                    color = Color.White
                )
            }
        }
    }
}

@Composable
private fun TransportButton(
    icon: GlyphIcon,
    size: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
    filled: Boolean = false
) {
    Box(
        Modifier.size(size).clip(CircleShape)
            .background(
                when {
                    filled -> MaterialTheme.colorScheme.primary
                    else -> Color.White.copy(alpha = 0.16f)
                }
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Glyph(
            icon,
            if (filled) Color.White else Color.White.copy(alpha = 0.92f),
            size = size * 0.5f,
            strokeWidth = 1.4.dp
        )
    }
}

@Composable
private fun NoiseVolumeBar(
    value: Float,
    onValue: (Float) -> Unit,
    tint: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier.height(20.dp)
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    onValue((offset.x / size.width).coerceIn(0f, 1f))
                }
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    onValue((change.position.x / size.width).coerceIn(0f, 1f))
                    change.consume()
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val cy = size.height / 2f
            val track = 3.5.dp.toPx()
            drawRoundRect(
                Color.White.copy(alpha = 0.24f),
                topLeft = Offset(0f, cy - track / 2),
                size = Size(size.width, track),
                cornerRadius = CornerRadius(track / 2)
            )
            drawRoundRect(
                tint.copy(alpha = 0.92f),
                topLeft = Offset(0f, cy - track / 2),
                size = Size(size.width * value, track),
                cornerRadius = CornerRadius(track / 2)
            )
            drawCircle(Color.White, 4.5.dp.toPx(), Offset(size.width * value, cy))
        }
    }
}
