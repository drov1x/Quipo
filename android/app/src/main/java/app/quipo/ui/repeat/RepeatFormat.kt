package app.quipo.ui.repeat

import app.quipo.data.RepeatRule
import app.quipo.data.Task
import app.quipo.data.TaskOccurrence
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * 重复日程 UI 的纯函数：规则摘要、逾期天数/标签、编辑草稿与校验、删除/停止确认文案。
 *
 * 全部无 Compose / 无 Android 依赖，JVM 单测见 `app/src/test/java/app/quipo/ui/RepeatFormatTest.kt`。
 * 日期口径与核心 `domain/RepeatRules.kt` 一致：本地自然日（epochDay），不按当天时刻判断逾期。
 */

/** 任务卡上需要的重复/逾期附加信息（由 ScheduleApp 从 occurrence 列表算好后下发）。 */
data class RepeatCardInfo(
    /** 当前仍 PENDING 的期数。 */
    val pendingCount: Int = 0,
    /** PENDING 且日期早于今天的期数（= 积压）。 */
    val pendingOverdue: Int = 0,
    /** 是否存在 occurrence 历史（含已停止重复的任务）。 */
    val hasOccurrences: Boolean = false
) {
    companion object {
        val EMPTY = RepeatCardInfo()
    }
}

/** 编辑页的重复草稿：与 [Task] 的重复字段一一对应，外加一个总开关。 */
data class RepeatDraft(
    val enabled: Boolean = false,
    val mode: String = RepeatRule.MODE_WEEKLY,
    val weekdays: Int = RepeatRule.ALL_WEEKDAYS,
    val intervalDays: Int = 2,
    val endEpochDay: Long? = null,
    val autoSkipOverdue: Boolean = false
)

object RepeatFormat {

    /** 周一..周日（与 bit0..bit6 对应）的单字标签。 */
    val weekdayShortLabels = listOf("一", "二", "三", "四", "五", "六", "日")

    private val weekdayNames = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

    val minIntervalDays: Int = RepeatRule.MIN_INTERVAL_DAYS
    val maxIntervalDays: Int = RepeatRule.MAX_INTERVAL_DAYS

    fun epochDayOf(date: LocalDate): Long = date.toEpochDay()

    fun epochDayOf(millis: Long, zone: ZoneId = ZoneId.systemDefault()): Long =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toEpochDay()

    fun dateOfEpochDay(epochDay: Long): LocalDate = LocalDate.ofEpochDay(epochDay)

    /** yyyy-MM-dd（避免依赖 Android 的日期格式化）。 */
    fun formatDate(epochDay: Long): String = LocalDate.ofEpochDay(epochDay).toString()

