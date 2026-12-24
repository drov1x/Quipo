package app.quipo.desktop

import androidx.compose.ui.graphics.Color
import app.quipo.core.Merger
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

// ---------------------------------------------------------------------------
// U05 备忘/习惯的纯逻辑：布局权重、瀑布流列数、空态可见性、分段环、
// 批量选择、卡片时间/纸色、编辑 dirty。全部不依赖 Compose UI，可单测。
// ---------------------------------------------------------------------------

/** 右栏布局模式：没有编辑器 / 编辑习惯 / 编辑备忘。 */
enum class MemoLayoutMode { Normal, HabitEditor, MemoEditor }

/** 三列最终权重；只在模式切换时离散变化，不再做连续动画。 */
data class MemoColumnWeights(
    val habits: Float,
    val memos: Float,
    val editor: Float
)

/**
 * 方案 A：最终宽度固定。
 *
 * 常态 .382/.618/0；习惯编辑 .382/0/.618；备忘编辑 0/.382/.618。
 * 编辑器只在自身 0.618 列内滑入，列表从第一帧就是最终宽度，不会被逐帧挤压。
 */
fun memoColumnWeights(mode: MemoLayoutMode): MemoColumnWeights = when (mode) {
    MemoLayoutMode.Normal -> MemoColumnWeights(habits = 0.382f, memos = 0.618f, editor = 0f)
    MemoLayoutMode.HabitEditor -> MemoColumnWeights(habits = 0.382f, memos = 0f, editor = 0.618f)
    MemoLayoutMode.MemoEditor -> MemoColumnWeights(habits = 0f, memos = 0.382f, editor = 0.618f)
}

/**
 * 备忘瀑布流列数。
 *
 * 用**当前模式的最终宽度**计算（[memoPanelWidthFor]），不是动画中间帧：
 * 编辑器开合会按新模式宽度一次性重排列数（无 weight 动画、无逐帧挤压）。
 * 口径与 `StaggeredGridCells.Adaptive` 一致：(宽 + 间距) / (最小卡宽 + 间距)。
 */
fun memoGridColumns(
    availableWidthDp: Float,
    minCardWidthDp: Float = 150f,
    spacingDp: Float = 10f
): Int {
    if (availableWidthDp <= 0f) return 1
    return ((availableWidthDp + spacingDp) / (minCardWidthDp + spacingDp))
        .toInt()
        .coerceAtLeast(1)
}

/**
 * 当前模式下备忘列的最终宽度（不是动画中间值）。
 *
 * [memosWeight] 是该模式的最终权重：常态 .618、编辑备忘/习惯时 .382。
 * [calendarWidthDp] 是左侧周历列，[horizontalPaddingDp] 是备忘列左右内边距合计。
 */
fun memoPanelWidthFor(
    totalWidthDp: Float,
    memosWeight: Float,
    calendarWidthDp: Float = 124f,
    horizontalPaddingDp: Float = 36f
): Float = ((totalWidthDp - calendarWidthDp) * memosWeight - horizontalPaddingDp).coerceAtLeast(0f)

/** 给定列数后每张卡的实际宽度（用于锁定「不得低于最小可读宽度」）。 */
fun memoCardWidth(
    panelWidthDp: Float,
    columns: Int,
    spacingDp: Float = 10f
): Float {
    if (columns <= 0) return 0f
    return ((panelWidthDp - spacingDp * (columns - 1)) / columns).coerceAtLeast(0f)
}

/** 习惯列宽低于阈值时不画空态提示，避免每字一行。 */
fun habitEmptyHintVisible(panelWidthDp: Float): Boolean = panelWidthDp >= 96f

/**
 * 周历分段环：按**应做列表位置**返回每一段是否完成。
 *
 * 与 Android B4 的 `habitRingSegments` 同口径：应做 [A,B,C] 只完成 C，
 * 结果是 [false,false,true]，颜色画在第三段，而不是把 C 画到第一段。
 */
fun habitRingSegments(dueHabitIds: List<String>, doneHabitIds: Set<String>): List<Boolean> =
    dueHabitIds.map { it in doneHabitIds }

/** 批量完成按钮：全完成才「全部取消」，混合选择只能「全部完成」。 */
fun habitBatchToggleLabel(allDone: Boolean): String = if (allDone) "全部取消" else "全部完成"

/** 切换日期必须清空批量选择，禁止把 A 日的选择作用到 B 日。 */
fun clearHabitSelectionOnDateChange(
    oldEpochDay: Long,
    newEpochDay: Long,
    picked: Set<String>
): Set<String> = if (oldEpochDay == newEpochDay) picked else emptySet()

/**
 * 提示条的撤销目标。
 *
 * 删除类操作走全局撤销栈；停用/启用不写全局撤销栈，必须显式恢复该习惯的原归档值，
 * 否则「撤销」会回滚上一条无关操作。
 */
sealed interface MemoNoticeUndo {
    data object None : MemoNoticeUndo
    data object Global : MemoNoticeUndo
    data class Archive(val habitId: String, val archivedBefore: Boolean) : MemoNoticeUndo
}

data class MemoNotice(val message: String, val undo: MemoNoticeUndo = MemoNoticeUndo.None)

