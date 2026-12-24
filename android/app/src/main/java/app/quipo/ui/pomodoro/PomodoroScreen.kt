package app.quipo.ui.pomodoro

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.quipo.data.PomodoroPrefs
import app.quipo.data.Task
import app.quipo.domain.PomodoroLogic
import app.quipo.domain.PomodoroPhase
import app.quipo.domain.PomodoroState
import app.quipo.domain.quadrant
import app.quipo.ui.components.QuadrantBadge
import app.quipo.ui.components.CircleCheck
import app.quipo.ui.components.StatsGlyph
import app.quipo.ui.components.quadrantColors
import app.quipo.ui.theme.BrandGradient
import app.quipo.ui.theme.ButtonShape
import app.quipo.ui.theme.RestGradient
import app.quipo.ui.theme.Space
import kotlin.math.max

/**
 * 番茄钟。
 *
 * 页面结构（自上而下）：标题+统计 → 计时卡 → 时长（两列，与主按钮同宽）→ 主按钮 → 次操作。
 * 预留：时长区下方还能再放一行「白噪音」之类的专注辅助功能，宽度和间距已按整行设计。
 */
@Composable
fun PomodoroScreen(
    state: PomodoroState,
    tasks: List<Task>,
    todayCount: Int,
    workMinutes: Int,
    breakMinutes: Int,
    onWorkMinutesChange: (Int) -> Unit,
    onBreakMinutesChange: (Int) -> Unit,
    onSelectTask: (Long?) -> Unit,
    /** 打开「选择专注的日程」二级页面。 */
    onOpenTaskPicker: () -> Unit = {},
    /** 把当前日程标记为完成。 */
    onCompleteTask: (Task) -> Unit = {},
    whiteNoiseScenes: List<app.quipo.domain.WhiteNoiseScene> = emptyList(),
    whiteNoiseStates: Map<String, app.quipo.data.WhiteNoiseController.SceneState> = emptyMap(),
    whiteNoiseErrors: Map<String, String> = emptyMap(),
    onWhiteNoiseToggle: (app.quipo.domain.WhiteNoiseScene) -> Unit = {},
    onWhiteNoiseNext: (app.quipo.domain.WhiteNoiseScene) -> Unit = {},
    onWhiteNoisePrevious: (app.quipo.domain.WhiteNoiseScene) -> Unit = {},
    onWhiteNoiseVolume: (app.quipo.domain.WhiteNoiseScene, Float) -> Unit = { _, _ -> },
    onOpenWhiteNoise: () -> Unit = {},
    /** 打开「专注统计」二级页：标题行环形图 / 副标题「今日 N 个」那行 / 表盘长按。 */
    onOpenFocusStats: () -> Unit = {},
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onReset: () -> Unit,
    onSkip: () -> Unit,
    /** 阶段变化的轻量提示（专注完成/休息结束/已重置）；由调用方接到现有 toast。 */
    onFeedback: (String) -> Unit = {}
) {
    var durationTarget by remember { mutableStateOf<DurationTarget?>(null) }
    // 刚勾掉的那条日程：不为空就弹鼓励框，并问要不要选下一条
    var celebration by remember { mutableStateOf<Task?>(null) }
    var confirmReset by remember { mutableStateOf(false) }
    val currentTask = tasks.firstOrNull { it.id == state.taskId }

    // 阶段反馈：只在阶段/运行态/完成轮数变化时比较，每秒倒计时不触发。
    var feedbackFrom by remember { mutableStateOf(state) }
    LaunchedEffect(state.phase, state.running, state.completedWorkRounds) {
        PomodoroLogic.transitionMessage(feedbackFrom, state)?.let(onFeedback)
        feedbackFrom = state
    }

    val scheme = MaterialTheme.colorScheme
    val isRest = state.phase == PomodoroPhase.SHORT_BREAK || state.phase == PomodoroPhase.LONG_BREAK
    val phaseColor by animateColorAsState(
        targetValue = if (isRest) scheme.tertiary else scheme.primary,
        animationSpec = tween(140),
        label = "phaseColor"
    )
    val animatedProgress by animateFloatAsState(
        targetValue = state.progress,
        animationSpec = tween(
            if (state.running) 300 else 110,
            easing = if (state.running) LinearEasing else FastOutSlowInEasing
        ),
        label = "progress"
    )
    val arcBrush = if (isRest) RestGradient else BrandGradient

    // 表盘：单击 = 开始/继续/暂停（符合计时器直觉），长按 = 打开专注统计
    val dialAction: () -> Unit = when {
        !state.running && state.phase == PomodoroPhase.IDLE -> onStart
        !state.running -> onResume
        else -> onPause
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val isWide = maxWidth >= 720.dp
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight()
                .padding(horizontal = Space.xl)
        ) {
        // 状态胶囊挪到副标题行，右上角让给统计入口（环形图），语义更清楚
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(top = Space.pageTop)
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = "番茄钟",
                    style = MaterialTheme.typography.displaySmall,
                    color = MaterialTheme.colorScheme.onBackground
                )
                // 统计摘要既是信息，也是进专注统计的入口
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(onClick = onOpenFocusStats)
                        .padding(horizontal = 2.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "今日 $todayCount 个 · 本轮 ${state.completedWorkRounds} 个 · ",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = PomodoroLogic.phaseText(state),
                        style = MaterialTheme.typography.labelMedium,
                        color = phaseColor
                    )
                    Text(
                        text = " ›",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            IconButton(
                onClick = onOpenFocusStats,
                modifier = Modifier.semantics { contentDescription = "专注统计" }
            ) {
                StatsGlyph(tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

            if (isWide) {
                /*
                 * 宽屏：左边一个大时钟顶满高度，右边一栏窄的
                 * （上：时长与主按钮，下：白噪音），比例 0.618 : 0.382。
                 */
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Column(
                        modifier = Modifier
                            .weight(0.618f)
                            .fillMaxHeight()
                            // 底部正好让开 dock（52 高 + 16 外边距）再多 8dp 呼吸
                            .padding(bottom = 76.dp, top = Space.s),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        TimerCardBlock(
                            state = state,
                            phaseColor = phaseColor,
                            arcBrush = arcBrush,
                            animatedProgress = animatedProgress,
                            currentTask = currentTask,
                            onDialClick = dialAction,
                            onDialLongClick = onOpenFocusStats,
                            onPickTask = onOpenTaskPicker,
                            onCompleteTask = {
                                currentTask?.let { done ->
                                    onCompleteTask(done)
                                    onSelectTask(null)
                                    celebration = done
                                }
                            },
                            ringSize = 360.dp,
                            expand = true,
                            modifier = Modifier.fillMaxHeight().weight(1f)
                        )
                    }
                    Column(
                        modifier = Modifier
                            .weight(0.382f)
                            .fillMaxHeight()
                            // 顶部和左栏保持同一个内边距，两栏才齐平
                            .padding(start = Space.l, top = Space.s, bottom = 76.dp)
                    ) {
                        ControlsBlock(
                            whiteNoiseOnTop = true,
                            modifier = Modifier.fillMaxHeight(),
                            state = state,
                            workMinutes = workMinutes,
                            breakMinutes = breakMinutes,
                            onWorkDuration = { durationTarget = DurationTarget.WORK },
                            onBreakDuration = { durationTarget = DurationTarget.BREAK },
                            onStart = onStart,
                            onPause = onPause,
                            onResume = onResume,
                            onReset = onReset,
                            onSkip = onSkip,
                            onResetRequest = { confirmReset = true },
                            whiteNoiseScenes = whiteNoiseScenes,
                            whiteNoiseStates = whiteNoiseStates,
                            whiteNoiseErrors = whiteNoiseErrors,
                            onWhiteNoiseToggle = onWhiteNoiseToggle,
                            onWhiteNoiseNext = onWhiteNoiseNext,
                            onWhiteNoisePrevious = onWhiteNoisePrevious,
                            onWhiteNoiseVolume = onWhiteNoiseVolume,
                            onOpenWhiteNoise = onOpenWhiteNoise
                        )
                        Spacer(Modifier.height(Space.listBottom))
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                ) {
                    Spacer(Modifier.height(Space.l))
                    TimerCardBlock(
                        state = state,
                        phaseColor = phaseColor,
                        arcBrush = arcBrush,
                        animatedProgress = animatedProgress,
                        currentTask = currentTask,
                        onDialClick = dialAction,
                        onDialLongClick = onOpenFocusStats,
                        onPickTask = onOpenTaskPicker,
                        onCompleteTask = {
                            currentTask?.let { done ->
                                onCompleteTask(done)
                                onSelectTask(null)
                                celebration = done
                            }
                        },
                        ringSize = 212.dp
                    )
                    Spacer(Modifier.height(Space.m))
                    ControlsBlock(
                        state = state,
                        workMinutes = workMinutes,
                        breakMinutes = breakMinutes,
                        onWorkDuration = { durationTarget = DurationTarget.WORK },
                        onBreakDuration = { durationTarget = DurationTarget.BREAK },
                        onStart = onStart,
                        onPause = onPause,
                        onResume = onResume,
                        onReset = onReset,
                        onSkip = onSkip,
                        onResetRequest = { confirmReset = true },
                        whiteNoiseScenes = whiteNoiseScenes,
                        whiteNoiseStates = whiteNoiseStates,
                        whiteNoiseErrors = whiteNoiseErrors,
                        onWhiteNoiseToggle = onWhiteNoiseToggle,
                        onWhiteNoiseNext = onWhiteNoiseNext,
                        onWhiteNoisePrevious = onWhiteNoisePrevious,
                        onWhiteNoiseVolume = onWhiteNoiseVolume,
                        onOpenWhiteNoise = onOpenWhiteNoise
                    )
                    Spacer(Modifier.height(Space.listBottom))
                }
            }
        }
    }

    // ---------- 时长选择对话框 ----------
    durationTarget?.let { target ->
        DurationDialog(
            title = if (target == DurationTarget.WORK) "专注时长" else "休息时长",
            options = if (target == DurationTarget.WORK) PomodoroPrefs.workOptions else PomodoroPrefs.breakOptions,
            current = if (target == DurationTarget.WORK) workMinutes else breakMinutes,
            onPick = { minutes ->
                if (target == DurationTarget.WORK) onWorkMinutesChange(minutes) else onBreakMinutesChange(minutes)
                durationTarget = null
            },
            onDismiss = { durationTarget = null }
        )
    }

    // ---------- 完成一条之后的鼓励 ----------
    celebration?.let { done ->
        val encouragement = remember(done.id) {
            listOf(
                "又清掉一件，专注的样子挺好看。",
                "这一条搞定了，节奏不错。",
                "推进感 +1，趁热再来一轮？",
                "手里的事少了一件，轻松一点。"
            ).random()
        }
        AlertDialog(
            onDismissRequest = { celebration = null },
            icon = { Text("🍅", style = MaterialTheme.typography.displaySmall) },
            title = { Text("完成一件！") },
            text = {
                Column {
                    Text("「${done.title}」已勾掉。$encouragement")
                    if (state.phase != PomodoroPhase.IDLE) {
                        Spacer(Modifier.height(Space.s))
                        Text(
                            text = if (state.running) {
                                "番茄钟还在计时，可以选下一条继续专注。"
                            } else {
                                "计时暂停中，随时可以继续。"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        celebration = null
                        onOpenTaskPicker()
                    },
                    shape = ButtonShape
                ) { Text("选下一个待办") }
            },
            dismissButton = {
                TextButton(onClick = { celebration = null }) { Text("先歇一会") }
            }
        )
    }

    // ---------- 重置确认（有活动轮次时） ----------
    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("重置本轮？") },
            text = {
                Text(
                    "当前这一轮（${PomodoroLogic.phaseText(state)}）会被丢弃，" +
                        "未完成的专注不会计入统计。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmReset = false
                    onReset()
                }) {
                    Text("重置", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text("取消") }
            }
        )
    }
}

