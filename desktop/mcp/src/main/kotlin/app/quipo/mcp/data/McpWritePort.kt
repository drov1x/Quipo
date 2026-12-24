package app.quipo.mcp.data

import app.quipo.core.Merger
import app.quipo.core.RepeatBacklogAction
import app.quipo.core.RepeatRule
import app.quipo.core.TimetableSettings

/**
 * 桌面主进程实现的写入端口（P1）。
 *
 * 与只读的 [McpDataPort] 分开：桌面适配器在这里把领域参数映射到
 * [app.quipo.core.Store] 的公共写方法（必要时使用锁内 patch API），
 * 因此本接口不暴露 SQL、HLC、SyncOp 或任何同步协议细节。
 *
 * 约定：
 * - 所有方法在返回前都已回查并返回**最新**实体；实体不存在（或已删除）返回 null。
 * - patch 只修改真正提供且值有变化的字段；未提供的字段必须保持原值。
 * - 本端口不负责权限、限流、审计和同步提示；这些由 MCP 宿主/工具层处理。
 * - 返回值只含白名单数据，不得含 token、地址、设备名或原始异常。
 */
interface McpWritePort {

    // ------------------------------------------------------------------
    // 任务
    // ------------------------------------------------------------------

    /**
     * 创建任务并返回 id + 回查后的实体。
     *
     * 桌面映射：`Store.createTask(title, dueAt, important, urgent, listName,
     * notes, listUuid, reminderMinutes, startAt, endAt)`，随后 `Store.entity("task", id)`。
     * [TaskCreateInput.listUuid] 与 [TaskCreateInput.listName] 必须同时正确：
     * 收件箱为 (null, "收件箱")，否则由工具根据 listId 查清单得出，**不接受调用方传 listName**。
     */
    fun createTask(input: TaskCreateInput): TaskCreateResult

    /**
     * 只修改 patch 中提供的任务字段。
     *
     * 桌面映射：`:core` 的锁内 `Store.updateTaskFields(id, TaskFieldPatch, undoLabel)`，
     * 把 [TaskPatch] 逐字段翻译成 `app.quipo.core.FieldPatch`（Unchanged→Absent，
     * Set→Present）。它已在同一把 Store 锁内完成读-改-写、HLC、op 日志、撤销与 undismiss。
     * 任务不存在或已删除返回 null。
     */
    fun updateTask(id: String, patch: TaskPatch, undoLabel: String): TaskUpdateOutcome?

    /**
     * 幂等地把任务设为完成/未完成。
     *
     * 桌面映射：`:core` 的锁内 `Store.setTaskDone(id, done, undoLabel, backlogAction)`；它内部比较当前
     * `done`，已满足则不写 op、不 pushUndo（changed=false）。任务不存在返回 null。
     *
     * [backlogAction] 只对 `done=true` 的重复任务有意义：`KEEP` 只完成当前期；`SKIP` 完成当前期并把其余
     * 逾期 PENDING 标 SKIPPED。`done=false` 时忽略（适配器统一传 KEEP）。工具层负责积压决策错误。
     */
    fun setTaskDone(
        id: String,
        done: Boolean,
        undoLabel: String,
        backlogAction: RepeatBacklogAction? = null
    ): TaskDoneOutcome?

    /**
     * 停止重复（ToA §2.5 / §4）：清重复规则、保留最早 PENDING 为普通任务、其余所有 PENDING 标 SKIPPED，
     * 历史 occurrence 保留。
     *
     * 桌面映射：`:core` 的锁内 `Store.stopRepeat(id, undoLabel)`。任务不存在或已删除返回 null；
     * 非重复/已停止任务由适配器包装成 [TaskRepeatStopOutcome.alreadyStopped] = true（`skippedBacklog=0`，不改库）。
     */
    fun stopRepeat(id: String, undoLabel: String): TaskRepeatStopOutcome?

    /**
     * 幂等地把任务移入清单（[listUuid] 为 null 表示收件箱）。
     *
     * 桌面映射：`:core` 的锁内 `Store.moveTaskToSingleList(id, listUuid, listName, undoLabel)`；
     * 已在该清单则不写 op、不 pushUndo（changed=false）。任务不存在返回 null。
     */
    fun moveTaskToList(id: String, listUuid: String?, listName: String, undoLabel: String): TaskMoveOutcome?

    // ------------------------------------------------------------------
    // 清单
    // ------------------------------------------------------------------

