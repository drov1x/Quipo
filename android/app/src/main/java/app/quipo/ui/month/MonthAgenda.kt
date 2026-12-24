package app.quipo.ui.month

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Task
import app.quipo.domain.DateLabels
import app.quipo.domain.MonthGrid
import app.quipo.domain.splitPendingDone
import app.quipo.ui.repeat.RepeatFormat
import app.quipo.ui.theme.Space
import java.time.LocalDate
import java.time.YearMonth

/**
 * 月历单元格里要展示的卡片，以及是否还有放不下的。
 *
 * 排序口径与列表一致（复用 [splitPendingDone]）：
 * 未完成在前（按 dueAt 升序，无日期垫底），已完成在后（按 doneAt 倒序）。
 * 上限是 [MAX_CARDS]（宽松上限，只防极端高度）：任务数不超过 maxCards 时全部展示；
 * 超过时展示 maxCards - 1 张 + 省略号，并标记 [hasMore]。
 * 实际能放几张由格子高度算出来（见 [monthAgendaCardSlots]）。
 */
data class MonthAgendaDisplay(
    val cards: List<Task>,
    val hasMore: Boolean
)

/**
 * 纯函数：决定一个日期格子里展示哪几张卡片。可脱离 Compose 单测。
 *
 * [maxCards] 是这一格最多能放几张卡片（默认 [MAX_CARDS]）：
 * - 任务数 <= maxCards：全部展示，[MonthAgendaDisplay.hasMore] = false；
 * - 任务数 > maxCards：展示 maxCards - 1 张 + 省略号（maxCards <= 1 时仍保留 1 张，避免只剩省略号）；
 * - maxCards <= 0：一张也不展示（高度连一行都放不下），有任务时仍标记 hasMore。
 */
fun monthAgendaDisplay(tasks: List<Task>, maxCards: Int = MAX_CARDS): MonthAgendaDisplay {
    if (tasks.isEmpty()) return MonthAgendaDisplay(cards = emptyList(), hasMore = false)
    if (maxCards <= 0) return MonthAgendaDisplay(cards = emptyList(), hasMore = true)
    val sections = splitPendingDone(tasks)
    val ordered = sections.pending + sections.completed
    val limit = maxCards.coerceAtMost(MAX_CARDS)
    return if (ordered.size <= limit) {
        MonthAgendaDisplay(cards = ordered, hasMore = false)
    } else {
        MonthAgendaDisplay(cards = ordered.take((limit - 1).coerceAtLeast(1)), hasMore = true)
    }
}

/**
 * 一格最多画多少张卡片：只是个宽松上限，防止极端高度下算出行数爆炸。
 *
 * 正常手机/平板（一行十几到一百多 dp）远达不到；实际容量由 [monthAgendaCardSlots] 按高度算。
 */
private const val MAX_CARDS = 20

/** 一张卡片可读所需的最小行高（9sp 文字 + 圆角底）。压到 11dp 仍能完整显示一行 9sp 文字。 */
internal val AgendaCardMinHeight = 11.dp

/** 卡片之间的间距：卡片列的实际布局（[Arrangement.spacedBy]）与容量公式都用它。 */
internal val AgendaCardGap = 0.5.dp

/** 正常模式日期号圆的直径：30dp（28~32dp），配 13sp 数字，好点也好认。 */
private val AgendaNumberSize = 30.dp

/**
 * 正常模式日期号所在触控带的高度：圆 30dp + 上下各 1dp 余量。
 * 整条带宽 32dp、横跨整格，点日期附近不会落到下方卡片上。
 */
private val AgendaNumberBandHeight = 32.dp

/** 日期触控带与卡片区之间的间距（与容量公式里的固定占用保持一致）。 */
private val AgendaNumberGap = 2.dp

/**
 * 行高紧张时的紧凑日期号高度。
 *
 * 横屏手机 6 周月份：一行的可用高度只有 ~32dp，常规 30dp 日期号 + 间距会把卡片区压到
 * 连一行 12dp 的卡片都放不下。压到 14dp（9sp 数字仍清晰）就能留出一行可读卡片。
 */
private val AgendaCompactNumberHeight = 14.dp

