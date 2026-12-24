package app.quipo.ai.data

import app.quipo.domain.TimetableSettings

/**
 * 完成重复任务时对其余逾期 occurrence 的处理方式（与核心 `data.RepeatBacklogAction` 同义）。
 *
 * [KEEP]：只完成本次，积压保留；[SKIP]：完成本次并把其余逾期 PENDING 标为 SKIPPED（不记完成）。
 */
enum class RepeatBacklogAction { KEEP, SKIP }

/**
 * 工具层依赖的写入端口。
 *
 * Android 实现必须走现有的本地写入路径（Room DAO / Repository），从而让同步 outbox
 * 触发器、字段级 HLC、提醒对账与小组件刷新与手工操作完全一致；不得绕过同步直接改表。
 *
 * 约定（与 PC 相同）：
 * - 所有方法返回前都已回查并返回最新实体；实体不存在（或已删除）返回 null。
 * - patch 只修改真正提供且值有变化的字段；未提供的字段保持原值。
 * - 本端口不负责权限、限流、审计；这些由工具执行管线处理。
 */
interface AiWritePort {

    // ---------------- 任务 ----------------

    fun createTask(input: TaskCreateInput): TaskCreateResult

    /** 字段级 patch；任务不存在或已删除返回 null。 */
    fun updateTask(id: String, patch: TaskPatch, undoLabel: String): TaskUpdateOutcome?

    /**
     * 幂等设置完成状态；已满足时不写 op（changed=false）。
     *
     * 重复任务必须走核心的完整语义（活动 occurrence、doneAt、HLC、撤销、子任务、同步），
     * 不能只看任务行 `done` 的快速路径。[backlogAction] 只在 `done=true` 且调用方已明确决定时传入；
     * null 表示只完成本次（KEEP 语义），绝不自动跳过积压。
     */
    fun setTaskDone(
        id: String,
        done: Boolean,
        backlogAction: RepeatBacklogAction?,
        undoLabel: String
    ): TaskDoneOutcome?

    /**
     * 停止重复：清规则、保留最早 PENDING 为普通任务、其余积压标 SKIPPED、不生成后续。
     *
     * 已停止的任务返回 `alreadyStopped=true, skippedBacklog=0`（幂等）；任务不存在返回 null。
     */
    fun stopRepeat(id: String, undoLabel: String): TaskRepeatStopOutcome?

    /** 幂等移动清单（[listUuid] 为 null 表示收件箱）。 */
    fun moveTaskToList(id: String, listUuid: String?, listName: String, undoLabel: String): TaskMoveOutcome?

    // ---------------- 清单 ----------------

    /** 创建清单；同名清单已存在时归并（created=false）。 */
    fun createList(name: String, colorIndex: Int?, note: String): ListCreateOutcome

    /** 字段级更新清单；清单不存在返回 null。 */
    fun updateList(id: String, patch: ListPatch): ListUpdateOutcome?

    // ---------------- 备忘 ----------------

    fun createMemo(input: MemoCreateInput): MemoCreateResult

    fun updateMemo(id: String, patch: MemoPatch): MemoUpdateOutcome?

    // ---------------- 习惯 ----------------

    /** 幂等设置某天打卡；返回最终状态（habit_log 是整行 LWW）。 */
    fun setHabitDone(habitUuid: String, epochDay: Long, done: Boolean): HabitCheckInOutcome?

    // ---------------- 课表 ----------------

    /** 保存课表设置并复用课表页的副作用（提醒对账 + 小组件刷新）。 */
    fun saveTimetable(settings: TimetableSettings): TimetableSettings

    /** 新建一门课程；返回落库后的实体（id 为课程 uuid）。 */
    fun createCourse(input: CourseCreateInput): CourseWriteOutcome

    /** 字段级更新课程；课程不存在返回 null。 */
    fun updateCourse(id: String, patch: CoursePatch): CourseUpdateOutcome?

    /**
     * 开始新课表：归档当前设置 + 全部课程，**归档成功后**才清空课程。
     *
     * 归档失败时不清空，返回 archived=false；课程清空通过既有删除触发器产生同步 op。
     */
    fun archiveAndResetTimetable(): TimetableResetOutcome

    // ---------------- 同步动作 ----------------

    fun syncNow(timeoutMs: Long): SyncTriggerOutcome
}

// ---------------------------------------------------------------------------
// 字段更新：区分「未提供」与「显式 null」
// ---------------------------------------------------------------------------

/**
 * 一个可选字段的更新意图。
 *
 * [Set] 的 value 允许为 null（仅用于本身可空字段，如 dueAt/remindAt）；
 * [Unchanged] 表示调用方没有提供该字段，适配器必须保持原值。
 */
sealed class FieldUpdate<out T> {
    data object Unchanged : FieldUpdate<Nothing>()
    data class Set<T>(val value: T) : FieldUpdate<T>()
}

val FieldUpdate<*>.isProvided: Boolean
    get() = this is FieldUpdate.Set

fun <T> FieldUpdate<T>.providedValueOrNull(): T? = (this as? FieldUpdate.Set)?.value

/**
 * 把字段更新意图应用到当前值：返回 (最终值, 是否真的变化)。
 *
 * [FieldUpdate.Unchanged] 永远返回当前值且不变化；[FieldUpdate.Set] 即使值相同也视为「提供了」，
 * 但只有值不同才计入 changedFields（与 PC 端口语义一致）。
 */