    /**
     * 创建清单；同名清单已存在时归并到已有清单（不重复创建）。
     *
     * 桌面映射：`Store.createList(name, colorIndex, note)`；它本身已按 trim 后的名称归并。
     * 适配器在锁内先按名称查 `Store.lists()` 判断 [ListCreateOutcome.created]，
     * 再用 `Store.entity("list", id)` 回查实体。清单是同步实体（scope=tasks）。
     */
    fun createList(name: String, colorIndex: Int?, note: String): ListCreateOutcome

    /**
     * 只修改提供的清单字段；名称 trim 后非空且不能与其它未删除清单重名（不自动合并）。
     *
     * 桌面映射：`:core` 的锁内 `Store.updateListFields(id, ListFieldPatch)`，把
     * [ListPatch] 逐字段翻译成 `app.quipo.core.FieldPatch`。清单不存在返回
     * [ListUpdateStatus.NOT_FOUND]，重名返回 [ListUpdateStatus.NAME_CONFLICT]。
     */
    fun updateList(id: String, patch: ListPatch): ListUpdateOutcome

    // ------------------------------------------------------------------
    // 备忘
    // ------------------------------------------------------------------

    /**
     * 创建备忘并回查实体。
     *
     * 桌面映射：`Store.createMemo(text, remindAt)`，随后 `Store.entity("memo", id)`。
     */
    fun createMemo(input: MemoCreateInput): MemoCreateResult

    /**
     * 只修改提供字段的备忘；[MemoPatch.remindAt] 显式 Set(null) 表示清除提醒。
     *
     * 桌面映射：`:core` 的锁内 `Store.updateMemoFields(id, MemoFieldPatch)`，把
     * [MemoPatch] 翻译成 `app.quipo.core.FieldPatch`。备忘不存在返回 null。
     */
    fun updateMemo(id: String, patch: MemoPatch): MemoUpdateOutcome?

    // ------------------------------------------------------------------
    // 习惯打卡
    // ------------------------------------------------------------------

    /**
     * 幂等地设置某天打卡状态；返回**最终**状态（habit_log 是整行 LWW，另一端并发可能覆盖）。
     *
     * 桌面映射：`:core` 的锁内 `Store.setHabitDone(habitUuid, epochDay, done)`；它内部比对、
     * 不同才写/删 op。logId 为 `habitUuid@epochDay`，[HabitCheckInOutcome.logId] 在
     * done=false 时为 null（适配器可 `if (result.done) result.habitLogId else null`）。
     * 习惯不存在或已删除返回 null。
     */
    fun setHabitDone(habitUuid: String, epochDay: Long, done: Boolean): HabitCheckInOutcome?

    // ------------------------------------------------------------------
    // 课表 / 课程
    // ------------------------------------------------------------------

    /**
     * 创建一门课程并回查实体。
     *
     * 桌面映射：`Store.createCourse(...)`。课程是同步实体（scope=courses）；参数边界
     * （weekday、节次、周次等）由工具层先校验，端口只负责写入与回查。
     */
    fun createCourse(input: CourseCreateInput): CourseCreateResult

    /**
     * 只修改提供的课程字段；未提供的字段保持不变。
     *
     * 桌面映射：锁内读当前实体后调用 `Store.updateCourse(...)`（整行 LWW）。
     * 课程不存在或已删除返回 null。
     */
    fun updateCourse(id: String, patch: CoursePatch): CourseUpdateOutcome?

    /**
     * 保存课表设置（本机单例，不同步）。
     *
     * 桌面映射：`Store.saveTimetable(settings)`（内部 `upsertLocalOnly`）。
     */
    fun saveTimetable(settings: TimetableSettings)

    /** 新增一条本机历史课表归档，返回归档 id。桌面映射：`Store.addTimetableArchive`。 */
    fun addTimetableArchive(name: String, payload: String, courseCount: Int): Long

    /** 删除一条本机历史课表归档；不存在返回 false。桌面映射：`Store.deleteTimetableArchive`。 */
    fun deleteTimetableArchive(id: Long): Boolean

    /**
     * 「开始新课表」：写一条历史归档，再删除当前全部课程（逐条 course delete op，会同步）。
     *
     * 桌面必须在同一个 Store 锁内完成两步，并返回实际归档 id 与删除数量。
     * 确认弹窗由工具层在调用本方法前完成；拒绝/超时/取消时不得调用本方法。
     */
    fun startNewTimetable(
        archiveName: String,
        payload: String,
        courseCount: Int
    ): TimetableStartNewOutcome

    // ------------------------------------------------------------------
    // 同步动作
    // ------------------------------------------------------------------

