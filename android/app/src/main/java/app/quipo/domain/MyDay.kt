package app.quipo.domain

import app.quipo.data.Task
import java.time.LocalDate

/**
 * 「我的一天」的成员规则（2026-12-15 起，和 PC 端对齐）。
 *
 * 我的一天 = 今天到期 ∪ 逾期未完成 ∪ 今天完成 ∪ 今天被手动拉进来的，
 * 再减去被用户左滑「移出我的一天」的（持久标记，直到重新拉进来 / 改期到今天以后 / 完成）。
 *
 * 说明：
 * - 逾期未完成自动进来：昨天到期、没做完的任务今天继续出现在我的一天（用户明确要求）；
 * - 今天完成：完成日 = 所选日期，所以"今天做完但本来不是今天到期"的任务也会进今天的已完成；
 * - 「移出」是持久的：逾期任务被移出后，第二天变成更 overdue 也不会自己回来，等用户重新拉进来。
 */
object MyDay {

    fun belongs(
        task: Task,
        date: LocalDate,
        promotedIds: Set<Long>,
        dismissedIds: Set<Long>
    ): Boolean {
        // 手动拉进来优先于移出标记（拉进来时 ViewModel 也会清掉标记，这里再兜一层）
        if (task.id in promotedIds) return true
        if (task.id in dismissedIds) return false
        val dueDate = task.dueAt?.let { DateLabels.toDate(it) }
        val doneDate = if (task.done) task.doneAt?.let { DateLabels.toDate(it) } else null
        val dueToday = dueDate == date
        val overdue = dueDate != null && dueDate < date && !task.done
        val doneToday = doneDate == date
        return dueToday || overdue || doneToday
    }
}