fun <T> FieldUpdate<T>.resolve(current: T): Pair<T, Boolean> = when (this) {
    is FieldUpdate.Unchanged -> current to false
    is FieldUpdate.Set -> value to (value != current)
}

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
    // ---------------- 重复规则（见 toPC §2.1） ----------------
    val repeatMode: String = "NONE",
    val repeatWeekdays: Int = 127,
    val repeatIntervalDays: Int = 2,
    val repeatEndEpochDay: Long? = null,
    val repeatAutoSkipOverdue: Boolean = false
)

data class TaskCreateResult(
    val id: String,
    val entity: AiEntity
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
    val repeatMode: FieldUpdate<String> = FieldUpdate.Unchanged,
    val repeatWeekdays: FieldUpdate<Int> = FieldUpdate.Unchanged,
    val repeatIntervalDays: FieldUpdate<Int> = FieldUpdate.Unchanged,
    val repeatEndEpochDay: FieldUpdate<Long?> = FieldUpdate.Unchanged,
    val repeatAutoSkipOverdue: FieldUpdate<Boolean> = FieldUpdate.Unchanged
) {
    /** 本 patch 提供了的字段名（稳定的原字段名）。 */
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
    val entity: AiEntity,
    val changed: Boolean,
    /** 实际发生变化的字段名；changed=false 时为空。 */
    val changedFields: Set<String>
)

data class TaskDoneOutcome(
    val entity: AiEntity,
    val done: Boolean,
    val doneAt: Long?,
    val changed: Boolean,
    /** 除本次外仍 PENDING 且早于今天的 occurrence 数（重复任务）。 */
    val overdueOthers: Int = 0,
    /** 本次被标为 SKIPPED 的积压条数（只有显式 SKIP 才会 > 0）。 */
    val skipped: Int = 0,
    /** 操作后剩余 PENDING occurrence 数。 */
    val pendingCount: Int = 0
)

/** 停止重复的结果；[alreadyStopped] 表示调用前就不是重复任务（幂等重放）。 */
data class TaskRepeatStopOutcome(
    val entity: AiEntity,
    val skippedBacklog: Int,
    val keptOccurrenceEpochDay: Long?,
    val alreadyStopped: Boolean
)

data class TaskMoveOutcome(
    val entity: AiEntity,
    val changed: Boolean
)

// ---------------------------------------------------------------------------
// 清单 DTO
// ---------------------------------------------------------------------------

/** [created] 为 false 表示同名清单已存在、本次复用了 [entity]。 */
data class ListCreateOutcome(
    val entity: AiEntity,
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

data class ListUpdateOutcome(
    val entity: AiEntity,
    val changed: Boolean,
    val changedFields: Set<String>
)

/**
 * 清单重名（端口层竞态兜底）。
 *
 * 工具层会先查一次重名；并发路径可能在检查后插入同名清单，`lists.name` 的唯一索引会拒绝更新。
 * 端口把它统一映射成本异常，工具层再映射为 `LIST_NAME_CONFLICT`（而不是 INTERNAL_ERROR）。
 */
class ListNameConflictException(val listName: String) : RuntimeException("清单名已存在：$listName")

// ---------------------------------------------------------------------------
// 课表 DTO
// ---------------------------------------------------------------------------

/** 新建课程的输入（已由工具层校验）。 */
data class CourseCreateInput(
    val name: String,
    val room: String = "",
    val teacher: String = "",
    val weekday: Int = 1,
    val startPeriod: Int = 1,
    val endPeriod: Int = 1,
    /** 生效周次，"1,2,3"；空串表示每周。 */
    val weeks: String = "",
    val colorIndex: Int = 0,
    val note: String = ""
)

/** 课程字段 patch；未提供的字段保持不变，字符串字段可显式传空串清空。 */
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

data class CourseWriteOutcome(val entity: AiEntity)

data class CourseUpdateOutcome(
    val entity: AiEntity,
    val changed: Boolean,
    val changedFields: Set<String>
)

/** 开始新课表的结果。 */
data class TimetableResetOutcome(
    val archived: Boolean,
    val archiveId: Long?,
    val archiveName: String?,
    val courseCount: Int,
    val clearedCourses: Int,
    val errorCode: String? = null,
    val errorMessage: String? = null
)

// ---------------------------------------------------------------------------
// 备忘 DTO
// ---------------------------------------------------------------------------

data class MemoCreateInput(
    val text: String,
    val remindAt: Long? = null,
    val title: String = ""
)

data class MemoCreateResult(
    val id: String,
    val entity: AiEntity
)

/** 备忘 patch；[remindAt] 的 `Set(null)` 表示清除提醒，`Unchanged` 表示不改。 */
data class MemoPatch(
    val text: FieldUpdate<String> = FieldUpdate.Unchanged,
    val remindAt: FieldUpdate<Long?> = FieldUpdate.Unchanged,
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
    val entity: AiEntity,
    val changed: Boolean,
    val changedFields: Set<String>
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
    val changed: Boolean,
    /** 非 null 表示被拒绝（未写库），内容为中文原因。 */
    val rejectedReason: String? = null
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