private enum class DurationTarget { WORK, BREAK }

/** 时长卡片：标签 + 数值 + 展开提示，宽度由父 Row 的 weight 决定，和主按钮对齐。 */
/** 计时卡：进度环 + 剩余时间。宽屏用大尺寸，窄屏 212dp。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TimerCardBlock(
    state: PomodoroState,
    phaseColor: Color,
    arcBrush: Brush,
    animatedProgress: Float,
    currentTask: Task?,
    onDialClick: () -> Unit,
    onDialLongClick: () -> Unit,
    onPickTask: () -> Unit,
    onCompleteTask: () -> Unit,
    ringSize: Dp,
    expand: Boolean = false,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    // 宽屏（expand）时卡片撑满整列高度：上顶标题、下抵 dock
    Column(
        modifier
            .fillMaxWidth()
            .then(if (expand) Modifier.fillMaxHeight() else Modifier)
    ) {
        if (!expand) Spacer(Modifier.height(Space.l))

        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (expand) Modifier.fillMaxHeight() else Modifier),
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 2.dp
        ) {
            Column(
                modifier = Modifier
                    .then(if (expand) Modifier.fillMaxHeight() else Modifier)
                    .padding(vertical = Space.xxl, horizontal = Space.l),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = if (expand) Modifier.weight(1f) else Modifier,
                    contentAlignment = Alignment.Center
                ) {
                    Canvas(
                        modifier = Modifier
                            .size(ringSize)
                            .clip(CircleShape)
                            .combinedClickable(
                                onClick = onDialClick,
                                onLongClick = onDialLongClick
                            )
                    ) {
                        val strokeWidth = 12.dp.toPx()
                        val inset = strokeWidth / 2f
                        val arcSize = Size(size.width - strokeWidth, size.height - strokeWidth)
                        val topLeft = Offset(inset, inset)

                        drawArc(
                            color = scheme.surfaceContainerHigh,
                            startAngle = -90f,
                            sweepAngle = 360f,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = strokeWidth)
                        )
                        /*
                         * 进度环的"最小可视单位"是一个圆点，而不是一个小角度：
                         * 圆头笔帽下，弧长 s 的图形是「长 = 线宽 + s」的胶囊，
                         * 只有当 s = 0 时才是正圆（直径 = 线宽）。
                         * 所以 s < 1dp 时直接画圆点，超过之后再画弧。
                         */
                        val radiusPx = arcSize.width / 2f
                        val sweep = 360f * animatedProgress
                        val arcLengthPx = (sweep / 360f) * (2f * Math.PI.toFloat() * radiusPx)

                        // 会话一旦开始（非 IDLE），哪怕进度是 0 也要有那个圆点，
                        // 否则「25:00」那一秒环上是空的
                        val sessionActive = state.phase != PomodoroPhase.IDLE
                        if (sessionActive && arcLengthPx < 1.dp.toPx()) {
                            drawCircle(
                                color = phaseColor,
                                radius = strokeWidth / 2f,
                                center = Offset(size.width / 2f, size.height / 2f - radiusPx)
                            )
                        } else if (sweep >= 0.1f) {
                            drawArc(
                                brush = arcBrush,
                                startAngle = -90f,
                                sweepAngle = sweep,
                                useCenter = false,
                                topLeft = topLeft,
                                size = arcSize,
                                style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
                            )
                        }
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = state.displayTime,
                            style = MaterialTheme.typography.displayMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(Modifier.height(Space.xs))
                        Text(
                            text = PomodoroLogic.phaseText(state),
                            style = MaterialTheme.typography.labelMedium,
                            color = phaseColor
                        )
                    }
                }

                Spacer(Modifier.height(Space.l))

                FocusTaskBar(
                    task = currentTask,
                    frozen = !state.canChangeTask,
                    paused = !state.running,
                    freeFocus = state.taskId == null,
                    onPickTask = onPickTask,
                    onCompleteTask = onCompleteTask
                )
            }
        }

        Spacer(Modifier.height(Space.m))


    }
}