/**
 * 执行提示条的撤销，返回是否真的做了动作。
 *
 * [globalUndo] 只允许删除类提示使用；[setArchived] 是幂等的显式目标值写入，
 * 不读取也不修改全局撤销栈。
 */
fun applyMemoNoticeUndo(
    notice: MemoNotice,
    globalUndo: () -> Unit,
    setArchived: (String, Boolean) -> Unit
): Boolean = when (val undo = notice.undo) {
    MemoNoticeUndo.None -> false
    MemoNoticeUndo.Global -> {
        globalUndo()
        true
    }
    is MemoNoticeUndo.Archive -> {
        setArchived(undo.habitId, undo.archivedBefore)
        true
    }
}

// ---------------- 备忘卡 ----------------

/** 备忘卡底部时间：有提醒显示提醒时间，否则显示 updatedAt（与列表排序同字段）。 */
data class MemoCardTime(val millis: Long, val isReminder: Boolean)

fun memoCardTime(remindAt: Long?, updatedAt: Long): MemoCardTime =
    if (remindAt != null) MemoCardTime(remindAt, isReminder = true)
    else MemoCardTime(updatedAt, isReminder = false)

/**
 * 备忘纸色与前景。浅色暖米白纸、深色暖黑纸；前景为实色而不是低 alpha，
 * 保证 10–12sp 辅助文字也有 ≥4.5:1 对比度（Q8：深色保留品牌光、浅色用阴影）。
 */
data class MemoPaperPalette(
    val paper: Color,
    val title: Color,
    val body: Color,
    val meta: Color
)

fun memoPaperPalette(light: Boolean): MemoPaperPalette = if (light) {
    MemoPaperPalette(
        paper = Color(0xFFF3EDE1),
        title = Color(0xFF2A2622),
        body = Color(0xFF4A443C),
        meta = Color(0xFF6B6257)
    )
} else {
    MemoPaperPalette(
        paper = Color(0xFF26231F),
        title = Color(0xFFF2ECE2),
        body = Color(0xFFD8D0C4),
        meta = Color(0xFFBEB4A6)
    )
}

// ---------------- 编辑 dirty ----------------

/** 备忘编辑的快照：正文、标题、提醒开关与日期/时间文本。 */
data class MemoDraft(
    val text: String = "",
    val title: String = "",
    val remindOn: Boolean = false,
    val dateText: String = "",
    val timeText: String = ""
)

/**
 * 备忘 dirty：标题、正文、提醒开关、提醒日期/时间全部字段。
 *
 * 标题按保存口径 trim；提醒关闭时不比较日期/时间（保存也不会写）。
 */
fun memoEditDirty(initial: MemoDraft, current: MemoDraft): Boolean =
    initial.text != current.text ||
        initial.title.trim() != current.title.trim() ||
        initial.remindOn != current.remindOn ||
        (current.remindOn && (
            initial.dateText.trim() != current.dateText.trim() ||
                initial.timeText.trim() != current.timeText.trim()
            ))

/** 新备忘提醒默认 +1h（对齐 Android）。 */
fun defaultMemoReminder(now: LocalDateTime): LocalDateTime = now.plusHours(1)

private val memoDateFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
private val memoTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** 默认提醒的日期/时间文本。 */
fun defaultMemoReminderFields(now: LocalDateTime): Pair<String, String> {
    val at = defaultMemoReminder(now)
    return at.format(memoDateFormatter) to at.format(memoTimeFormatter)
}

/** 习惯编辑的快照：保存会写入的全部字段。 */
data class HabitDraft(
    val name: String = "",
    val colorIndex: Int = 0,
    val remindOn: Boolean = false,
    val remindText: String = "08:00",
    val repeatType: Int = 0,
    val weekdays: Int = 0b1111111,
    val intervalDays: Int = 2,
    val note: String = ""
)

fun habitDraftOf(habit: Merger.Entity?): HabitDraft = if (habit == null) {
    HabitDraft()
} else {
    val remindMinute = habitRemindMinute(habit)
    HabitDraft(
        name = habitName(habit),
        colorIndex = habitColorIndex(habit),
        remindOn = remindMinute != null,
        remindText = remindMinute?.let { formatMinuteOfDay(it) } ?: "08:00",
        repeatType = habitRepeatType(habit),
        weekdays = habitWeekdays(habit),
        intervalDays = habitIntervalDays(habit),
        note = habitNoteText(habit)
    )
}

/**
 * 习惯 dirty：名称、备注（trim 后）、颜色、提醒开关/时间、重复方式、周几、间隔。
 * 与保存口径一致：名称/备注 trim 后比较。
 */
fun habitEditDirty(initial: HabitDraft, current: HabitDraft): Boolean =
    initial.name.trim() != current.name.trim() ||
        initial.colorIndex != current.colorIndex ||
        initial.remindOn != current.remindOn ||
        (current.remindOn && initial.remindText.trim() != current.remindText.trim()) ||
        initial.repeatType != current.repeatType ||
        initial.weekdays != current.weekdays ||
        initial.intervalDays != current.intervalDays ||
        initial.note.trim() != current.note.trim()
