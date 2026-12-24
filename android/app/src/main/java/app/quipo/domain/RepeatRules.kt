package app.quipo.domain

import app.quipo.data.RepeatRule
import app.quipo.data.Task
import app.quipo.data.TaskOccurrence
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 重复日程的纯函数引擎（无 Android / 无数据库依赖，可直接单测）。
 *
 * 规则与边界完全按 `D:\WindowsToy\toPC.md` 第 3 节：
 * - 当前这一期是第 1 期；之后每一期都**严格晚于**上一期；
 * - `INTERVAL` = 上一期 + N 天，跨过 [Task.repeatEffectiveEpochDay] 之前的日期不生成；
 * - `WEEKLY` 取 [Task.repeatWeekdays] 位图（周一 = bit0），同样不早于生效日；
 * - 不超过 [Task.repeatEndEpochDay]，不生成晚于「今天」的日期；
 * - 时间部分沿用当前任务的到期本地时分（[scheduledAt]）。
 */
object RepeatRules {

    /** 单次对账最多生成多少期，防止规则异常（如 interval=1 + 多年未打开）卡死主流程。 */
    const val MAX_GENERATED_PER_RECONCILE = 3660

    // ---------------- 规则校验 ----------------

    /**
     * 校验重复规则；返回 null 表示合法，否则是可直接展示的中文原因。
     *
     * UI 会先校验，但 repository / 同步入站也可能拿到手改或旧版本的数据，这里再防御一次。
     *
     * @param activeEpochDay 当前活动 occurrence 的本地日期（用于「截止日期不能早于当前期」）
     */
    fun validationError(task: Task, activeEpochDay: Long? = null): String? {
        if (task.repeatMode !in RepeatRule.MODES) return "重复方式无效：${task.repeatMode}"
        if (task.repeatMode == RepeatRule.MODE_NONE) return null
        // 只校验当前模式真正用到的字段：另一模式的字段是无关值，不应该阻止保存。
        if (task.repeatMode == RepeatRule.MODE_WEEKLY &&
            task.repeatWeekdays !in 1..RepeatRule.ALL_WEEKDAYS
        ) {
            return "每周重复至少要选择一天"
        }
        if (task.repeatMode == RepeatRule.MODE_INTERVAL &&
            task.repeatIntervalDays !in RepeatRule.MIN_INTERVAL_DAYS..RepeatRule.MAX_INTERVAL_DAYS
        ) {
            return "间隔天数应在 ${RepeatRule.MIN_INTERVAL_DAYS}..${RepeatRule.MAX_INTERVAL_DAYS}"
        }
        val effective = task.repeatEffectiveEpochDay
            ?: return "重复规则缺少生效日期"
        val end = task.repeatEndEpochDay
        if (end != null && end < effective) return "截止日期不能早于规则生效日期"
        if (end != null && activeEpochDay != null && end < activeEpochDay) {
            return "截止日期不能早于当前日程日期"
        }
        return null
    }

    /**
     * 读取/计算时真正生效的重复模式（ToA §2.1 容错口径）。
     *
     * 与写端校验不同：这里**不抛错、不拒收**，只把不可用的规则降级为 [RepeatRule.MODE_NONE]：
     * - `repeatMode` 不在 NONE/WEEKLY/INTERVAL；
     * - 非 NONE 但缺 `repeatEffectiveEpochDay`（写端必须生成）；
     * - 截止日早于生效日；
     * - 当前模式用到的字段越界（WEEKLY 的 weekdays 不在 1..127、INTERVAL 的 interval 不在 1..90）。
     *
     * 原始数据保持不动（同步/备份不丢字段），引擎、统计、提醒等计算路径统一用它。
     */
    fun effectiveMode(task: Task): String {
        val mode = task.repeatMode
        if (mode == RepeatRule.MODE_NONE) return RepeatRule.MODE_NONE
        if (mode !in RepeatRule.MODES) return RepeatRule.MODE_NONE
        val effective = task.repeatEffectiveEpochDay ?: return RepeatRule.MODE_NONE
        val end = task.repeatEndEpochDay
        if (end != null && end < effective) return RepeatRule.MODE_NONE
        if (mode == RepeatRule.MODE_WEEKLY &&
            task.repeatWeekdays !in 1..RepeatRule.ALL_WEEKDAYS
        ) {
            return RepeatRule.MODE_NONE
        }
        if (mode == RepeatRule.MODE_INTERVAL &&
            task.repeatIntervalDays !in RepeatRule.MIN_INTERVAL_DAYS..RepeatRule.MAX_INTERVAL_DAYS
        ) {
            return RepeatRule.MODE_NONE
        }
        return mode
    }

    fun isEffectivelyRepeating(task: Task): Boolean =
        effectiveMode(task) != RepeatRule.MODE_NONE

