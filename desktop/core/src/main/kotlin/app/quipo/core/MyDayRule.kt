package app.quipo.core

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 「我的一天」成员规则（与 Android MyDay.belongs 一致）：
 * 今天到期 ∪ 逾期未完成 ∪ 今天完成 ∪ 手动拉进 − 已移出。
 * 手动拉进优先于移出标记。
 */
object MyDayRule {

    fun belongs(
        task: Merger.Entity,
        today: LocalDate,
        promotedIds: Set<String>,
        dismissedIds: Set<String>,
        zone: ZoneId = ZoneId.systemDefault()
    ): Boolean {
        if (task.id in promotedIds) return true
        if (task.id in dismissedIds) return false
        val done = (task.data["done"] as? Number)?.toInt() == 1
        val due = (task.data["dueAt"] as? Number)?.toLong()
            ?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
        val dueToday = due == today
        val overdueUnfinished = due != null && due.isBefore(today) && !done
        val doneAt = (task.data["doneAt"] as? Number)?.toLong()
        val doneToday = done && doneAt != null &&
            Instant.ofEpochMilli(doneAt).atZone(zone).toLocalDate() == today
        return dueToday || overdueUnfinished || doneToday
    }
}