/**
 * 计时器底下的「当前专注日程」一条：左边一个圈，右边日程卡。
 *
 * - 还没有日程：只画一个圆角描边的入口，点它进「选择专注的日程」页面；
 * - 已有日程：左边是和日程页一样的勾选圈，点它就是完成这条日程（完成后清空，
 *   并弹鼓励框问要不要选下一条）；点右边的日程卡则可以换一条。
 */
@Composable
private fun FocusTaskBar(
    task: Task?,
    frozen: Boolean,
    paused: Boolean,
    freeFocus: Boolean,
    onPickTask: () -> Unit,
    onCompleteTask: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
    if (task == null) {
        // 入口：文字外面套一圈圆角描边，不画图标
        val entryShape = RoundedCornerShape(16.dp)
        Box(
            modifier = Modifier
                .clip(entryShape)
                .border(1.5.dp, scheme.outline.copy(alpha = 0.55f), entryShape)
                .clickable(enabled = !frozen, onClick = onPickTask)
                .padding(horizontal = Space.xl, vertical = Space.m),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = focusTaskEmptyEntryLabel(freeFocus = freeFocus, frozen = frozen, paused = paused),
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant.copy(alpha = if (frozen) 0.55f else 1f)
            )
        }
    } else {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            // CircleCheck 的视觉圆 22dp、外层触控区 44dp，两边各带 11dp 透明留白；
            // 这里不再额外加间距，视觉间隔和原来的 8dp 接近，同时保证勾选圈可点区 ≥44dp
            horizontalArrangement = Arrangement.spacedBy(0.dp)
        ) {
            // 和日程页同一个勾选圈：点一下即完成
            val qColors = quadrantColors(task.quadrant())
            CircleCheck(
                checked = false,
                color = qColors.accent,
                onColor = qColors.onAccent,
                onClick = onCompleteTask,
                size = 22.dp
            )
            Surface(
                onClick = { if (!frozen) onPickTask() },
                enabled = !frozen,
                shape = RoundedCornerShape(14.dp),
                color = scheme.surfaceContainerLow
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = Space.m, vertical = Space.s),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    QuadrantBadge(task.quadrant(), size = 18)
                    Spacer(Modifier.width(Space.s))
                    Text(
                        text = task.title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 200.dp)
                    )
                }
            }
        }
    }
        if (frozen) {
            Spacer(Modifier.height(Space.xs))
            Text(
                text = if (paused) "本轮专注已暂停，继续或重置后可切换" else "本轮专注进行中，结束后可切换",
                style = MaterialTheme.typography.labelSmall,
                color = scheme.onSurfaceVariant
            )
        }
    }
}

