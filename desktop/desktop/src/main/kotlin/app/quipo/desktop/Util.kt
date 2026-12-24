package app.quipo.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import app.quipo.core.Merger
import app.quipo.core.TaskFields
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// ---------------- 任务字段 ----------------

fun isDone(task: Merger.Entity): Boolean = TaskFields.flag(task.data["done"])

fun isImportant(task: Merger.Entity): Boolean = TaskFields.flag(task.data["important"])

fun isUrgent(task: Merger.Entity): Boolean = TaskFields.flag(task.data["urgent"])

fun quadrantIndex(task: Merger.Entity): Int = when {
    isImportant(task) && isUrgent(task) -> 0
    isImportant(task) -> 1
    isUrgent(task) -> 2
    else -> 3
}

fun quadrantRole(task: Merger.Entity, light: Boolean = isLightTheme): QuadrantRole =
    QuadrantTokens.byIndex(quadrantIndex(task), light)

fun quadrantColor(task: Merger.Entity): Color = quadrantRole(task).accent

fun quadrantLabel(task: Merger.Entity): String = QuadrantNames.all[quadrantIndex(task)]

fun listLabel(task: Merger.Entity): String =
    task.data["listName"]?.toString()?.ifBlank { "收件箱" } ?: "收件箱"

/** 日程颜色 = 它所属清单的颜色；没有清单（收件箱）用基础色。 */
fun listColor(task: Merger.Entity, lists: Map<String, Merger.Entity>, base: Color): Color {
    val uuid = task.data["listUuid"] as? String ?: return base
    val index = (lists[uuid]?.data?.get("color") as? Number)?.toInt() ?: return base
    return Palette.color(index)
}

/**
 * 列表行副标题：只显示清单。
 *
 * 兼容字段 `pomodoroDone` 仍随同步写入任务，但**不再作为任何计数展示来源**
 * （F04 设计 §5：累计专注一律按 taskUuid 聚合贡献）。
 */
fun meta(task: Merger.Entity): String {
    return listLabel(task)
}

/** 任务 → 番茄数：按贡献原值聚合（不裁剪 count；只用贡献，不读兼容字段）。 */
fun taskPomodoroCounts(
    contributions: List<app.quipo.core.PomodoroContribution>
): Map<String, Int> = contributions
    .filter { it.taskUuid != null }
    .groupBy { it.taskUuid!! }
    .mapValues { (_, rows) -> rows.sumOf { it.count } }

fun dueDate(task: Merger.Entity): LocalDate? {
    val due = (task.data["dueAt"] as? Number)?.toLong() ?: return null
    return Instant.ofEpochMilli(due).atZone(ZoneId.systemDefault()).toLocalDate()
}

fun dueInstant(task: Merger.Entity): Instant? =
    (task.data["dueAt"] as? Number)?.toLong()?.let { Instant.ofEpochMilli(it) }

private val hm = DateTimeFormatter.ofPattern("HH:mm")
private val md = DateTimeFormatter.ofPattern("MM-dd")
private val weekdayNames = mapOf(
    DayOfWeek.MONDAY to "周一",
    DayOfWeek.TUESDAY to "周二",
    DayOfWeek.WEDNESDAY to "周三",
    DayOfWeek.THURSDAY to "周四",
    DayOfWeek.FRIDAY to "周五",
    DayOfWeek.SATURDAY to "周六",
    DayOfWeek.SUNDAY to "周日"
)

/**
 * 日期文案统一接收 App 的 `today`（默认本地今天保持旧调用兼容）：
 * 跨零点后由根组合传入新 today 触发重算，避免在子组合里偷偷 `LocalDate.now()` 而保持旧日期。
 */
fun dateLabel(today: LocalDate = LocalDate.now()): String =
    "${today.monthValue}月${today.dayOfMonth}日 ${weekdayNames[today.dayOfWeek]}"

fun weekRangeLabel(today: LocalDate = LocalDate.now()): String {
    val monday = today.minusDays(today.dayOfWeek.value.toLong() - 1)
    val sunday = monday.plusDays(6)
    return "${monday.monthValue}月${monday.dayOfMonth}日 - ${sunday.monthValue}月${sunday.dayOfMonth}日"
}

fun dayLabel(day: LocalDate): String = weekdayNames[day.dayOfWeek] ?: ""

