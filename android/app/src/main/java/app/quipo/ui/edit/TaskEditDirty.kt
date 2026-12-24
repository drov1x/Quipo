package app.quipo.ui.edit

import app.quipo.ui.repeat.RepeatDraft

/**
 * 新建/编辑日程的“是否真的有改动”判定（M-FRM-09）。
 *
 * 只比较**保存后会写回的值**：标题/备注按保存时的 trim 比较；区间字段只在
 * [rangeEnabled] 时参与（开了又关、且没留下其它改动，不算脏）。初始状态在
 * 页面打开时快照一次，重组不会把基线刷新成当前值，因此不会误判/漏判。
 */
data class TaskEditState(
    val title: String,
    val notes: String,
    val dueAt: Long,
    val listId: Long?,
    val important: Boolean,
    val urgent: Boolean,
    val reminderMinutes: Int,
    val durationMinutes: Int,
    val repeat: RepeatDraft,
    val rangeEnabled: Boolean,
    val rangeEnd: Long
) {
    /** 归一化成“保存结果”，用于基线/当前值比较。 */
    fun normalized(): NormalizedTaskEdit = NormalizedTaskEdit(
        title = title.trim(),
        notes = notes.trim(),
        dueAt = dueAt,
        listId = listId,
        important = important,
        urgent = urgent,
        reminderMinutes = reminderMinutes,
        durationMinutes = durationMinutes,
        repeat = repeat,
        startAt = if (rangeEnabled) dueAt else null,
        endAt = if (rangeEnabled) rangeEnd else null
    )
}

/** [TaskEditState] 的保存结果形态；区间关闭时起止都是 null。 */
data class NormalizedTaskEdit(
    val title: String,
    val notes: String,
    val dueAt: Long,
    val listId: Long?,
    val important: Boolean,
    val urgent: Boolean,
    val reminderMinutes: Int,
    val durationMinutes: Int,
    val repeat: RepeatDraft,
    val startAt: Long?,
    val endAt: Long?
)

/** 当前值与打开页面时的基线是否有保存意义上的差异。 */
fun isTaskEditDirty(initial: TaskEditState, current: TaskEditState): Boolean =
    initial.normalized() != current.normalized()

/** 返回时是否需要弹确认：有改动且尚未被“保存/放弃”放行。 */
fun shouldConfirmExit(dirty: Boolean, exitApproved: Boolean): Boolean = dirty && !exitApproved