/**
 * 卡片区高度能放下几行，最多 [MAX_CARDS] 行。
 *
 * 纯函数，供 [MonthAgendaGrid] 按日期格实际高度自适应张数，也便于单测：
 * - 一行卡片占 [AgendaCardMinHeight] + [AgendaCardGap]（11.5dp），n 行需要 11.5n - 0.5 dp；
 * - < 11dp：0 行（只显示日期数字，不画被裁成细条的卡片）；
 * - 11dp：1 行；22.5dp：2 行；34dp：3 行；…… 91.5dp：8 行；103dp：9 行；
 * - 封顶 [MAX_CARDS]（20）行，只防极端高度。
 *
 * 有更多任务时最后一行放省略号（非 weight 子项，约 9dp），所以 n 行实际是 n-1 张卡 + 省略号，
 * 间距 n-1 个。阈值处每张卡分到 (11.5n-0.5-9-0.5(n-1))/(n-1) = 11 + 2/(n-1) dp >= 11dp，
 * 省略号不会把卡片压到 [AgendaCardMinHeight] 以下。
 */
fun monthAgendaCardSlots(availableHeight: Dp): Int {
    if (availableHeight <= 0.dp) return 0
    val row = AgendaCardMinHeight.value + AgendaCardGap.value
    return ((availableHeight.value + AgendaCardGap.value) / row).toInt().coerceIn(0, MAX_CARDS)
}

/**
 * 正常模式下日期格中被固定占用、不能给卡片的高度：
 * 上下 padding 2dp + 日期触控带 32dp + 间距 2dp = 36dp。
 * [MonthAgendaGrid] 的容量计算与 [AgendaDayCell] 的实际布局共用这个值。
 */
internal val AgendaCellChromeHeight = 2.dp + AgendaNumberBandHeight + AgendaNumberGap

/** 紧凑模式的固定占用：上下 padding 2dp + 日期数字 14dp（不再留间距）。 */
internal val AgendaCellChromeCompactHeight = 2.dp + AgendaCompactNumberHeight

/**
 * 一行高度对应的日期区布局：是否切紧凑日期号、卡片区能放几行。
 *
 * 抽成纯函数让布局和单测用同一套常数，改了日期号尺寸/间距后容量公式不会和实际布局走散。
 */
internal data class MonthAgendaRowLayout(val compact: Boolean, val slots: Int)

internal fun monthAgendaRowLayout(rowHeight: Dp): MonthAgendaRowLayout {
    val normalCardArea = (rowHeight - AgendaCellChromeHeight).coerceAtLeast(0.dp)
    val compact = monthAgendaCardSlots(normalCardArea) == 0 &&
        monthAgendaCardSlots(
            (rowHeight - AgendaCellChromeCompactHeight).coerceAtLeast(0.dp)
        ) > 0
    val chromeHeight = if (compact) AgendaCellChromeCompactHeight else AgendaCellChromeHeight
    return MonthAgendaRowLayout(
        compact = compact,
        slots = monthAgendaCardSlots((rowHeight - chromeHeight).coerceAtLeast(0.dp))
    )
}

/**
 * 月日程视图的展开态网格：7 列不变，但每行分到更多高度，
 * 日期数字下面纵向排「窄短卡片」。
 *
 * 组件本身不带滚动、不自己决定高度：调用方给多大就 [fillMaxSize] 多大，
 * 周行用 weight 均分剩余高度，于是格子被纵向拉开。每行实际高度会反过来决定
 * 这一格最多画几张可读卡片（见 [monthAgendaCardSlots]）：横屏手机扣掉底栏后一行约 32dp 时
 * 只画 1 张，而不是把多张压成 4dp 的色条；竖屏一行一百多 dp 时会尽量多放，
 * 不再固定停在 4 张。
 * 点击整格（含数字、空白、省略号）回调 [onSelectDate]；点击卡片回调 [onOpen]。
 *
 * [bottomInset] 是悬浮底栏/右下角 + 盖住内容区的高度（没有底栏时为 0）：整体在底部让出这段，
 * 6 周月份的最后 1–2 行才不会被底栏和 FAB 压住，日期保持可点、卡片不被裁切。
 */