    /**
     * 显式触发一轮同步，最多等待 [timeoutMs]。
     *
     * 桌面映射：在 worker 线程调用 `SyncManager.syncNow()`（**不持 Store 锁**），
     * 超时返回 [SyncTriggerStatus.TIMEOUT]；未启用返回 [SyncTriggerStatus.SYNC_DISABLED]；
     * 已在同步返回 [SyncTriggerStatus.SYNC_BUSY]。计数来自同步轮次结果。
     * [SyncTriggerOutcome.message] 必须是可展示的安全摘要，**不得**含地址、设备名、
     * token、密钥、共享目录或原始异常文本。
     */
    fun syncNow(timeoutMs: Long): SyncTriggerOutcome
}

// ---------------------------------------------------------------------------
// 字段更新：区分「未提供」与「显式 null」
// ---------------------------------------------------------------------------

/**
 * 一个可选字段的更新意图。
 *
 * [Set] 的 `value` 允许为 null（仅用于本身可空的字段，如 `dueAt`、`remindAt`）；
 * [Unchanged] 表示调用方没有提供该字段，适配器必须保持原值。
 */
sealed class FieldUpdate<out T> {
    data object Unchanged : FieldUpdate<Nothing>()
    data class Set<T>(val value: T) : FieldUpdate<T>()
}

/** 是否提供了该字段（即使值是 null）。 */
val FieldUpdate<*>.isProvided: Boolean
    get() = this is FieldUpdate.Set

/** 提供时返回其值（可能是 null）；未提供返回 null。需要区分时先看 [isProvided]。 */
fun <T> FieldUpdate<T>.providedValueOrNull(): T? = (this as? FieldUpdate.Set)?.value

// ---------------------------------------------------------------------------
// 任务 DTO
// ---------------------------------------------------------------------------

data class TaskCreateInput(
    val title: String,
    val notes: String = "",
    val dueAt: Long? = null,
    val startAt: Long? = null,
    val endAt: Long? = null,
    val important: Boolean = false,
    val urgent: Boolean = false,
    /** 清单 canonical id；null = 收件箱。 */
    val listUuid: String? = null,
    /** 清单名；收件箱为「收件箱」。由工具根据 listId 得出，不由调用方传入。 */
    val listName: String = "收件箱",
    val reminderMinutes: Int = 10,
    // ---- 重复日程（ToA §2.1 / §4）：全部可选，默认非重复 ----
    /** NONE / WEEKLY / INTERVAL；NONE 时不传其它 repeat 字段。 */
    val repeatMode: String = RepeatRule.MODE_NONE,
    /** 每周重复的星期位图（周一=bit0 … 周日=bit6，1–127）。 */
    val repeatWeekdays: Int = RepeatRule.ALL_WEEKDAYS,
    /** 每隔几天重复（1–90）。 */
    val repeatIntervalDays: Int = RepeatRule.DEFAULT_INTERVAL_DAYS,
    /** 重复结束日期（本地 epochDay，含当天）；null = 不限。 */
    val repeatEndEpochDay: Long? = null,
    /** 新一期开始时是否自动跳过更早的未完成期。 */
    val repeatAutoSkipOverdue: Boolean = false
)

data class TaskCreateResult(
    val id: String,
    val entity: Merger.Entity
)

/**
 * 任务字段 patch。每个字段都是 [FieldUpdate]：
 * [FieldUpdate.Unchanged] 表示不改；`Set(null)` 对可空字段表示显式清空。
 */
