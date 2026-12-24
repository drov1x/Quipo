package app.quipo.desktop

import app.quipo.core.Merger
import app.quipo.core.RepeatRule
import app.quipo.core.TaskRepeatDraft
import app.quipo.core.TaskRepeatRules
import app.quipo.core.repeatDraft
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * 任务右键“改期”的固定选项。
 *
 * D1 起每个任务都必须有日期，不存在“清除日期”。第三项文案用“一周后”明确是滚动 7 天
 * （today + 7），不写成易被理解为自然下一周的“下周”。
 */
data class TaskRescheduleChoice(val label: String, val daysAhead: Long)

val taskRescheduleChoices: List<TaskRescheduleChoice> = listOf(
    TaskRescheduleChoice("今天", 0),
    TaskRescheduleChoice("明天", 1),
    TaskRescheduleChoice("一周后", 7),
)

data class ShiftedTaskSchedule(
    val dueAt: Long,
    val startAt: Long?,
    val endAt: Long?
)

/**
 * 右键改期只移动日期：due/start/end 各自保持本地钟面时刻，按同一自然日差平移。
 * 用 `ZonedDateTime.plusDays` 而不是固定加 24h，跨夏令时不会把 09:00 变成 10:00。
 * `dueAt` 缺失属于异常旧数据，返回 null 由调用方提示，不生成无日期任务。
 */
fun shiftedTaskSchedule(
    dueAt: Long?,
    startAt: Long?,
    endAt: Long?,
    targetDay: LocalDate,
    zone: ZoneId
): ShiftedTaskSchedule? {
    val due = dueAt ?: return null
    val oldDue = Instant.ofEpochMilli(due).atZone(zone)
    val days = ChronoUnit.DAYS.between(oldDue.toLocalDate(), targetDay)
    fun shift(timestamp: Long?): Long? = timestamp?.let {
        Instant.ofEpochMilli(it).atZone(zone).plusDays(days).toInstant().toEpochMilli()
    }
    return ShiftedTaskSchedule(
        dueAt = oldDue.plusDays(days).toInstant().toEpochMilli(),
        startAt = shift(startAt),
        endAt = shift(endAt)
    )
}

/**
 * 右键“复制”的计划（桌面自有语义，Android 没有对应任务复制）：
 * - 标题加“（副本）”；
 * - 普通任务 / 已停止的重复任务：原样复制成一条一次性任务（沿用旧行为）；
 * - 仍在重复的任务：保留重复规则，但副本锚定到 >= 今天的下一期，避免 `createTask`
 *   对过去的锚点补齐出大量历史积压；原截止日早于该期时（规则实际已结束）退化为一次性副本
 *   并在 [repeatDroppedReason] 说明，由 UI 用 toast 告知用户，不静默丢规则；
 * - 无 `dueAt` 的异常旧数据不伪造日期：`dueAt=null` 交给 `createTask` 的 D1 校验报错，
 *   调用方捕获后提示失败。
 *
 * 子任务、`durationMinutes`、`pomodoroPlanned/Done` 不在本计划中：`createTask` 不接收它们，
 * 克隆需扩展 Store 创建 API，本轮明确按“未复制项”处理，不伪称完整深拷贝。
 */
data class TaskDuplicatePlan(
    val title: String,
    val dueAt: Long?,
    val startAt: Long?,
    val endAt: Long?,
    val repeat: TaskRepeatDraft?,
    /** 非 null 表示原重复已结束、副本退化为一次性任务的原因。 */
    val repeatDroppedReason: String? = null,
)