    fun formatDateOfMillis(millis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toString()

    // ---------------- 规则摘要 ----------------

    /** 周几摘要：全选 →「每天」，否则「每周一、三、五」。 */
    fun weekdaysSummary(weekdays: Int): String {
        if (weekdays and RepeatRule.ALL_WEEKDAYS == RepeatRule.ALL_WEEKDAYS) return "每天"
        val picked = weekdayShortLabels
            .filterIndexed { index, _ -> (weekdays shr index) and 1 == 1 }
        if (picked.isEmpty()) return "未选择星期"
        return "每周" + picked.joinToString("、")
    }

    /** 「每周一、三、五」/「每 2 天」；非重复返回 null。 */
    fun ruleSummary(task: Task): String? = when (task.repeatMode) {
        RepeatRule.MODE_WEEKLY -> weekdaysSummary(task.repeatWeekdays)
        RepeatRule.MODE_INTERVAL -> "每 ${task.repeatIntervalDays} 天"
        else -> null
    }

    /** 「永不结束」/「截止 2027-01-01」。 */
    fun endSummary(task: Task): String =
        task.repeatEndEpochDay?.let { "截止 ${formatDate(it)}" } ?: "永不结束"

    fun autoSkipSummary(task: Task): String =
        if (task.repeatAutoSkipOverdue) "逾期自动跳过" else "逾期不自动跳过"

    /** 详情页一行摘要：「每 2 天 · 永不结束 · 逾期不自动跳过」；非重复返回 null。 */
    fun fullSummary(task: Task): String? {
        val rule = ruleSummary(task) ?: return null
        return listOf(rule, endSummary(task), autoSkipSummary(task)).joinToString(" · ")
    }

    // ---------------- 逾期 / 积压 ----------------

    /**
     * 已逾期自然日数：到期本地日期早于 [today] 才算，跨天按日期差。
     *
     * 无到期时间或未逾期返回 0。
     */
    fun overdueDays(
        dueAt: Long?,
        today: LocalDate,
        zone: ZoneId = ZoneId.systemDefault()
    ): Int {
        if (dueAt == null) return 0
        val due = epochDayOf(dueAt, zone)
        val diff = today.toEpochDay() - due
        return if (diff > 0) diff.toInt() else 0
    }

    /** 任务卡逾期标签；[task] 已完成（或没有到期时间）时返回 null。 */
    fun overdueLabel(
        task: Task,
        today: LocalDate,
        zone: ZoneId = ZoneId.systemDefault()
    ): String? {
        if (task.done) return null
        val days = overdueDays(task.dueAt, today, zone)
        return if (days > 0) "已逾期 $days 天" else null
    }

    /** 积压标签：只在超过 1 个逾期未完成期数时显示。 */
    fun backlogLabel(pendingOverdue: Int): String? =
        if (pendingOverdue > 1) "积压 $pendingOverdue 次" else null

    /**
     * 停止重复后仍保留多个待完成期时的提示。
     *
     * 列表/卡片只展示最早一期（任务行镜像），其余已保留的今天/未来期要等前一期完成后
     * 才会依次出现；这里明确告诉用户“另有 N 期”，避免误以为被丢弃。
     */
    fun retainedPendingLabel(info: RepeatCardInfo): String? =
        if (info.pendingCount > 1) "另有 ${info.pendingCount - 1} 期待完成" else null

    /** 从某任务的 occurrence 列表算卡片信息（调用方传入全量，这里按 taskId 过滤）。 */
    fun cardInfo(
        task: Task,
        occurrences: List<TaskOccurrence>,
        today: LocalDate
    ): RepeatCardInfo = cardInfoMap(occurrences.filter { it.taskId == task.id }, today)[task.id]
        ?: RepeatCardInfo.EMPTY

    /** 一次算出所有任务的卡片信息（ScheduleApp 统一下发，避免每张卡重复过滤）。 */
    fun cardInfoMap(
        occurrences: List<TaskOccurrence>,
        today: LocalDate
    ): Map<Long, RepeatCardInfo> {
        val todayEpochDay = today.toEpochDay()
        return occurrences.groupBy { it.taskId }.mapValues { (_, mine) ->
            val pending = mine.filter { it.status == TaskOccurrence.STATUS_PENDING }
            RepeatCardInfo(
                pendingCount = pending.size,
                pendingOverdue = pending.count { it.epochDay < todayEpochDay },
                hasOccurrences = true
            )
        }
    }

    /** 详情页：「待完成 N 次 · 逾期积压 M 次」（M 为 0 时省略后半句）。 */
    fun occurrenceSummary(info: RepeatCardInfo): String {
        if (!info.hasOccurrences) return "暂无重复记录"
        return if (info.pendingOverdue > 0) {
            "待完成 ${info.pendingCount} 次 · 逾期积压 ${info.pendingOverdue} 次"
        } else {
            "待完成 ${info.pendingCount} 次"
        }
    }

    // ---------------- 编辑草稿 ----------------

    /** 现有任务的重复字段 → 草稿；非重复任务给默认值（每周、全选、每 2 天、永不结束、不自动跳过）。 */
    fun draftOf(task: Task?): RepeatDraft {
        if (task == null) return RepeatDraft()
        val repeating = task.repeatMode != RepeatRule.MODE_NONE
        return RepeatDraft(
            enabled = repeating,
            mode = if (repeating) task.repeatMode else RepeatRule.MODE_WEEKLY,
            weekdays = if (repeating) task.repeatWeekdays else RepeatRule.ALL_WEEKDAYS,
            intervalDays = if (repeating) task.repeatIntervalDays else 2,
            endEpochDay = if (repeating) task.repeatEndEpochDay else null,
            autoSkipOverdue = repeating && task.repeatAutoSkipOverdue
        )
    }

    /** 切换某个星期（index 0 = 周一）。 */
    fun toggleWeekday(weekdays: Int, index: Int): Int {
        val bit = 1 shl index
        return if (weekdays and bit != 0) weekdays and bit.inv() else weekdays or bit
    }

    /**
     * 把草稿写回任务：关闭重复时复位规则字段（与核心 `RepeatRules.cleared` 语义一致，不碰 occurrence 历史）。
     *
     * [effectiveEpochDay] 只在「新开启或规则变化」时传今天：重新锚定后续生成；
     * 规则没变则保留原生效日，避免每次保存都重新锚定。
     */
    fun applyDraft(
        task: Task,
        draft: RepeatDraft,
        todayEpochDay: Long
    ): Task {
        if (!draft.enabled) {
            return task.copy(
                repeatMode = RepeatRule.MODE_NONE,
                repeatWeekdays = RepeatRule.ALL_WEEKDAYS,
                repeatIntervalDays = 2,
                repeatEndEpochDay = null,
                repeatEffectiveEpochDay = null,
                repeatAutoSkipOverdue = false
            )
        }
        val ruleChanged = !RepeatFormat.isRepeating(task) ||
            task.repeatMode != draft.mode ||
            (draft.mode == RepeatRule.MODE_WEEKLY && task.repeatWeekdays != draft.weekdays) ||
            (draft.mode == RepeatRule.MODE_INTERVAL && task.repeatIntervalDays != draft.intervalDays)
        return task.copy(
            repeatMode = draft.mode,
            repeatWeekdays = draft.weekdays,
            repeatIntervalDays = draft.intervalDays,
            repeatEndEpochDay = draft.endEpochDay,
            repeatEffectiveEpochDay = if (ruleChanged) todayEpochDay else task.repeatEffectiveEpochDay,
            repeatAutoSkipOverdue = draft.autoSkipOverdue
        )
    }

    fun isRepeating(task: Task): Boolean = task.repeatMode != RepeatRule.MODE_NONE

    /**
     * 保存后核心是否会重新锚定生效日（= 今天）。
     *
     * 与 `TaskRepository.save` 的 `rulesTouched` 判定保持一致：规则字段/日期变化或原本就不是重复任务时，
     * `repeatEffectiveEpochDay` 会被写成今天。此时截止日期还必须 ≥ 今天，否则核心会拒绝保存。
     */
    fun willReanchor(existing: Task?, draft: RepeatDraft, dueAt: Long?): Boolean {
        if (!draft.enabled) return false
        if (existing == null || !isRepeating(existing) || existing.repeatEffectiveEpochDay == null) {
            return true
        }
        return existing.repeatMode != draft.mode ||
            (draft.mode == RepeatRule.MODE_WEEKLY && existing.repeatWeekdays != draft.weekdays) ||
            (draft.mode == RepeatRule.MODE_INTERVAL && existing.repeatIntervalDays != draft.intervalDays) ||
            existing.repeatEndEpochDay != draft.endEpochDay ||
            existing.dueAt != dueAt
    }

    /** 校验截止日期时的下界：会重新锚定时取「当前期日期」和「今天」的较大者。 */
    fun validationAnchor(
        anchorEpochDay: Long,
        todayEpochDay: Long,
        reanchor: Boolean
    ): Long = if (reanchor) maxOf(anchorEpochDay, todayEpochDay) else anchorEpochDay

    /** 保存时是否等价于「停止重复」（原来是重复、现在关掉了）。 */
    fun turnsRepeatOff(existing: Task?, updated: Task): Boolean =
        existing != null && isRepeating(existing) && !isRepeating(updated)

    /**
     * 编辑页保存前的重复校验；null = 合法。
     *
     * [anchorEpochDay] 是当前活动期（或当前 due）的本地日期：截止日期不得早于它。
     */
    fun validationError(
        draft: RepeatDraft,
        anchorEpochDay: Long?
    ): String? {
        if (!draft.enabled) return null
        if (draft.mode !in RepeatRule.MODES || draft.mode == RepeatRule.MODE_NONE) {
            return "请选择重复方式"
        }
        if (draft.mode == RepeatRule.MODE_WEEKLY && draft.weekdays and RepeatRule.ALL_WEEKDAYS == 0) {
            return "每周重复至少要选择一天"
        }
        // 按当前模式只校验生效字段（ToA §2.1）：切到每周时不因隐藏的间隔值误拦，反之亦然。
        if (draft.mode == RepeatRule.MODE_INTERVAL &&
            draft.intervalDays !in minIntervalDays..maxIntervalDays
        ) {
            return "间隔天数应在 $minIntervalDays–$maxIntervalDays 天"
        }
        val end = draft.endEpochDay
        if (end != null && anchorEpochDay != null && end < anchorEpochDay) {
            return "截止日期不能早于当前日程日期"
        }
        return null
    }

    // ---------------- 确认文案 ----------------

    /**
     * 删除确认正文：移入本机回收站，30 天内可恢复；有子任务时给出数量提示（D4/D6）。
     *
     * [subtaskCount] 为 0 时不显示子任务行。
     */
    fun deleteConfirmText(
        task: Task,
        hasOccurrenceHistory: Boolean,
        subtaskCount: Int = 0
    ): String = buildString {
        append("「${task.title}」将移入回收站，可在 30 天内恢复。")
        if (subtaskCount > 0) {
            append("\n此日程含 $subtaskCount 个子任务，将一并移入，恢复时一并恢复。")
        }
        if (isRepeating(task) || hasOccurrenceHistory) {
            append("\n该重复日程的全部重复记录也会一并移入回收站。")
        }
    }

    /**
     * 批量删除确认正文；[hasRepeat] 表示所选里至少有一个重复任务或有 occurrence 历史，
     * [subtaskCount] 是所选任务的子任务总数（0 不显示）。
     */
    fun batchDeleteConfirmText(
        count: Int,
        hasRepeat: Boolean,
        subtaskCount: Int = 0
    ): String = buildString {
        append("选中的 $count 项日程将移入回收站，可在 30 天内恢复。")
        if (subtaskCount > 0) {
            append("\n共含 $subtaskCount 个子任务，将一并移入，恢复时一并恢复。")
        }
        if (hasRepeat) {
            append("\n其中重复日程的全部重复记录也会一并移入回收站。")
        }
    }

    /**
     * 停止重复时实际会被跳过的期数（最小改法）：只跳过早于今天的多余逾期积压，
     * 保留最早期、今天及已物化存在的未来 PENDING。没有多余积压时为 0。
     */
    fun stopSkipCount(info: RepeatCardInfo): Int = (info.pendingOverdue - 1).coerceAtLeast(0)

    /**
     * 停止重复确认文案（详情页「停止重复」与编辑页关闭重复共用，ToA §2.5）：
     * 说明后续不再重复、保留今天及已存在的未来待完成期、只跳过多余逾期积压、历史保留。
     */
    fun stopRepeatConfirmText(task: Task, info: RepeatCardInfo): String {
        val skipped = stopSkipCount(info)
        val body = when {
            skipped > 0 ->
                "· 当前最早一期「${task.title}」保留为普通任务；\n" +
                    "· 今天及已存在的未来待完成期保留；\n" +
                    "· 另有 $skipped 次更早的逾期积压会跳过；\n"

            info.pendingCount > 0 ->
                "· 当前待完成期「${task.title}」保留为普通任务；\n" +
                    "· 今天及已存在的未来待完成期都保留为待完成；\n" +
                    "· 没有多余的逾期积压需要跳过；\n"

            else -> "· 已没有待完成期，只停止后续生成；\n"
        }
        return "停止后不会再生成新的重复：\n" +
            body +
            "· 历史记录保留，不会被删除。"
    }

    /**
     * 停止重复后的 Toast 文案：[skipped] 为实际返回的跳过数，null 表示操作失败/无结果。
     */
    fun stopRepeatToastText(skipped: Int?): String = when {
        skipped == null -> "停止重复失败"
        skipped > 0 -> "已停止重复，已跳过 $skipped 次未完成项"
        else -> "已停止重复"
    }

    /** 完成重复任务后询问是否跳过积压（[overdueOthers] 为除本次外的逾期数）。 */
    fun backlogPromptText(overdueOthers: Int): String =
        "本次已完成。还有 $overdueOthers 次逾期未完成，是否全部跳过？"
}
