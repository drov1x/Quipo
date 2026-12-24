package app.quipo.core

import java.time.ZoneId

/**
 * 重复任务未来期的提醒预测（纯函数，不落库）。
 *
 * 契约：与 Android 端实现保持一致：
 * - 持久化仍只到「今天」（+ 未来首期锚点），提醒规划用同一套 [TaskRepeatRules] 纯函数向未来预测；
 * - 从该任务已有 occurrence 的最大 `epochDay` 之后开始推算；完全没有记录时，首个锚点本身也参与预测；
 * - 该最大值包含全部已有行（未来 PENDING/DONE/SKIPPED 都参与）：若存在提前完成的未来 DONE 行，
 *   它之前的空档期不会被预测补排（与 Android `RepeatRules.predictedEpochDays` / ToPC §9.5 一致）；
 *   正常日对账会先生成 ≤ 今天 的行，当天 PENDING 由规划器的“已有行优先”路径正常排；
 * - 已存在的同 `taskId+epochDay` 行优先（DONE/SKIPPED 不排、PENDING 用行上的 scheduledAt），
 *   因此预测只返回「没有行」的日期；
 * - 尊重生效日 / 截止日 / 星期 / 间隔，最多 7 天窗口由调用方用 `limitEpochDay` 限定。
 *
 * [isEligibleDay] 是「到点校验 / 未来期完成物化」与规划器共用的同一资格判定。
 */
object TaskReminderForecast {

    /** 某任务的全部未删除 occurrence（与 [Store.taskOccurrences] 同口径，但只依赖入参）。 */
    fun occurrencesOf(taskUuid: String, occurrences: List<Merger.Entity>): List<Merger.Entity> =
        occurrences.filter {
            it.isOccurrence() && !it.deleted && it.occurrenceTaskUuid() == taskUuid
        }

    /**
     * 预测 `(最大已有 epochDay, limitEpochDay]` 内、且没有任何 occurrence 行的日期（升序）。
     *
     * 没有历史时先把锚点作为首期候选（锚点 <= limit 时），再从锚点往后推算。
     * 非重复任务（NONE/非法降级）返回空列表。
     */
    fun predictedDays(
        task: Merger.Entity,
        occurrences: List<Merger.Entity>,
        limitEpochDay: Long,
        zone: ZoneId,
        todayEpochDay: Long
    ): List<Long> {
        val mode = task.repeatMode()
        if (!TaskRepeatRules.isRepeating(mode)) return emptyList()
        val rows = occurrencesOf(task.id, occurrences)
        val existingDays = rows.mapTo(HashSet()) { it.occurrenceEpochDay() }
        val anchor = anchorOf(task, zone, todayEpochDay)
        val last = rows.maxOfOrNull { it.occurrenceEpochDay() }

        val out = LinkedHashSet<Long>()
        if (last == null && anchor <= limitEpochDay) out += anchor
        val from = last ?: anchor
        TaskRepeatRules.epochDaysUpTo(
            lastEpochDay = from,
            mode = mode,
            weekdays = task.repeatWeekdays(),
            intervalDays = task.repeatIntervalDays(),
            effectiveEpochDay = task.repeatEffectiveEpochDay(),
            endEpochDay = task.repeatEndEpochDay(),
            limitEpochDay = limitEpochDay
        ).forEach { day ->
            if (day !in existingDays) out += day
        }
        return out.filter { it !in existingDays }
    }

    /**
     * 某天是否仍是「有效的预测期」：任务仍在重复、该天不早于今天、处于 [生效日, 截止日]，
     * 且位于从最后一个已有记录（或锚点）向后展开的规则序列上。
     *
     * 已有 occurrence 行的日期返回 false（行存在时由调用方按行状态判断）。
     */
    fun isEligibleDay(
        task: Merger.Entity,
        occurrences: List<Merger.Entity>,
        epochDay: Long,
        zone: ZoneId,
        todayEpochDay: Long
    ): Boolean {
        val mode = task.repeatMode()
        if (!TaskRepeatRules.isRepeating(mode)) return false
        if (epochDay < todayEpochDay) return false
        val end = task.repeatEndEpochDay()
        if (end != null && epochDay > end) return false
        val effective = task.repeatEffectiveEpochDay()
        if (effective != null && epochDay < effective) return false

        val rows = occurrencesOf(task.id, occurrences)
        if (rows.any { it.occurrenceEpochDay() == epochDay }) return false
        val anchor = anchorOf(task, zone, todayEpochDay)
        val last = rows.maxOfOrNull { it.occurrenceEpochDay() }
        if (last == null && epochDay == anchor) return true
        var cursor = last ?: anchor
        var guard = 0
        while (guard <= TaskRepeatRules.MAX_GENERATED_PER_RECONCILE + 2) {
            val next = TaskRepeatRules.nextEpochDayAfter(
                lastEpochDay = cursor,
                mode = mode,
                weekdays = task.repeatWeekdays(),
                intervalDays = task.repeatIntervalDays(),
                effectiveEpochDay = effective,
                endEpochDay = end
            ) ?: return false
            if (next == epochDay) return true
            if (next > epochDay) return false
            cursor = next
            guard++
        }
        return false
    }

    /** 某一期的计划到期时刻（按任务当前 dueAt/startAt/endAt 的本地时分）。 */
    fun scheduledAt(task: Merger.Entity, epochDay: Long, zone: ZoneId): Long =
        TaskRepeatRules.scheduledAt(
            epochDay = epochDay,
            dueAt = (task.data["dueAt"] as? Number)?.toLong(),
            startAt = (task.data["startAt"] as? Number)?.toLong(),
            endAt = (task.data["endAt"] as? Number)?.toLong(),
            zone = zone
        )

    private fun anchorOf(task: Merger.Entity, zone: ZoneId, todayEpochDay: Long): Long =
        TaskRepeatRules.anchorEpochDay(
            dueAt = (task.data["dueAt"] as? Number)?.toLong(),
            startAt = (task.data["startAt"] as? Number)?.toLong(),
            endAt = (task.data["endAt"] as? Number)?.toLong(),
            zone = zone,
            todayEpochDay = todayEpochDay
        )

}