fun planTaskDuplicate(source: Merger.Entity, today: LocalDate, zone: ZoneId): TaskDuplicatePlan {
    val title = (source.data["title"]?.toString() ?: "未命名") + "（副本）"
    val dueAt = (source.data["dueAt"] as? Number)?.toLong()
    val startAt = (source.data["startAt"] as? Number)?.toLong()
    val endAt = (source.data["endAt"] as? Number)?.toLong()
    val draft = source.repeatDraft()
    if (draft.mode != RepeatRule.MODE_WEEKLY && draft.mode != RepeatRule.MODE_INTERVAL) {
        return TaskDuplicatePlan(title, dueAt, startAt, endAt, repeat = null)
    }
    if (dueAt == null) {
        return TaskDuplicatePlan(title, null, startAt, endAt, repeat = draft)
    }
    val sourceDay = Instant.ofEpochMilli(dueAt).atZone(zone).toLocalDate()
    val anchorDay = if (!sourceDay.isBefore(today)) sourceDay else nextRepeatDayForDuplicate(draft, today)
    if (anchorDay == null) {
        return TaskDuplicatePlan(title, dueAt, startAt, endAt, repeat = null, repeatDroppedReason = "原重复已结束")
    }
    val end = draft.endEpochDay
    if (end != null && end < anchorDay.toEpochDay()) {
        return TaskDuplicatePlan(title, dueAt, startAt, endAt, repeat = null, repeatDroppedReason = "原重复已结束")
    }
    val shifted = if (anchorDay == sourceDay) null
    else shiftedTaskSchedule(dueAt, startAt, endAt, anchorDay, zone)
    return TaskDuplicatePlan(
        title = title,
        dueAt = shifted?.dueAt ?: dueAt,
        startAt = shifted?.startAt ?: startAt,
        endAt = shifted?.endAt ?: endAt,
        repeat = draft,
    )
}

/**
 * 复制重复任务时副本的锚点：不早于 [today] 的第一期。
 * - INTERVAL：以今天为新锚点（后续按间隔从今天推）；
 * - WEEKLY：今天起最近一个命中的星期几（最多看 7 天）。
 */
internal fun nextRepeatDayForDuplicate(draft: TaskRepeatDraft, today: LocalDate): LocalDate? = when (draft.mode) {
    RepeatRule.MODE_INTERVAL -> today
    RepeatRule.MODE_WEEKLY -> {
        if (draft.weekdays !in 1..RepeatRule.ALL_WEEKDAYS) {
            null
        } else {
            (0L..6L).map { today.plusDays(it) }
                .firstOrNull { TaskRepeatRules.matchesWeekday(draft.weekdays, it.toEpochDay()) }
        }
    }
    else -> null
}

/**
 * 右键动作**执行后**，原卡是否仍在当前实际视图里：决定焦点回原卡还是投稳定容器。
 *
 * 不再用“MyDay/日期范围一律可能离开”的替身规则，而是拿动作后从 Store 重新读取的实体，
 * 复用生产过滤器判断真实成员：
 * - 中栏：`filterByScope`（含 MyDay 的今天到期/逾期未完成/今天完成/手动拉进−移出规则，
 *   Pending/Done 的完成态，Past7/Next7 的日程区间，清单归属等）；
 * - 看板：`quadrantBoardTasks`（全部未完成任务；重复任务完成一期后若仍有 PENDING，任务行镜像
 *   done=0，卡仍在看板）。
 *
 * 调用方负责传入动作后最新的实体（被删除/不存在时传 null）与最新的 MyDay 标记。
 * 动作失败/无变化但任务仍在视图时返回 true → 调用方回原卡，不提前把焦点送容器。
 */
fun taskCardStillVisibleAfterAction(
    after: Merger.Entity?,
    fromBoard: Boolean,
    scope: Scope,
    marks: MyDayMarks,
    today: LocalDate
): Boolean {
    if (after == null) return false
    return if (fromBoard) {
        quadrantBoardTasks(listOf(after), emptySet()).any { it.id == after.id }
    } else {
        filterByScope(listOf(after), scope, marks, today).any { it.id == after.id }
    }
}

/**
 * 右键“完成/取消完成”后的选择态收口：
 * 只有动作真的成功改写了状态（[changed]）才按既有规则收口（看板 afterTaskCompleted / 中栏 cleared）；
 * 失败或无需改变（Store 返回 changed=false）时原样保留选择，不在动作前先清。
 */
fun selectionAfterMenuToggle(
    current: SelectionUiState,
    id: String,
    fromBoard: Boolean,
    changed: Boolean
): SelectionUiState = when {
    !changed -> current
    fromBoard -> current.afterTaskCompleted(id)
    else -> current.cleared()
}

/**
 * 右键“改清单”后的选择态：只有**实际写入且卡片已不在当前视图**才移除该右键项；
 * 移到别的清单但仍在 All/MyDay/看板可见时保留选择；无变化/失败也不动选择。
 */
fun selectionAfterMenuMoveList(
    current: SelectionUiState,
    id: String,
    moved: Boolean,
    stillVisible: Boolean
): SelectionUiState = if (moved && !stillVisible) current.afterTaskMovedOut(id) else current