/**
 * K37：没有绑定日程时，底部入口的文字。
 *
 * - 未开始：仍是“选择要专注的日程”入口；
 * - 已开始的自由专注（运行或暂停）：保留“自由专注”这个模式身份；
 * - 绑定任务但当前任务表暂时找不到：才退回原来的冻结状态提示。
 *
 * 暂停/运行状态已经由表盘和下方说明表达，不再把自由专注入口替换成重复的“本轮已暂停”。
 */
internal fun focusTaskEmptyEntryLabel(freeFocus: Boolean, frozen: Boolean, paused: Boolean): String =
    when {
        frozen && freeFocus -> "自由专注"
        frozen && paused -> "本轮已暂停"
        frozen -> "本轮专注进行中"
        else -> "选择要专注的日程"
    }

/** 时长、主按钮、次操作、白噪音：宽屏放右栏，窄屏接在计时卡下面。 */
@Composable
private fun ControlsBlock(
    state: PomodoroState,
    workMinutes: Int,
    breakMinutes: Int,
    onWorkDuration: () -> Unit,
    onBreakDuration: () -> Unit,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onReset: () -> Unit,
    onSkip: () -> Unit,
    /** 有活动轮次时由页面弹确认；没有轮次时直接重置。 */
    onResetRequest: () -> Unit,
    whiteNoiseScenes: List<app.quipo.domain.WhiteNoiseScene>,
    whiteNoiseStates: Map<String, app.quipo.data.WhiteNoiseController.SceneState>,
    whiteNoiseErrors: Map<String, String> = emptyMap(),
    onWhiteNoiseToggle: (app.quipo.domain.WhiteNoiseScene) -> Unit,
    onWhiteNoiseNext: (app.quipo.domain.WhiteNoiseScene) -> Unit,
    onWhiteNoisePrevious: (app.quipo.domain.WhiteNoiseScene) -> Unit,
    onWhiteNoiseVolume: (app.quipo.domain.WhiteNoiseScene, Float) -> Unit,
    onOpenWhiteNoise: () -> Unit,
    whiteNoiseOnTop: Boolean = false,
    modifier: Modifier = Modifier
) {
    Column(modifier.fillMaxWidth()) {
        if (whiteNoiseOnTop && whiteNoiseScenes.isNotEmpty()) {
            // 宽屏：白噪音铺满上半，一直顶到时长设置
            app.quipo.ui.whitenoise.WhiteNoiseCard(
                scenes = whiteNoiseScenes,
                states = whiteNoiseStates,
                errors = whiteNoiseErrors,
                onToggle = onWhiteNoiseToggle,
                onNext = onWhiteNoiseNext,
                onPrevious = onWhiteNoisePrevious,
                onVolume = onWhiteNoiseVolume,
                onSelect = { scene ->
                    if (whiteNoiseStates[scene.id]?.playing != true) onWhiteNoiseToggle(scene)
                },
                onOpen = onOpenWhiteNoise,
                expand = true,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.height(Space.m))
        }

        // ---------- 时长（两列，与主按钮同宽） ----------
        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
            DurationCard(
                label = "专注",
                minutes = workMinutes,
                modifier = Modifier.weight(1f),
                onClick = onWorkDuration
            )
            DurationCard(
                label = "休息",
                minutes = breakMinutes,
                modifier = Modifier.weight(1f),
                onClick = onBreakDuration
            )
        }

        Spacer(Modifier.height(Space.m))

        // ---------- 主操作 ----------
        val primaryLabel = PomodoroLogic.primaryActionLabel(state)
        val primaryAction = when {
            !state.running && state.phase == PomodoroPhase.IDLE -> onStart
            !state.running -> onResume
            else -> onPause
        }
        Button(
            onClick = primaryAction,
            shape = ButtonShape,
            modifier = Modifier.fillMaxWidth().height(56.dp)
        ) {
            Text(primaryLabel, style = MaterialTheme.typography.titleMedium)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center
        ) {
            TextButton(
                onClick = onSkip,
                // 运行/暂停的活动轮次都可跳过；IDLE 没有可跳过的轮次（用户 09:08 纠正）
                enabled = PomodoroLogic.canSkip(state)
            ) { Text("跳过本轮") }
            TextButton(onClick = {
                if (PomodoroLogic.resetNeedsConfirm(state)) onResetRequest() else onReset()
            }) {
                Text("重置", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        Spacer(Modifier.height(Space.m))

        // ---------- 白噪音（窄屏放在最后） ----------
        if (!whiteNoiseOnTop && whiteNoiseScenes.isNotEmpty()) {
            app.quipo.ui.whitenoise.WhiteNoiseCard(
                scenes = whiteNoiseScenes,
                states = whiteNoiseStates,
                errors = whiteNoiseErrors,
                onToggle = onWhiteNoiseToggle,
                onNext = onWhiteNoiseNext,
                onPrevious = onWhiteNoisePrevious,
                onVolume = onWhiteNoiseVolume,
                onSelect = { scene ->
                    if (whiteNoiseStates[scene.id]?.playing != true) onWhiteNoiseToggle(scene)
                },
                onOpen = onOpenWhiteNoise
            )
        }

    }
}

@Composable
private fun DurationCard(
    label: String,
    minutes: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        modifier = modifier,
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "$minutes 分钟",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
            Text(
                text = "▾",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun DurationDialog(
    title: String,
    options: List<Int>,
    current: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(Modifier.heightIn(max = 380.dp)) {
                items(options) { minutes ->
                    val selected = minutes == current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { onPick(minutes) }
                            .background(
                                if (selected) MaterialTheme.colorScheme.primaryContainer
                                else Color.Transparent
                            )
                            .padding(horizontal = Space.m, vertical = Space.m),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "$minutes 分钟",
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (selected) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.weight(1f)
                        )
                        if (selected) {
                            Text(
                                text = "✓",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    HorizontalDivider(
                        thickness = 1.dp,
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
                    )
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}
