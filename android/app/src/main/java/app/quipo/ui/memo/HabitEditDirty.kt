package app.quipo.ui.memo

import app.quipo.data.Habit

/**
 * 新建/编辑习惯的“是否真的有改动”判定（M-U05-18）。
 *
 * 只比较**保存后会写回的值**：名称/备注按保存时的 trim 比较；颜色、提醒、重复方式、
 * 周几、间隔都参与。开始日是只读展示，不参与；停用/启用是即时动作，也不参与。
 * 基线在页面打开时快照一次，重组不会刷新基线。
 */
data class HabitEditState(
    val name: String,
    val note: String,
    val colorIndex: Int,
    val remindMinute: Int?,
    val repeatType: Int,
    val weekdays: Int,
    val intervalDays: Int
) {
    /** 归一化成“保存结果”，用于基线与当前值比较。 */
    fun normalized(): HabitEditState = copy(name = name.trim(), note = note.trim())

    companion object {
        fun from(habit: Habit): HabitEditState = HabitEditState(
            name = habit.name,
            note = habit.note,
            colorIndex = habit.colorIndex,
            remindMinute = habit.remindMinute,
            repeatType = habit.repeatType,
            weekdays = habit.weekdays,
            intervalDays = habit.intervalDays
        )
    }
}

/** 当前值与打开页面时的基线是否有保存意义上的差异。 */
fun isHabitEditDirty(initial: HabitEditState, current: HabitEditState): Boolean =
    initial.normalized() != current.normalized()

/** 返回时是否需要弹确认：有改动且尚未被“保存/放弃”放行。 */
fun shouldConfirmHabitExit(dirty: Boolean, exitApproved: Boolean): Boolean = dirty && !exitApproved
