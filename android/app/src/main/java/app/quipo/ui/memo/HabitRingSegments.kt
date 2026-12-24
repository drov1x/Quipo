package app.quipo.ui.memo

import app.quipo.data.Habit

/**
 * 日期条习惯进度环的分段着色（M-U05-20）。
 *
 * 返回与 [dueHabits] 等长的列表：第 i 段对应“当天应做列表”里第 i 个习惯的颜色下标，
 * 当天没打卡则为 null（画底环）。**按应做列表位置铺色，而不是按完成列表下标**：
 * 应做 [A,B,C] 只完成 C 时，结果必须是 `[null, null, C]`，不能把 C 画在第一段。
 *
 * 与 Desktop `MemoPage` 的 due 位置画法一致；跳过某天、补打、已完成、未安排都只是
 * [dueHabits]/[doneHabitIds] 的输入差异，纯函数本身不区分。
 */
internal fun habitRingSegments(dueHabits: List<Habit>, doneHabitIds: Set<Long>): List<Int?> =
    dueHabits.map { habit ->
        if (habit.id in doneHabitIds) habit.colorIndex else null
    }