    /** 计算路径的统一入口：非法/不完整的重复规则按 NONE（非重复）降级。 */
    fun isRepeating(task: Task): Boolean = isEffectivelyRepeating(task)

    /**
     * 写端归一（ToA §2.1）：把**非生效字段**复位为默认值，不动生效字段（越界留给
     * [validationError] 拒绝，绝不偷偷修正）。
     *
     * - WEEKLY：`repeatIntervalDays = 2`；
     * - INTERVAL：`repeatWeekdays = 127`；
     * - NONE：全部复位（[cleared]）；
     * - 非法 mode：原样返回（由校验拒绝）。
     */
    fun normalizedForSave(task: Task): Task = when (task.repeatMode) {
        RepeatRule.MODE_NONE -> cleared(task)
        RepeatRule.MODE_WEEKLY -> task.copy(repeatIntervalDays = 2)
        RepeatRule.MODE_INTERVAL -> task.copy(repeatWeekdays = RepeatRule.ALL_WEEKDAYS)
        else -> task
    }

    /** 关闭重复时统一复位规则字段（不碰 occurrence 历史）。 */
    fun cleared(task: Task): Task = task.copy(
        repeatMode = RepeatRule.MODE_NONE,
        repeatWeekdays = RepeatRule.ALL_WEEKDAYS,
        repeatIntervalDays = 2,
        repeatEndEpochDay = null,
        repeatEffectiveEpochDay = null,
        repeatAutoSkipOverdue = false
    )

    // ---------------- 日期展开 ----------------

    /** 周一 = bit0 … 周日 = bit6。 */
    fun weekdayBit(date: LocalDate): Int = 1 shl (date.dayOfWeek.value - 1)

    fun matchesWeekday(weekdays: Int, date: LocalDate): Boolean =
        (weekdays and weekdayBit(date)) != 0

    /**
     * 严格晚于 [lastEpochDay] 的下一个候选日期；没有（超过截止日/无规则）返回 null。
     *
     * 生效日只约束「新生成」的日期：早于生效日的候选会被跨过。
     */
    fun nextEpochDayAfter(lastEpochDay: Long, task: Task): Long? {
        val effective = task.repeatEffectiveEpochDay
        val end = task.repeatEndEpochDay
        val candidate = when (task.repeatMode) {
            RepeatRule.MODE_INTERVAL -> {
                val step = task.repeatIntervalDays.coerceIn(
                    RepeatRule.MIN_INTERVAL_DAYS,
                    RepeatRule.MAX_INTERVAL_DAYS
                )
                var day = lastEpochDay + step
                if (effective != null) {
                    while (day < effective) day += step
                }
                day
            }
            RepeatRule.MODE_WEEKLY -> {
                val weekdays = task.repeatWeekdays.takeIf { it in 1..RepeatRule.ALL_WEEKDAYS }
                    ?: RepeatRule.ALL_WEEKDAYS
                var day = lastEpochDay + 1
                if (effective != null && day < effective) day = effective
                var guard = 0
                while (!matchesWeekday(weekdays, LocalDate.ofEpochDay(day)) && guard < 14) {
                    day++
                    guard++
                }
                if (!matchesWeekday(weekdays, LocalDate.ofEpochDay(day))) return null
                day
            }
            else -> return null
        }
        if (end != null && candidate > end) return null
        return candidate
    }

    /**
     * 生成所有 `<= todayEpochDay` 的候选日期（不含 [lastEpochDay] 本身）。
     *
     * 返回按日期升序的列表；达到 [MAX_GENERATED_PER_RECONCILE] 时提前停止，下一次对账继续。
     */
    fun epochDaysThrough(
        lastEpochDay: Long,
        task: Task,
        todayEpochDay: Long
    ): List<Long> {
        if (!isRepeating(task)) return emptyList()
        val out = ArrayList<Long>()
        var last = lastEpochDay
        while (out.size < MAX_GENERATED_PER_RECONCILE) {
            val next = nextEpochDayAfter(last, task) ?: break
            if (next > todayEpochDay) break
            out += next
            last = next
        }
        return out
    }

