package app.quipo.desktop

import app.quipo.core.Merger
import app.quipo.core.RepeatRule
import app.quipo.core.Store
import app.quipo.core.TaskRepeatDraft
import app.quipo.core.TaskRepeatRules
import app.quipo.core.occurrenceEpochDay
import app.quipo.core.occurrenceStatus
import app.quipo.core.occurrenceTaskUuid
import app.quipo.core.rawRepeatMode
import app.quipo.core.repeatDraft
import java.time.LocalDate

/**
 * 重复日程 / 逾期体系的桌面 UI 纯逻辑（无 Compose、无线程依赖，可单测）。
 *
 * 口径与 Android 端一致：本地自然日 `epochDay < 今天` 才算逾期；
 * 规则快照失效（非生效字段非法 / 模式未知）的任务按 NONE 降级，不展示成重复。
 * 这里只做“读实体 + 计算标签/文案/草稿”，所有写入与归一由 `Store` / `TaskRepeatRules` 负责。
 */
object TaskRepeatUi {

    /** 与 [RepeatRule.ALL_WEEKDAYS] 对应：周一..周日（bit0..bit6）。 */
    val weekdayShortLabels = listOf("一", "二", "三", "四", "五", "六", "日")

    // ---------------- 读取实体（容错） ----------------

    /**
     * 实体的规则草稿。直接复用 TaskRepeatDraft 的字段读取（与引擎/同步投影同口径），
     * 非生效字段复位为默认值，避免把 INTERVAL 的陈旧 weekdays 等展示出来。
     */
    fun taskRepeatDraftOf(entity: Merger.Entity): TaskRepeatDraft {
        val raw = entity.repeatDraft()
        return TaskRepeatRules.normalizeDraft(
            raw.mode, raw.weekdays, raw.intervalDays, raw.endEpochDay, raw.autoSkipOverdue
        )
    }

    /** 是否真正在重复：模式受支持且生效字段合法（与引擎降级口径一致）。 */
    fun isRepeating(entity: Merger.Entity): Boolean {
        val raw = entity.repeatDraft()
        if (raw.mode != RepeatRule.MODE_WEEKLY && raw.mode != RepeatRule.MODE_INTERVAL) return false
        if (raw.mode == RepeatRule.MODE_WEEKLY && raw.weekdays !in 1..RepeatRule.ALL_WEEKDAYS) return false
        if (raw.mode == RepeatRule.MODE_INTERVAL &&
            raw.intervalDays !in RepeatRule.MIN_INTERVAL_DAYS..RepeatRule.MAX_INTERVAL_DAYS
        ) return false
        return true
    }

    /**
     * 卡片“是否仍在重复”的显示口径（只影响显示条件，不改重复规则/数据）。
     *
     * 与 Android `RepeatFormat.isRepeating`（`repeatMode != NONE`）以及 [hasRepeatHistory] 的
     * 原始模式判定一致：只要数据里声明了受支持的重复模式（WEEKLY/INTERVAL）就算仍在重复。
     * [isRepeating] / Store 的 `repeatMode()` 会把生效字段非法的记录降级成 NONE，
     * 那种记录如果按降级结果判断，就会误显示“另有 N 期”（这是停止重复后的提示）。
     * 未知模式仍按不重复处理（与 Store 的降级口径一致）。
     */
    fun isRepeatActive(entity: Merger.Entity): Boolean =
        entity.rawRepeatMode() == RepeatRule.MODE_WEEKLY || entity.rawRepeatMode() == RepeatRule.MODE_INTERVAL

    // ---------------- 规则摘要 ----------------

    fun formatDate(epochDay: Long): String = LocalDate.ofEpochDay(epochDay).toString()

    /** 周几摘要：全选 →「每天」，否则「每周一、三、五」。 */
    fun weekdaysSummary(weekdays: Int): String {
        if (weekdays and RepeatRule.ALL_WEEKDAYS == RepeatRule.ALL_WEEKDAYS) return "每天"
        val picked = weekdayShortLabels.filterIndexed { index, _ -> (weekdays shr index) and 1 == 1 }
        if (picked.isEmpty()) return "未选择星期"
        return "每周" + picked.joinToString("、")
    }

    /** 「每周一、三、五」/「每天」/「每 2 天」；非重复返回 null。 */
    fun ruleSummary(draft: TaskRepeatDraft): String? = when (draft.mode) {
        RepeatRule.MODE_WEEKLY -> weekdaysSummary(draft.weekdays)
        RepeatRule.MODE_INTERVAL -> "每 ${draft.intervalDays} 天"
        else -> null
    }

    fun ruleSummary(entity: Merger.Entity): String? =
        if (!isRepeating(entity)) null else ruleSummary(taskRepeatDraftOf(entity))