@Composable
fun MonthAgendaGrid(
    month: YearMonth,
    selected: LocalDate,
    today: LocalDate,
    byDay: Map<LocalDate, List<Task>>,
    accentOf: (Task) -> Color,
    onSelectDate: (LocalDate) -> Unit,
    onOpen: (Long) -> Unit,
    bottomInset: Dp = 0.dp,
    modifier: Modifier = Modifier
) {
    // padding 放在 fillMaxSize 之后：内容（含行高计算）让出底栏，手势热区仍是整块。
    Column(modifier = modifier.fillMaxSize().padding(bottom = bottomInset)) {
        AgendaWeekdayRow()
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            val weeks = remember(month) { MonthGrid.weeksWithAdjacent(month) }
            // 每个周行实际分到的高度：周数多、可用高度少时行会变矮。
            val rowHeight = if (weeks.isEmpty()) 0.dp else maxHeight / weeks.size
            // 常规日期号放不下一张卡片、但紧凑日期号可以时，切紧凑模式（横屏手机 6 周月份）。
            val layout = monthAgendaRowLayout(rowHeight)
            val compact = layout.compact
            val slots = layout.slots
            Column(Modifier.fillMaxSize()) {
                weeks.forEach { week ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(horizontal = Space.s)
                    ) {
                        week.forEach { date ->
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                            ) {
                                AgendaDayCell(
                                    date = date,
                                    tasks = byDay[date].orEmpty(),
                                    isSelected = date == selected,
                                    isToday = date == today,
                                    inMonth = MonthGrid.inDisplayedMonth(date, month),
                                    accentOf = accentOf,
                                    today = today,
                                    maxCards = slots,
                                    showEllipsis = slots >= 2,
                                    compact = compact,
                                    onSelect = { onSelectDate(date) },
                                    onOpen = onOpen
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 与 MonthScreen 的星期行同款：28dp 高、Space.s 行内边距、7 列均分。 */
@Composable
private fun AgendaWeekdayRow() {
    val labels = listOf("一", "二", "三", "四", "五", "六", "日")
    Row(
        Modifier
            .fillMaxWidth()
            .height(28.dp)
            .padding(horizontal = Space.s)
    ) {
        labels.forEach { label ->
            Text(
                text = label,
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 单个日期格：日期数字 + 按高度自适应的若干窄卡片（放不下时以省略号收尾）。
 *
 * 整格可点（选中日期）；卡片自己是更内层的 clickable，
 * 指针事件会被内层消费，不会同时触发选中。
 */
@Composable
private fun AgendaDayCell(
    date: LocalDate,
    tasks: List<Task>,
    isSelected: Boolean,
    isToday: Boolean,
    /** 是否属于当前展示月；前后月的相邻日期淡化显示、不画卡片。 */
    inMonth: Boolean,
    accentOf: (Task) -> Color,
    today: LocalDate,
    maxCards: Int,
    showEllipsis: Boolean,
    compact: Boolean,
    onSelect: () -> Unit,
    onOpen: (Long) -> Unit
) {
    val display = monthAgendaDisplay(tasks, maxCards)
    Column(
        modifier = Modifier
            .fillMaxSize()
            .clipToBounds()
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onSelect)
            .padding(horizontal = 1.dp, vertical = 1.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        AgendaDayNumber(
            date = date,
            isSelected = isSelected,
            isToday = isToday,
            inMonth = inMonth,
            // 高度只够 0/1 张卡时放不下省略号，用日期旁的小圆点提示「还有更多」。
            showMoreDot = inMonth && display.hasMore && !showEllipsis,
            compact = compact
        )
        if (!compact && inMonth) Spacer(Modifier.height(AgendaNumberGap))
        if (!inMonth) return@Column
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            verticalArrangement = Arrangement.spacedBy(AgendaCardGap)
        ) {
            // 用 weight(fill = false) + 最大高度：空间富余时卡片保持 14~16dp 的紧凑高度，
            // 空间不足时按比例收缩而不是溢出格子。
            display.cards.forEach { task ->
                // 淡入按任务 id 绑定：同一位置换成另一条任务时重新淡入，
                // 仅顺序变化（同一个 key 被移动）则保留已完成的 alpha，不重复动画。
                // key 不产生布局节点，weight 仍作用在 AgendaCard 的 Box 上（Column 的直接子节点）。
                val cardModifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                key(task.id) {
                    AgendaCard(
                        task = task,
                        accent = accentOf(task),
                        today = today,
                        onClick = { onOpen(task.id) },
                        modifier = cardModifier
                    )
                }
            }
            if (display.hasMore && showEllipsis) {
                Text(
                    text = "…",
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        lineHeight = 11.sp
                    ),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * 日期数字。今天与选中可同时出现：
 * - 选中：主色实心圆 + onPrimary 文字；
 * - 今天：primaryContainer 软底 + 主色文字，并在数字下加一个小圆点；
 * - 今天且选中：实心圆 + 白字 + 白点。
 * - 还有更多日程但卡片区放不下省略号（0/1 张卡）：数字右侧加一个小圆点。
 */
@Composable
private fun AgendaDayNumber(
    date: LocalDate,
    isSelected: Boolean,
    isToday: Boolean,
    showMoreDot: Boolean = false,
    inMonth: Boolean = true,
    compact: Boolean = false
) {
    val scheme = MaterialTheme.colorScheme
    val numberSize = if (compact) AgendaCompactNumberHeight else AgendaNumberSize
    val bandHeight = if (compact) AgendaCompactNumberHeight else AgendaNumberBandHeight
    val background = when {
        isSelected -> scheme.primary
        isToday -> scheme.primaryContainer
        else -> Color.Transparent
    }
    val numberColor = when {
        isSelected -> scheme.onPrimary
        isToday -> scheme.onPrimaryContainer
        !inMonth -> scheme.onSurfaceVariant.copy(alpha = 0.5f)
        else -> scheme.onSurface
    }
    Row(
        // 整条触控带（正常 32dp / 紧凑 14dp）横跨整格：点日期及周围空白都归整格点击，不会命中下方卡片。
        modifier = Modifier
            .fillMaxWidth()
            .height(bandHeight),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Column(
            modifier = Modifier
                .size(numberSize)
                .clip(CircleShape)
                .background(background),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = date.dayOfMonth.toString(),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontSize = if (compact) 11.sp else 13.sp,
                    lineHeight = if (compact) 11.sp else 15.sp
                ),
                color = numberColor,
                fontWeight = if (isSelected || isToday) FontWeight.Bold else FontWeight.Normal,
                textAlign = TextAlign.Center,
                maxLines = 1
            )
            if (isToday) {
                Spacer(Modifier.height(1.dp))
                Box(
                    Modifier
                        .size(2.dp)
                        .clip(CircleShape)
                        .background(if (isSelected) scheme.onPrimary else scheme.onPrimaryContainer)
                )
            }
        }
        if (showMoreDot) {
            Spacer(Modifier.width(1.dp))
            Box(
                Modifier
                    .size(3.dp)
                    .clip(CircleShape)
                    .background(scheme.onSurfaceVariant)
            )
        }
    }
}

/** 月卡片的派生信息：开始时刻（HH:mm）与是否逾期；纯函数，便于单测。 */
data class MonthAgendaCardMeta(
    val time: String?,
    val overdue: Boolean
)

/**
 * 月卡片最小信息（M-U02-08）：时间取 `startAt ?: dueAt` 的 HH:mm；
 * 逾期沿用列表卡口径（未完成且 dueAt 早于今天），已完成一律不标逾期。
 */
fun monthAgendaCardMeta(task: Task, today: LocalDate): MonthAgendaCardMeta {
    val at = task.startAt ?: task.dueAt
    return MonthAgendaCardMeta(
        time = at?.let(DateLabels::time),
        overdue = !task.done && RepeatFormat.overdueDays(task.dueAt, today) > 0
    )
}

/**
 * 窄短卡片：圆角轻底，不用 Material Card（避免阴影和过大内边距）。
 *
 * 单行最小信息：清单色点 + 开始时刻 + 标题（标题占剩余宽度、末尾省略）；
 * 逾期用 error 红边 + 红字（不额外占宽度），已完成用灰底、删除线、弱化文字。
 */
@Composable
private fun AgendaCard(
    task: Task,
    accent: Color,
    today: LocalDate,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    // 首次进入组合时淡入（进入/展开月日程）；重组、数据更新不会重启动画。
    // 旋转/进程重建会重新组合，重新淡入是可接受的。
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        alpha.animateTo(1f, tween(durationMillis = 180))
    }
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.background.luminance() < 0.5f
    val meta = monthAgendaCardMeta(task, today)
    val background = if (task.done) {
        scheme.onSurfaceVariant.copy(alpha = 0.14f)
    } else {
        accent.copy(alpha = if (dark) 0.34f else 0.18f)
    }
    val textColor = when {
        task.done -> scheme.onSurfaceVariant.copy(alpha = 0.75f)
        meta.overdue -> scheme.error
        else -> scheme.onSurface
    }
    val shape = RoundedCornerShape(4.dp)
    Box(
        modifier = modifier
            .graphicsLayer { this.alpha = alpha.value }
            .heightIn(max = 16.dp)
            .clip(shape)
            .background(background)
            .then(
                if (meta.overdue) {
                    Modifier.border(1.dp, scheme.error.copy(alpha = 0.65f), shape)
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 2.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier
                    .size(3.dp)
                    .clip(CircleShape)
                    .background(if (task.done) scheme.onSurfaceVariant else accent)
            )
            meta.time?.let { time ->
                Spacer(Modifier.width(2.dp))
                Text(
                    text = time,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        lineHeight = 11.sp
                    ),
                    color = textColor,
                    maxLines = 1,
                    softWrap = false
                )
            }
            Spacer(Modifier.width(2.dp))
            Text(
                text = task.title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 11.sp,
                    lineHeight = 11.sp
                ),
                color = textColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textDecoration = if (task.done) TextDecoration.LineThrough else null
            )
        }
    }
}