data class TaskPatch(
    val title: FieldUpdate<String> = FieldUpdate.Unchanged,
    val notes: FieldUpdate<String> = FieldUpdate.Unchanged,
    val dueAt: FieldUpdate<Long?> = FieldUpdate.Unchanged,
    val startAt: FieldUpdate<Long?> = FieldUpdate.Unchanged,
    val endAt: FieldUpdate<Long?> = FieldUpdate.Unchanged,
    val important: FieldUpdate<Boolean> = FieldUpdate.Unchanged,
    val urgent: FieldUpdate<Boolean> = FieldUpdate.Unchanged,
    val reminderMinutes: FieldUpdate<Int> = FieldUpdate.Unchanged,
    // ---- 重复日程：repeatMode=NONE 只能用于普通任务（重复中必须先 tasks_repeat_stop） ----
    val repeatMode: FieldUpdate<String> = FieldUpdate.Unchanged,
    val repeatWeekdays: FieldUpdate<Int> = FieldUpdate.Unchanged,
    val repeatIntervalDays: FieldUpdate<Int> = FieldUpdate.Unchanged,
    val repeatEndEpochDay: FieldUpdate<Long?> = FieldUpdate.Unchanged,
    val repeatAutoSkipOverdue: FieldUpdate<Boolean> = FieldUpdate.Unchanged
) {
    /** 本 patch 提供了的字段名（稳定的 snake/原字段名）。 */
    val fieldNames: Set<String>
        get() = buildSet {
            if (title.isProvided) add("title")
            if (notes.isProvided) add("notes")
            if (dueAt.isProvided) add("dueAt")
            if (startAt.isProvided) add("startAt")
            if (endAt.isProvided) add("endAt")
            if (important.isProvided) add("important")
            if (urgent.isProvided) add("urgent")
            if (reminderMinutes.isProvided) add("reminderMinutes")
            if (repeatMode.isProvided) add("repeatMode")
            if (repeatWeekdays.isProvided) add("repeatWeekdays")
            if (repeatIntervalDays.isProvided) add("repeatIntervalDays")
            if (repeatEndEpochDay.isProvided) add("repeatEndEpochDay")
            if (repeatAutoSkipOverdue.isProvided) add("repeatAutoSkipOverdue")
        }

    val isEmpty: Boolean get() = fieldNames.isEmpty()
}

data class TaskUpdateOutcome(
    val entity: Merger.Entity,
    val changed: Boolean,
    /** 实际发生变化的字段名（顺序稳定）；changed=false 时为空。 */
    val changedFields: Set<String>
)

data class TaskDoneOutcome(
    val entity: Merger.Entity,
    val done: Boolean,
    val doneAt: Long?,
    val changed: Boolean,
    /** 本次被标 DONE 的 occurrence（普通任务/撤销/无变化时为 null）。 */
    val completedOccurrence: Merger.Entity? = null,
    /** 除刚完成的当前期外，仍 PENDING 且早于今天的条数（KEEP/SKIP 之前统计；普通任务 0）。 */
    val overdueOthers: Int = 0,
    /** 本次因 SKIP 被标 SKIPPED 的条数。 */
    val skippedBacklog: Int = 0,
    /** 操作后剩余 PENDING 总数（普通任务 0）。 */
    val pendingCount: Int = 0,
    /** 操作后最早 PENDING（无则为 null）。 */
    val activeOccurrence: Merger.Entity? = null
)

/** 停止重复的结果；非重复/已停止任务返回 [alreadyStopped] = true 的幂等结果。 */
data class TaskRepeatStopOutcome(
    /** 停止后（或幂等时当前）的任务实体。 */
    val entity: Merger.Entity,
    /** 本次被标 SKIPPED 的 PENDING 数（含今天/未来；不含保留期）。 */
    val skippedBacklog: Int,
    /** 保留为当前活动期的最早 PENDING 的 epochDay；没有 PENDING 时为 null。 */
    val keptOccurrenceEpochDay: Long?,
    /** 调用前任务已经不是重复状态（非重复/已停止）：幂等无写入。 */
    val alreadyStopped: Boolean
)

data class TaskMoveOutcome(
    val entity: Merger.Entity,
    val changed: Boolean
)

// ---------------------------------------------------------------------------
// 清单 DTO
// ---------------------------------------------------------------------------

/**
 * 创建清单的结果。
 *
 * [created] 为 false 表示同名清单已存在、本次复用了 [entity]（[entity] 仍是回查后的最新值）。
 */
data class ListCreateOutcome(
    val entity: Merger.Entity,
    val created: Boolean
)

/** 清单字段 patch；[FieldUpdate.Unchanged] 表示不改。 */
data class ListPatch(
    val name: FieldUpdate<String> = FieldUpdate.Unchanged,
    val note: FieldUpdate<String> = FieldUpdate.Unchanged,
    val colorIndex: FieldUpdate<Int> = FieldUpdate.Unchanged
) {
    val fieldNames: Set<String>
        get() = buildSet {
            if (name.isProvided) add("name")
            if (note.isProvided) add("note")
            if (colorIndex.isProvided) add("colorIndex")
        }

    val isEmpty: Boolean get() = fieldNames.isEmpty()
}

enum class ListUpdateStatus { UPDATED, NOT_FOUND, NAME_CONFLICT }

data class ListUpdateOutcome(
    val status: ListUpdateStatus,
    /** 更新后/当前清单；[ListUpdateStatus.NOT_FOUND] 时为 null。 */
    val entity: Merger.Entity? = null,
    val changed: Boolean = false,
    val changedFields: Set<String> = emptySet()
)