    /** 「永不结束」/「截止 2027-01-01」。 */
    fun endSummary(draft: TaskRepeatDraft): String =
        draft.endEpochDay?.let { "截止 ${formatDate(it)}" } ?: "永不结束"

    fun autoSkipSummary(draft: TaskRepeatDraft): String =
        if (draft.autoSkipOverdue) "逾期自动跳过" else "逾期不自动跳过"

    /** 详情页一行摘要：「每天 · 永不结束 · 逾期不自动跳过」；非重复返回 null。 */
    fun fullSummary(draft: TaskRepeatDraft): String? {
        val rule = ruleSummary(draft) ?: return null
        return listOf(rule, endSummary(draft), autoSkipSummary(draft)).joinToString(" · ")
    }

    fun fullSummary(entity: Merger.Entity): String? =
        if (!isRepeating(entity)) null else fullSummary(taskRepeatDraftOf(entity))

    // ---------------- 逾期 / 积压 ----------------

    /** 某任务（taskUuid）的 occurrence 计数。 */
    data class OccurrenceInfo(
        val pendingCount: Int = 0,
        val pendingOverdue: Int = 0,
        val hasOccurrences: Boolean = false,
    ) {
        companion object {
            val EMPTY = OccurrenceInfo()
        }
    }

    /** 一次算出所有任务的计数（按 taskUuid 分组）；传入全量 occurrences、today。 */
    fun occurrenceInfoMap(
        occurrences: List<Merger.Entity>,
        today: LocalDate,
    ): Map<String, OccurrenceInfo> {
        if (occurrences.isEmpty()) return emptyMap()
        val todayEpochDay = today.toEpochDay()
        return occurrences.groupBy { it.occurrenceTaskUuid() }.mapValues { (_, mine) ->
            val pending = mine.filter { it.occurrenceStatus() == RepeatRule.STATUS_PENDING }
            OccurrenceInfo(
                pendingCount = pending.size,
                pendingOverdue = pending.count { it.occurrenceEpochDay() < todayEpochDay },
                hasOccurrences = true,
            )
        }
    }

    fun occurrenceInfoOf(taskId: String, map: Map<String, OccurrenceInfo>): OccurrenceInfo =
        map[taskId] ?: OccurrenceInfo.EMPTY

    /**
     * 是否存在重复任务或 occurrence 历史（删除/停止确认用）。
     *
     * 口径：只要数据里声明过非 NONE 的 repeatMode（即使生效字段非法、已被 UI/引擎降级为 NONE），
     * 或曾经落过 occurrence 行（含已停止后的历史），都算“有重复历史”，确认文案要按整系列提示。
     */
    fun hasRepeatHistory(entity: Merger.Entity, info: OccurrenceInfo): Boolean =
        entity.rawRepeatMode() != RepeatRule.MODE_NONE || info.hasOccurrences