fun dueLabel(task: Merger.Entity, today: LocalDate = LocalDate.now()): String {
    val due = (task.data["dueAt"] as? Number)?.toLong() ?: return "—"
    val time = Instant.ofEpochMilli(due).atZone(ZoneId.systemDefault())
    return when {
        time.toLocalDate() == today -> time.format(hm)
        time.toLocalDate() == today.plusDays(1) -> "明天"
        time.toLocalDate() == today.minusDays(1) -> "昨天"
        else -> time.format(md)
    }
}

fun dueTimeLabel(task: Merger.Entity): String? {
    val due = (task.data["dueAt"] as? Number)?.toLong() ?: return null
    return Instant.ofEpochMilli(due).atZone(ZoneId.systemDefault()).format(hm)
}

private val ymdHm = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

fun dueFullLabel(task: Merger.Entity, today: LocalDate = LocalDate.now()): String {
    val due = (task.data["dueAt"] as? Number)?.toLong() ?: return "没有时间"
    val time = Instant.ofEpochMilli(due).atZone(ZoneId.systemDefault())
    return "${time.format(ymdHm)} · ${dueLabel(task, today)}"
}

/** 详情页的完整起止时间：有结束时间且晚于开始时显示区间，否则回退到 due 文案。 */
fun scheduleFullLabel(task: Merger.Entity, today: LocalDate = LocalDate.now()): String {
    val start = (task.data["startAt"] as? Number)?.toLong()
        ?: (task.data["dueAt"] as? Number)?.toLong()
        ?: return "没有时间"
    val end = (task.data["endAt"] as? Number)?.toLong()
    if (end == null || end <= start) return dueFullLabel(task, today)
    val zone = ZoneId.systemDefault()
    val startTime = Instant.ofEpochMilli(start).atZone(zone)
    val endTime = Instant.ofEpochMilli(end).atZone(zone)
    return if (startTime.toLocalDate() == endTime.toLocalDate()) {
        "${startTime.format(ymdHm)} – ${endTime.format(hm)}"
    } else {
        "${startTime.format(ymdHm)} – ${endTime.format(ymdHm)}"
    }
}

fun colorIndex(base: Color): Int =
    (0 until Palette.size).firstOrNull { Palette.color(it) == base } ?: 0

fun formatSeconds(total: Int): String = "%02d:%02d".format(total / 60, total % 60)

// ---------------- 键盘焦点：正在编辑文本时，全局快捷键让路 ----------------

object TextInputFocus {
    var count by mutableStateOf(0)
    val active: Boolean get() = count > 0
}

/** 任意可交互 Compose 控件（按钮/菜单项/开关等）持有焦点时，AWT 单键快捷键让路。 */
object InteractiveFocus {
    var count by mutableStateOf(0)
    /** 主窗口根 focusGroup 的 hasFocus：任一子孙控件有焦点即为 true。 */
    var rootHasFocus by mutableStateOf(false)
    val active: Boolean get() = count > 0 || rootHasFocus

    fun resetCount() {
        count = 0
    }
}

/** 搜索框焦点：Esc 先清空查询，再失焦；不要被全局 Esc 抢先关掉右栏。 */
object SearchFocus {
    var active by mutableStateOf(false)
}

/**
 * 编辑器的关闭前确认入口。
 *
 * 全局 AWT Esc 比 Compose 先收到按键；编辑器有未保存改动时不能直接关右栏，
 * 由编辑器把「请求关闭（含脏确认）」注册到这里。
 */
object EditorCloseRequest {
    var handler: (() -> Unit)? = null
}

/** 全局修饰键状态：鼠标点选时判断 Ctrl/Shift（桌面端 PointerEvent 的 keyboardModifiers 不可靠）。 */
object ModifierKeys {
    var ctrl: Boolean = false
    var shift: Boolean = false
}

/** 给 BasicTextField 挂上：有任意文本输入框聚焦时 TextInputFocus.active 为 true。 */
@Composable
fun Modifier.trackTextInputFocus(): Modifier {
    val focused = remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose { if (focused.value) TextInputFocus.count-- }
    }
    return onFocusChanged { state ->
        if (state.isFocused != focused.value) {
            TextInputFocus.count += if (state.isFocused) 1 else -1
            focused.value = state.isFocused
        }
    }
}

/** 给按钮/菜单项/开关等可聚焦控件挂上：有焦点时 InteractiveFocus.active 为 true。 */
@Composable
fun Modifier.trackInteractiveFocus(): Modifier {
    val focused = remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose {
            if (focused.value) {
                InteractiveFocus.count = (InteractiveFocus.count - 1).coerceAtLeast(0)
            }
        }
    }
    return onFocusChanged { state ->
        if (state.isFocused != focused.value) {
            InteractiveFocus.count = if (state.isFocused) {
                InteractiveFocus.count + 1
            } else {
                (InteractiveFocus.count - 1).coerceAtLeast(0)
            }
            focused.value = state.isFocused
        }
    }
}

