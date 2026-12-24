package app.quipo.core

/**
 * MCP 写工具用的锁内 patch DTO（见 docs/mcp-design.md §5.2–§5.3）。
 *
 * 这些类型只描述「要改哪些字段」，真正的读-改-写、HLC、op 日志与撤销由
 * [Store.updateTaskFields] / [Store.setTaskDone] / [Store.moveTaskToSingleList] /
 * [Store.updateMemoFields] / [Store.setHabitDone] 在同一个 Store 锁内完成。
 *
 * 结果对象里的 `entity` 都是写后从投影重新读出的最新行；`changed=false` 表示
 * 目标状态已经满足，没有写 op、也没有新增撤销项。
 */

/**
 * 一个可选字段的 patch 值，区分「未提供」与「显式提供」：
 *
 * - [Absent]：调用方没有提供该字段，数据库里的现值保持不变；
 * - [Present]：调用方显式提供了值；对可空字段（`dueAt`/`startAt`/`endAt`/`remindAt`），
 *   `Present(null)` 表示清空。
 *
 * 这解决了「锁外读旧行 → 合并 → 全量 update」会把未提供字段的旧值写回去的竞态。
 */
sealed class FieldPatch<out T> {
    data object Absent : FieldPatch<Nothing>()
    data class Present<T>(val value: T) : FieldPatch<T>()

    /** 是否提供了该字段（即使值是 null）。 */
    val isPresent: Boolean get() = this is Present

    /** 提供时返回其值（可能是 null）；未提供时抛异常，调用前先用 [isPresent] 判断。 */
    fun valueOrThrow(): T = when (this) {
        is Present -> value
        Absent -> throw NoSuchElementException("字段未提供")
    }

    companion object {
        fun <T> of(value: T): FieldPatch<T> = Present(value)
    }
}

/** [Store.updateTaskFields] 的任务字段 patch；清单归属不在这里（走 [Store.moveTaskToSingleList]）。 */
data class TaskFieldPatch(
    val title: FieldPatch<String> = FieldPatch.Absent,
    val notes: FieldPatch<String> = FieldPatch.Absent,
    val dueAt: FieldPatch<Long?> = FieldPatch.Absent,
    val startAt: FieldPatch<Long?> = FieldPatch.Absent,
    val endAt: FieldPatch<Long?> = FieldPatch.Absent,
    val important: FieldPatch<Boolean> = FieldPatch.Absent,
    val urgent: FieldPatch<Boolean> = FieldPatch.Absent,
    val reminderMinutes: FieldPatch<Int> = FieldPatch.Absent,
    // ---- 重复日程（ToA §2.1 / §4；全部在末尾带默认值，旧调用兼容） ----
    /** NONE / WEEKLY / INTERVAL；对重复任务传 NONE 会被 Store 拒绝（应走 [Store.stopRepeat]）。 */
    val repeatMode: FieldPatch<String> = FieldPatch.Absent,
    val repeatWeekdays: FieldPatch<Int> = FieldPatch.Absent,
    val repeatIntervalDays: FieldPatch<Int> = FieldPatch.Absent,
    /** `Present(null)` 表示清除截止日（不限）。 */
    val repeatEndEpochDay: FieldPatch<Long?> = FieldPatch.Absent,
    /** 存储为 0/1 Long；工具层用 Boolean。 */
    val repeatAutoSkipOverdue: FieldPatch<Boolean> = FieldPatch.Absent
) {
    /** 本 patch 提供了的字段名（与实体字段同名，顺序稳定）。 */
    val fieldNames: Set<String>
        get() = buildSet {
            if (title.isPresent) add("title")
            if (notes.isPresent) add("notes")
            if (dueAt.isPresent) add("dueAt")
            if (startAt.isPresent) add("startAt")
            if (endAt.isPresent) add("endAt")
            if (important.isPresent) add("important")
            if (urgent.isPresent) add("urgent")
            if (reminderMinutes.isPresent) add("reminderMinutes")
            if (repeatMode.isPresent) add("repeatMode")
            if (repeatWeekdays.isPresent) add("repeatWeekdays")
            if (repeatIntervalDays.isPresent) add("repeatIntervalDays")
            if (repeatEndEpochDay.isPresent) add("repeatEndEpochDay")
            if (repeatAutoSkipOverdue.isPresent) add("repeatAutoSkipOverdue")
        }

    /** 是否提供了任何重复相关字段。 */
    val hasRepeatFields: Boolean
        get() = repeatMode.isPresent || repeatWeekdays.isPresent || repeatIntervalDays.isPresent ||
            repeatEndEpochDay.isPresent || repeatAutoSkipOverdue.isPresent

    val isEmpty: Boolean get() = fieldNames.isEmpty()
}

/** [Store.updateTaskFields] 的结果。 */
data class TaskPatchResult(
    /** 写后回查的实体（无变化时是当前实体）。 */
    val entity: Merger.Entity,
    /** 值真正发生变化的字段名，顺序与 patch 应用顺序一致；无变化时为空。 */
    val changedFields: List<String>,
    /** 是否写了 op（有字段真正变化才为 true）。 */
    val changed: Boolean
)