// ---------------------------------------------------------------------------
// 备忘 DTO
// ---------------------------------------------------------------------------

data class MemoCreateInput(
    val text: String,
    val remindAt: Long? = null,
    /** 可选自定义标题；空串 = 由正文派生。 */
    val title: String = ""
)

data class MemoCreateResult(
    val id: String,
    val entity: Merger.Entity
)

/** 备忘 patch；[remindAt] 的 `Set(null)` 表示清除提醒，`Unchanged` 表示不改。 */
data class MemoPatch(
    val text: FieldUpdate<String> = FieldUpdate.Unchanged,
    val remindAt: FieldUpdate<Long?> = FieldUpdate.Unchanged,
    /** 显式 Set("") 清空回派生标题；Unchanged 保持。 */
    val title: FieldUpdate<String> = FieldUpdate.Unchanged
) {
    val fieldNames: Set<String>
        get() = buildSet {
            if (text.isProvided) add("text")
            if (remindAt.isProvided) add("remindAt")
            if (title.isProvided) add("title")
        }

    val isEmpty: Boolean get() = fieldNames.isEmpty()
}

data class MemoUpdateOutcome(
    val entity: Merger.Entity,
    val changed: Boolean,
    val changedFields: Set<String>
)

// ---------------------------------------------------------------------------
// 课表 / 课程 DTO
// ---------------------------------------------------------------------------

data class CourseCreateInput(
    val name: String,
    val room: String = "",
    val teacher: String = "",
    val weekday: Int = 1,
    val startPeriod: Int = 1,
    val endPeriod: Int = startPeriod,
    /** 空串 = 每周；否则逗号分隔周次（已规范为升序数字）。 */
    val weeks: String = "",
    val colorIndex: Int = 0,
    val note: String = ""
)

data class CourseCreateResult(
    val id: String,
    val entity: Merger.Entity
)

/** 课程字段 patch；各字段 [FieldUpdate.Unchanged] 表示不改。 */
data class CoursePatch(
    val name: FieldUpdate<String> = FieldUpdate.Unchanged,
    val room: FieldUpdate<String> = FieldUpdate.Unchanged,
    val teacher: FieldUpdate<String> = FieldUpdate.Unchanged,
    val weekday: FieldUpdate<Int> = FieldUpdate.Unchanged,
    val startPeriod: FieldUpdate<Int> = FieldUpdate.Unchanged,
    val endPeriod: FieldUpdate<Int> = FieldUpdate.Unchanged,
    val weeks: FieldUpdate<String> = FieldUpdate.Unchanged,
    val colorIndex: FieldUpdate<Int> = FieldUpdate.Unchanged,
    val note: FieldUpdate<String> = FieldUpdate.Unchanged
) {
    val fieldNames: Set<String>
        get() = buildSet {
            if (name.isProvided) add("name")
            if (room.isProvided) add("room")
            if (teacher.isProvided) add("teacher")
            if (weekday.isProvided) add("weekday")
            if (startPeriod.isProvided) add("startPeriod")
            if (endPeriod.isProvided) add("endPeriod")
            if (weeks.isProvided) add("weeks")
            if (colorIndex.isProvided) add("colorIndex")
            if (note.isProvided) add("note")
        }

    val isEmpty: Boolean get() = fieldNames.isEmpty()
}

data class CourseUpdateOutcome(
    val entity: Merger.Entity,
    val changed: Boolean,
    val changedFields: Set<String>
)

data class TimetableStartNewOutcome(
    val archiveId: Long,
    val archiveName: String,
    val courseCount: Int,
    val deletedCount: Int
)

// ---------------------------------------------------------------------------
// 习惯打卡 DTO
// ---------------------------------------------------------------------------

data class HabitCheckInOutcome(
    /** 最终是否已打卡（以端口返回时为准）。 */
    val done: Boolean,
    /** 打卡记录 id（`habitUuid@epochDay`）；取消打卡后为 null。 */
    val logId: String?,
    val epochDay: Long,
    val changed: Boolean
)

// ---------------------------------------------------------------------------
// 同步动作 DTO
// ---------------------------------------------------------------------------

enum class SyncTriggerStatus { OK, SYNC_DISABLED, SYNC_BUSY, TIMEOUT }

data class SyncTriggerOutcome(
    val status: SyncTriggerStatus,
    val sentOps: Int = 0,
    val applied: Int = 0,
    val peersOk: Int = 0,
    val peersFailed: Int = 0,
    /** 安全摘要；不得含地址/设备名/token/原始异常。 */
    val message: String? = null
)