    /**
     * 未来期的**纯预测**（提醒规划用，不落库）。
     *
     * - 只有有效重复任务才预测（[isEffectivelyRepeating]）。
     * - 已有行：从 `max(existingEpochDays)` 之后按期推算到 [throughEpochDay]（不补更早的过去日期）。
     * - 完全没有行：锚点 [anchorEpochDay]（无到期日回退 [todayEpochDay]）本身在范围内时先算第一期，再往后推算。
     * - 排除已有行日期（已有行优先，由调用方用行上的状态/时间）。
     * - 上限复用 [MAX_GENERATED_PER_RECONCILE]，防异常规则无限展开。
     */
    fun predictedEpochDays(
        task: Task,
        existingEpochDays: Set<Long>,
        throughEpochDay: Long,
        todayEpochDay: Long,
        zone: ZoneId
    ): List<Long> {
        if (!isEffectivelyRepeating(task)) return emptyList()
        val out = ArrayList<Long>()
        if (existingEpochDays.isNotEmpty()) {
            var last = existingEpochDays.max()
            while (out.size < MAX_GENERATED_PER_RECONCILE) {
                val next = nextEpochDayAfter(last, task) ?: break
                if (next > throughEpochDay) break
                if (next !in existingEpochDays) out += next
                last = next
            }
            return out
        }
        val anchor = anchorEpochDay(task, zone) ?: todayEpochDay
        if (anchor > throughEpochDay) return out
        out += anchor
        var last = anchor
        while (out.size < MAX_GENERATED_PER_RECONCILE) {
            val next = nextEpochDayAfter(last, task) ?: break
            if (next > throughEpochDay) break
            out += next
            last = next
        }
        return out
    }

    /**
     * 某个未来日期是否是**有效的预测期**（动作时 ensure 用，ToA §3）：
     * 必须晚于今天，且出现在 [predictedEpochDays] 里。已有行的日期不算预测期
     * （调用方应先处理「该期已有行」的情况）。
     */
    fun isValidPredictedOccurrence(
        task: Task,
        existingEpochDays: Set<Long>,
        epochDay: Long,
        todayEpochDay: Long,
        zone: ZoneId
    ): Boolean {
        if (epochDay <= todayEpochDay) return false
        if (epochDay in existingEpochDays) return false
        return epochDay in predictedEpochDays(
            task = task,
            existingEpochDays = existingEpochDays,
            throughEpochDay = epochDay,
            todayEpochDay = todayEpochDay,
            zone = zone
        )
    }

    // ---------------- 时间 ----------------

    /** 任务当前到期日（本地 epochDay）；没有日期时为 null。 */
    fun anchorEpochDay(task: Task, zone: ZoneId): Long? {
        val millis = task.dueAt ?: task.startAt ?: task.endAt ?: return null
        return epochDayOf(millis, zone)
    }

    fun epochDayOf(millis: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toEpochDay()

    /**
     * 某一期的到期时刻：该本地日期 + 当前任务到期时刻的本地时分。
     *
     * 任务没有 dueAt 时退回 startAt/endAt 的时分；都没有就取当天 00:00。
     */
    fun scheduledAt(epochDay: Long, task: Task, zone: ZoneId): Long {
        val date = LocalDate.ofEpochDay(epochDay)
        val anchor = task.dueAt ?: task.startAt ?: task.endAt
        val time = if (anchor == null) {
            java.time.LocalTime.MIDNIGHT
        } else {
            Instant.ofEpochMilli(anchor).atZone(zone).toLocalTime()
        }
        return date.atTime(time).atZone(zone).toInstant().toEpochMilli()
    }

    /**
     * 某一期的开始/结束时刻：保持与 dueAt 的相对偏移不变。
     *
     * 返回 null 表示该字段原本就没有值。
     */
    fun startAtFor(scheduledAt: Long, task: Task): Long? {
        val due = task.dueAt ?: return null
        val start = task.startAt ?: return null
        return scheduledAt + (start - due)
    }

    fun endAtFor(scheduledAt: Long, task: Task): Long? {
        val due = task.dueAt ?: return null
        val end = task.endAt ?: return null
        return scheduledAt + (end - due)
    }

    // ---------------- 状态/统计 ----------------

    fun isOverdue(occurrence: TaskOccurrence, todayEpochDay: Long): Boolean =
        occurrence.status == TaskOccurrence.STATUS_PENDING && occurrence.epochDay < todayEpochDay

    fun overdueCount(occurrences: List<TaskOccurrence>, todayEpochDay: Long): Int =
        occurrences.count { isOverdue(it, todayEpochDay) }

    fun pendingCount(occurrences: List<TaskOccurrence>): Int =
        occurrences.count { it.status == TaskOccurrence.STATUS_PENDING }

    /** 当前活动期 = 最早的 PENDING（可能早于今天）。 */
    fun activeOccurrence(occurrences: List<TaskOccurrence>): TaskOccurrence? =
        occurrences
            .filter { it.status == TaskOccurrence.STATUS_PENDING }
            .minByOrNull { it.epochDay }

    /** 最近一个 DONE（撤销完成时只撤销它）。 */
    fun latestDoneOccurrence(occurrences: List<TaskOccurrence>): TaskOccurrence? =
        occurrences
            .filter { it.status == TaskOccurrence.STATUS_DONE }
            .maxWithOrNull(compareBy<TaskOccurrence> { it.epochDay }.thenBy { it.doneAt ?: 0L })
}