    /** 自然日逾期天数：到期本地日期早于 today 才算（dueAt 的本地日期）。 */
    fun overdueDays(dueAt: Long?, today: LocalDate, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Int {
        if (dueAt == null) return 0
        val due = java.time.Instant.ofEpochMilli(dueAt).atZone(zone).toLocalDate()
        return (today.toEpochDay() - due.toEpochDay()).toInt().coerceAtLeast(0)
    }

    /** 任务卡逾期天数：已完成（及其刻）或日期未到 → 0；重复任务以活动 occurrence 的 `dueAt` 为准。 */
    fun overdueDaysOf(task: Merger.Entity, today: LocalDate, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Int {
        if (isDone(task)) return 0
        return overdueDays((task.data["dueAt"] as? Number)?.toLong(), today, zone)
    }

    fun overdueLabel(days: Int): String? = if (days > 0) "已逾期 $days 天" else null

    /** 积压标签：只在超过 1 个逾期未完成期数时显示。 */
    fun backlogLabel(pendingOverdue: Int): String? =
        if (pendingOverdue > 1) "积压 $pendingOverdue 次" else null

    /** 详情页：「待完成 N 次 · 逾期积压 M 次」（M 为 0 时省略后半句）；没有历史返回 null。 */
    fun occurrenceSummary(info: OccurrenceInfo): String? {
        if (!info.hasOccurrences) return null
        return if (info.pendingOverdue > 0) {
            "待完成 ${info.pendingCount} 次 · 逾期积压 ${info.pendingOverdue} 次"
        } else {
            "待完成 ${info.pendingCount} 次"
        }
    }

    // ---------------- 编辑草稿 ----------------

    /** 星期圆点开关（index 0 = 周一）。 */
    fun toggleWeekday(weekdays: Int, index: Int): Int {
        val bit = 1 shl index
        return if (weekdays and bit != 0) weekdays and bit.inv() else weekdays or bit
    }

    /** 草稿 → 保存用 [TaskRepeatDraft]：先按生效模式校验，再归一非生效字段。 */
    fun toSaveDraft(draft: TaskRepeatDraft): TaskRepeatDraft =
        TaskRepeatRules.normalizeDraft(
            draft.mode, draft.weekdays, draft.intervalDays, draft.endEpochDay, draft.autoSkipOverdue
        )

    /**
     * 保存前校验（纯函数）：null = 合法。
     *
     * @param today 今天（本地日期）
     * @param dueAt 表单里当前到期时间（可为空：无到期日时锚点回退今天）
     * @param existing 正在编辑的原任务（新建为 null）
     * @param existingActiveEpochDay 原任务当前活动 occurrence 的 epochDay（无则 null）
     * @param parsedEnd 表单解析出的截止日期；解析失败时由调用方直接报错
     */
    fun draftSaveError(
        draft: TaskRepeatDraft,
        today: LocalDate,
        dueAt: Long?,
        existing: Merger.Entity?,
        existingActiveEpochDay: Long?,
        parsedEnd: LocalDate?,
        zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
    ): String? {
        if (draft.mode == RepeatRule.MODE_NONE) return null
        if (draft.mode != RepeatRule.MODE_WEEKLY && draft.mode != RepeatRule.MODE_INTERVAL) {
            return "请选择重复方式"
        }
        if (draft.mode == RepeatRule.MODE_WEEKLY && draft.weekdays and RepeatRule.ALL_WEEKDAYS == 0) {
            return "每周重复至少要选择一天"
        }
        if (draft.mode == RepeatRule.MODE_INTERVAL &&
            draft.intervalDays !in RepeatRule.MIN_INTERVAL_DAYS..RepeatRule.MAX_INTERVAL_DAYS
        ) {
            return "间隔天数应在 ${RepeatRule.MIN_INTERVAL_DAYS}–${RepeatRule.MAX_INTERVAL_DAYS} 天"
        }
        val end = draft.endEpochDay
        if (end != null && parsedEnd == null) return "截止日期格式不对"
        // 保存后生效日 = 今天（开启/改规则/改日期都会重锚）；截止日不得早于生效日与当前活动期。
        val anchor = TaskRepeatRules.anchorEpochDay(
            dueAt = dueAt,
            startAt = null,
            endAt = null,
            zone = zone,
            todayEpochDay = today.toEpochDay(),
        )
        val active = if (existing != null && isRepeating(existing)) {
            // 已生成行且日期没改：仍以现有活动期为准；其余情况取放回 today 的较大值（保守）。
            maxOf(anchor, existingActiveEpochDay ?: Long.MIN_VALUE)
        } else {
            anchor
        }
        return TaskRepeatRules.validationError(
            mode = draft.mode,
            weekdays = draft.weekdays,
            intervalDays = draft.intervalDays,
            endEpochDay = end,
            effectiveEpochDay = today.toEpochDay(),
            activeEpochDay = active,
            todayEpochDay = today.toEpochDay(),
        )
    }

    /**
     * 第一期预览文案：「第一期：2026-12-20（今天）」/「...（明天）」/「...（3 天后）」/「...（已过 N 天，作为首期锚点）」。
     */
    fun firstPeriodPreview(draft: TaskRepeatDraft, anchorEpochDay: Long, todayEpochDay: Long): String? {
        if (draft.mode == RepeatRule.MODE_NONE) return null
        val date = LocalDate.ofEpochDay(anchorEpochDay)
        val diff = anchorEpochDay - todayEpochDay
        val rel = when {
            diff == 0L -> "今天"
            diff == 1L -> "明天"
            diff == -1L -> "昨天"
            diff > 1L -> "$diff 天后"
            else -> "${-diff} 天前"
        }
        val note = if (diff < 0) {
            "（已过 ${-diff} 天，作为首期锚点，按原日期起算）"
        } else {
            "（$rel）"
        }
        return "第一期：$date$note"
    }

    // ---------------- 确认 / 弹窗文案 ----------------

    /** 完成当前期后是否弹积压询问。 */
    fun shouldPromptBacklog(overdueOthers: Int): Boolean = overdueOthers > 0

    /** 完成积压弹窗正文（本次已完成；还有 N 次逾期未完成，是否全部跳过？）。 */
    fun backlogPromptText(overdueOthers: Int): String =
        "本次已完成。还有 $overdueOthers 次逾期未完成，是否全部跳过？"

    fun backlogKeepText(): String = "暂不跳过"

    fun backlogSkipText(): String = "全部跳过"

    /** 全部跳过后的 toast（实际跳过数由 Store 返回）。 */
    fun backlogSkippedToast(skipped: Int): String =
        if (skipped > 0) "已跳过 $skipped 次逾期" else "没有需要跳过的逾期"

    /**
     * 停止重复确认正文（后续3 最小改法）：保留当前最早一期与今天/已存在的未来待完成期，
     * 只跳过今天之前的额外逾期积压，历史保留。
     * 不按逾期数描述条数（实际条数以 Store 返回的 skippedBacklog 为准）。
     */
    fun stopRepeatConfirmText(title: String): String =
        "确认停止「$title」的重复？\n\n" +
            "· 保留当前最早一期为普通任务（含早先逾期的一期）；\n" +
            "· 今天及已经存在的未来待完成期都保留，不会跳过；\n" +
            "· 只跳过今天之前的额外逾期积压，不再提醒；\n" +
            "· 已完成的重复历史保留，不会删除；\n" +
            "· 之后不会再生成新的一期。"

    fun stopRepeatConfirmButton(): String = "确认停止重复"

    fun stopRepeatCancelButton(): String = "取消"

    /** 停止重复时预计会跳过的期数：今天之前的额外 PENDING（最早期一期与今天/未来期保留）。 */
    fun stopSkippedCount(pendingCount: Int, pendingTodayOrFuture: Int): Int =
        (pendingCount - 1 - pendingTodayOrFuture).coerceAtLeast(0)

    /** 停止重复后的 toast：用实际 skippedBacklog。 */
    fun stopRepeatToast(skipped: Int): String =
        if (skipped > 0) "已停止重复（跳过 $skipped 次待完成期）" else "已停止重复"

    /** 停止后列表提示（已停止但有保留的待完成期 → 仍显示 待完成 N 次，不显示积压红标）。 */
    fun stoppedOccurrenceSummary(info: OccurrenceInfo): String? {
        if (!info.hasOccurrences) return null
        return "待完成 ${info.pendingCount} 次 · 已停止重复（历史保留）"
    }

    /** 子任务提示行：有子任务才显示（D6）。 */
    fun subtaskLine(count: Int): String? =
        if (count > 0) "此日程含 $count 个子任务，将一并移入回收站，恢复时一并恢复。" else null

    /** 详情页 / 编辑器删除确认正文。[subtaskCount] > 0 时追加子任务数量提示。 */
    fun deleteConfirmText(title: String, hasRepeatHistory: Boolean, subtaskCount: Int = 0): String {
        val base = "「$title」将移入回收站，${Store.TRASH_RETENTION_DAYS} 天内可恢复。"
        val repeatLine = if (hasRepeatHistory) {
            "\n\n该日程包含重复历史：整个重复系列与全部历史期会一起移入回收站，${Store.TRASH_RETENTION_DAYS} 天内可整系列恢复。"
        } else ""
        val subLine = subtaskLine(subtaskCount)?.let { "\n\n$it" } ?: ""
        return base + repeatLine + subLine
    }

    /** 批量删除对话框正文。[hasRepeat] = 所选任务里至少有一个重复任务或有 occurrence 历史；[subtaskCount] 为子任务总数。 */
    fun batchDeleteConfirmText(count: Int, hasRepeat: Boolean, subtaskCount: Int = 0): String {
        val base = "选中的 $count 项日程将移入回收站，整批 ${Store.TRASH_RETENTION_DAYS} 天内可恢复。"
        val repeatLine = if (hasRepeat) {
            "\n\n其中包含重复日程：整系列与全部重复历史会一并移入回收站。"
        } else ""
        val subLine = subtaskLine(subtaskCount)?.let { "\n\n$it" } ?: ""
        return base + repeatLine + subLine
    }

    fun deleteDialogTitle(hasRepeat: Boolean): String =
        if (hasRepeat) "删除重复日程？" else "删除日程？"

    fun deleteConfirmButton(hasRepeat: Boolean): String =
        if (hasRepeat) "删除整系列" else "删除"

    fun deleteCancelButton(): String = "取消"

    /** 批量操作条下拉项里的删除提示；[hasRepeat] 时补充整系列说明，[subtaskCount] > 0 时补充子任务数。 */
    fun batchDeleteMenuItemText(count: Int, hasRepeat: Boolean, subtaskCount: Int = 0): String {
        val base = if (hasRepeat) {
            "删除所选 $count 项（含重复日程，整系列移入回收站）？"
        } else {
            "删除所选 $count 项（移入回收站）？"
        }
        val sub = if (subtaskCount > 0) "（含 $subtaskCount 个子任务）" else ""
        return base + sub
    }
}