// ---------------- 范围过滤 ----------------

/** 今天的手动拉进 / 持久移出集合（本地表，由 App 状态持有者提供，不再用全局可变单例）。 */
data class MyDayMarks(
    val promoted: Set<String> = emptySet(),
    val dismissed: Set<String> = emptySet()
)

/**
 * 「我的一天」成员规则（对齐 Android MyDay.belongs）：
 * 今天到期 ∪ 逾期未完成 ∪ 今天完成 ∪ 手动拉进的，再减去被移出的。
 * 手动拉进优先于移出标记。
 */
fun myDayBelongs(
    task: Merger.Entity,
    today: LocalDate,
    promotedIds: Set<String>,
    dismissedIds: Set<String>
): Boolean = app.quipo.core.MyDayRule.belongs(task, today, promotedIds, dismissedIds)

fun filterByScope(
    tasks: List<Merger.Entity>,
    scope: Scope,
    marks: MyDayMarks = MyDayMarks(),
    today: LocalDate = LocalDate.now()
): List<Merger.Entity> {
    return when (scope) {
        // 我的一天 = 今天到期 ∪ 逾期未完成 ∪ 今天完成 ∪ 手动拉进 − 已移出
        Scope.MyDay -> tasks.filter {
            myDayBelongs(it, today, marks.promoted, marks.dismissed)
        }
        Scope.Inbox -> tasks.filter { !isDone(it) && dueDate(it) == null }
        Scope.All -> tasks
        Scope.Pending -> tasks.filter { !isDone(it) }
        Scope.Done -> tasks.filter { isDone(it) }
        Scope.Past7 -> tasks.filter { task ->
            dueDate(task)?.let { it.isBefore(today) && !it.isBefore(today.minusDays(7)) } == true
        }
        Scope.Next7 -> tasks.filter { task ->
            dueDate(task)?.let { !it.isBefore(today) && it.isBefore(today.plusDays(7)) } == true
        }
        is Scope.ListScope -> tasks.filter { it.data["listUuid"] == scope.id }
    }
}

fun completionDay(task: Merger.Entity): LocalDate? {
    val doneAt = (task.data["doneAt"] as? Number)?.toLong() ?: return null
    return Instant.ofEpochMilli(doneAt).atZone(ZoneId.systemDefault()).toLocalDate()
}

/**
 * 搜索匹配：空白分词，多关键词 AND（与 Android TaskSearch 一致）。
 * 空查询不过滤；标题和备注都参与。
 */
fun matchesQuery(task: Merger.Entity, query: String): Boolean {
    val terms = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (terms.isEmpty()) return true
    val haystack = buildString {
        append(task.data["title"]?.toString() ?: "")
        append('\n')
        append(task.data["notes"]?.toString() ?: "")
    }
    return terms.all { haystack.contains(it, ignoreCase = true) }
}

fun scopeTitle(scope: Scope, lists: List<Merger.Entity>): String = when (scope) {
    Scope.MyDay -> "我的一天"
    Scope.Inbox -> "收件箱"
    Scope.All -> "全部"
    Scope.Pending -> "未完成"
    Scope.Done -> "已完成"
    Scope.Past7 -> "过去七天"
    Scope.Next7 -> "未来七天"
    is Scope.ListScope -> lists.firstOrNull { it.id == scope.id }?.data?.get("name")?.toString() ?: "清单"
}

fun scopeSubtitle(scope: Scope, tasks: List<Merger.Entity>, today: LocalDate = LocalDate.now()): String = when (scope) {
    Scope.MyDay -> dateLabel(today)
    Scope.Inbox -> "未固定的日程 · ${tasks.size} 项"
    Scope.All -> "全部 ${tasks.size} 项"
    Scope.Pending -> "还剩 ${tasks.size} 项"
    Scope.Done -> "已完成 ${tasks.size} 项"
    Scope.Past7 -> "最近七天做完和没做完的"
    Scope.Next7 -> "接下来七天的安排"
    is Scope.ListScope -> "清单 · ${tasks.size} 项"
}


/** 清单 id → 颜色（用于卡片视效表达清单归属）。 */
val LocalListColors = androidx.compose.runtime.compositionLocalOf<Map<String, Color>> { emptyMap() }