/** [Store.setTaskDone] 的结果。 */
data class TaskDoneResult(
    /** 写后回查的实体（无变化时是当前实体）。 */
    val entity: Merger.Entity,
    /** 最终完成状态。 */
    val done: Boolean,
    /** 最终 doneAt（未完成为 null）。 */
    val doneAt: Long?,
    /** 状态是否真的发生了变化（false = 已满足，未写 op、未 pushUndo）。 */
    val changed: Boolean,
    // ---- 重复日程扩展（ToA §4；全部带默认值，普通任务/旧调用兼容） ----
    /** 本次被标 DONE 的 occurrence（普通任务、撤销、已完成/跳过目标时为 null）。 */
    val completedOccurrence: Merger.Entity? = null,
    /** 除刚完成的当前期外，仍 PENDING 且 epochDay < 今天 的条数（KEEP/SKIP 之前统计；撤销/非重复为 0）。 */
    val overdueOthers: Int = 0,
    /** 本次因 SKIP 被标 SKIPPED 的条数（只有重复任务 KEEP 之外的 SKIP 才可能 > 0）。 */
    val skippedBacklog: Int = 0,
    /** 操作后该任务剩余 PENDING 总数（全量 PENDING 行，含未来）。 */
    val pendingCount: Int = 0,
    /** 操作后最早 PENDING（无则为 null）。 */
    val activeOccurrence: Merger.Entity? = null
)

/** [Store.moveTaskToSingleList] 的结果。 */
data class TaskMoveResult(
    /** 写后回查的实体（无变化时是当前实体）。 */
    val entity: Merger.Entity,
    /** 是否真的移动了（false = 已在目标清单，未写 op、未 pushUndo）。 */
    val changed: Boolean
)

/** [Store.updateMemoFields] 的备忘字段 patch；[remindAt] 的 `Present(null)` 表示清除提醒。 */
data class MemoFieldPatch(
    val text: FieldPatch<String> = FieldPatch.Absent,
    val remindAt: FieldPatch<Long?> = FieldPatch.Absent,
    /** 显式 `Present("")` 清空自定义标题（显示回退到派生标题）。 */
    val title: FieldPatch<String> = FieldPatch.Absent
) {
    val fieldNames: Set<String>
        get() = buildSet {
            if (text.isPresent) add("text")
            if (remindAt.isPresent) add("remindAt")
            if (title.isPresent) add("title")
        }

    val isEmpty: Boolean get() = fieldNames.isEmpty()
}

/** [Store.updateMemoFields] 的结果。 */
data class MemoPatchResult(
    /** 写后回查的实体（无变化时是当前实体）。 */
    val entity: Merger.Entity,
    /** 值真正发生变化的字段名；无变化时为空。 */
    val changedFields: List<String>,
    /** 是否写了 op（有字段真正变化才为 true）。 */
    val changed: Boolean
)

/** [Store.setHabitDone] 的结果。 */
data class HabitCheckInResult(
    /** `habitUuid@epochDay`。 */
    val habitLogId: String,
    val epochDay: Long,
    /** 写完后的最终打卡状态（habit_log 是整行 LWW，返回时以本地投影为准）。 */
    val done: Boolean,
    /** 是否真的新增/删除了打卡记录（false = 已满足，未写 op）。 */
    val changed: Boolean
)

/** [Store.updateListFields] 的清单字段 patch；未提供的字段保持不变。 */
data class ListFieldPatch(
    val name: FieldPatch<String> = FieldPatch.Absent,
    val note: FieldPatch<String> = FieldPatch.Absent,
    val colorIndex: FieldPatch<Int> = FieldPatch.Absent
) {
    val fieldNames: Set<String>
        get() = buildSet {
            if (name.isPresent) add("name")
            if (note.isPresent) add("note")
            if (colorIndex.isPresent) add("color")
        }

    val isEmpty: Boolean get() = fieldNames.isEmpty()
}

/** [Store.updateListFields] 的结果状态。 */
enum class ListPatchStatus {
    /** 已更新（或 patch 为空、无需更新）。 */
    UPDATED,

    /** 清单不存在或已删除。 */
    NOT_FOUND,

    /** 目标名称与另一条未删除清单重名；不自动合并。 */
    NAME_CONFLICT
}

/** [Store.updateListFields] 的结果。 */
data class ListPatchResult(
    val status: ListPatchStatus,
    /** 写后回查的清单；[ListPatchStatus.NOT_FOUND] 时为 null。 */
    val entity: Merger.Entity?,
    /** 值真正发生变化的字段名；无变化时为空。 */
    val changedFields: List<String> = emptyList()
) {
    val changed: Boolean get() = changedFields.isNotEmpty()
}

/** [Store.deleteList] 的结果状态。 */
enum class ListDeleteStatus {
    /** 已写清单墓碑。 */
    DELETED,

    /** 清单不存在（也没有墓碑）。 */
    NOT_FOUND,

    /** 清单已有墓碑。 */
    ALREADY_DELETED,

    /** 清单下仍有未删除任务（含已完成），按 allowOnlyEmpty 拒绝删除。 */
    NOT_EMPTY
}

/** [Store.deleteList] 的结果；[taskCount] 只在 [ListDeleteStatus.NOT_EMPTY] 时有意义。 */
data class ListDeleteResult(
    val status: ListDeleteStatus,
    val taskCount: Int = 0
)
