package app.quipo.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/**
 * 重复日程：常量 / DTO / 纯规则 / 实体读取扩展。
 *
 * 契约：与 Android 端的重复日程实现保持一致。
 * 本文件不碰数据库、不依赖 Android，时间/时区全部由调用方注入，方便单测。
 */

/** 重复规则相关的枚举常量（存库/同步的字符串值与 Android 一致）。 */
object RepeatRule {
    const val MODE_NONE = "NONE"
    const val MODE_WEEKLY = "WEEKLY"
    const val MODE_INTERVAL = "INTERVAL"
    val MODES = setOf(MODE_NONE, MODE_WEEKLY, MODE_INTERVAL)

    /** 周一 = bit0 … 周日 = bit6。 */
    const val ALL_WEEKDAYS = 127
    const val DEFAULT_INTERVAL_DAYS = 2
    const val MIN_INTERVAL_DAYS = 1
    const val MAX_INTERVAL_DAYS = 90

    const val STATUS_PENDING = "PENDING"
    const val STATUS_DONE = "DONE"
    const val STATUS_SKIPPED = "SKIPPED"
    val STATUSES = setOf(STATUS_PENDING, STATUS_DONE, STATUS_SKIPPED)

    /** 同步实体类型 / 合成 id 分隔符。 */
    const val ENTITY_TYPE = "task_occurrence"
    const val OCCURRENCE_ID_SEPARATOR = "@"
}

/** 完成当前期后，对其它逾期 PENDING 的处理方式。 */
enum class RepeatBacklogAction { KEEP, SKIP }

/**
 * UI/创建/更新时的完整重复草稿；`null` 表示“不改重复字段”。
 *
 * 按模式归一（[TaskRepeatRules.normalizeDraft]）：WEEKLY 的 intervalDays=2、INTERVAL 的 weekdays=127、
 * NONE 全部复位；`repeatEffectiveEpochDay` 不在这里（由 Store 按触发条件注入本地今天或保留旧值）。
 */
data class TaskRepeatDraft(
    val mode: String = RepeatRule.MODE_NONE,
    val weekdays: Int = RepeatRule.ALL_WEEKDAYS,
    val intervalDays: Int = RepeatRule.DEFAULT_INTERVAL_DAYS,
    val endEpochDay: Long? = null,
    val autoSkipOverdue: Boolean = false,
)

/** 对账结果。[generated] 只算本轮新生成的 ≤ 今天的行（不含“无历史补锚点”的兜底）。 */
data class RepeatReconcileResult(
    val generated: Int = 0,
    val skipped: Int = 0,
    val updatedTasks: Int = 0,
) {
    val changed: Boolean get() = generated > 0 || skipped > 0 || updatedTasks > 0

    companion object {
        val NONE = RepeatReconcileResult()
    }
}

/** 停止重复的结果。 */
data class RepeatStopResult(
    /** 写后从投影重新读出的任务实体（clear 后）。 */
    val entity: Merger.Entity,
    /** 本次被标 SKIPPED 的 PENDING 数（只含今天之前的额外积压；不含保留期）。 */
    val skippedBacklog: Int,
    /** 保留的最早 PENDING（没有 PENDING 时为 null）；今天/未来已存在的 PENDING 也会保留。 */
    val keptOccurrence: Merger.Entity?,
    /** 调用时任务已经不是重复状态（非重复/已停止/非法降级）：幂等无写入。 */
    val alreadyStopped: Boolean,
)

/**
 * 重复日程纯规则（日期展开 / 校验 / 归一 / 时间换算 / 状态判定）。
 *
 * - 当前这一期是第 1 期（锚点）；之后每一期都严格晚于上一期；
 * - `INTERVAL` = 上一期 + N 天，跨过 [effectiveEpochDay] 之前的步点（不早于生效日）；
 * - `WEEKLY` 取 [weekdays] 位图（周一 = bit0），从 `max(last+1, effective)` 起找命中星期；
 * - 不超过 [endEpochDay]（含当天）；`limitEpochDay` 默认今天，提醒预测可传未来日期；
 * - 时间部分沿用任务 `dueAt ?: startAt ?: endAt` 的本地时分（全无则 00:00）。
 *
 * 非法规则降级：`repeatMode` 未知 → 不重复；生效字段非法 → [normalizeDraft] 复位为安全默认值，
 * 引擎/读投影按 NONE 降级（保留原始数据，不崩溃）。
 */
object TaskRepeatRules {

    /** 单次展开最多返回多少期，防止规则异常（如 interval=1 + 多年未打开）卡死主流程。 */
    const val MAX_GENERATED_PER_RECONCILE = 3660

    const val MAX_WEEKDAYS = RepeatRule.ALL_WEEKDAYS

    // ---------------- 模式/整数字段解析（容错，供读取/同步/备份） ----------------

    /** 原始 mode 是否为受支持的重复模式（未知/缺失 → NONE）。 */
    fun safeMode(raw: Any?): String {
        val s = raw as? String ?: return RepeatRule.MODE_NONE
        return if (s in RepeatRule.MODES) s else RepeatRule.MODE_NONE
    }

    /**
     * `repeatWeekdays`（读取容错）：缺省/非法 → 默认 127。
     * 只用于非生效字段或缺省兜底；生效字段是否合法请用 [weekdaysValid] 判断（非法应整体按 NONE 降级）。
     */
    fun safeWeekdays(raw: Any?): Int {
        val n = wholeNumber(raw) ?: return RepeatRule.ALL_WEEKDAYS
        return if (n in 1..RepeatRule.ALL_WEEKDAYS) n.toInt() else RepeatRule.ALL_WEEKDAYS
    }

    /** 生效的 WEEKLY `repeatWeekdays` 是否合法：必须存在且为 1..127 的整数。 */
    fun weekdaysValid(raw: Any?): Boolean {
        val n = wholeNumber(raw) ?: return false
        return n in 1..RepeatRule.ALL_WEEKDAYS
    }

    /**
     * `repeatIntervalDays`（读取容错）：缺省/非法 → 默认 2。
     * 只用于非生效字段或缺省兜底；生效字段是否合法请用 [intervalValid] 判断（非法应整体按 NONE 降级）。
     */
    fun safeIntervalDays(raw: Any?): Int {
        val n = wholeNumber(raw) ?: return RepeatRule.DEFAULT_INTERVAL_DAYS
        return if (n in RepeatRule.MIN_INTERVAL_DAYS.toLong()..RepeatRule.MAX_INTERVAL_DAYS.toLong()) {
            n.toInt()
        } else {
            RepeatRule.DEFAULT_INTERVAL_DAYS
        }
    }

    /** 生效的 INTERVAL `repeatIntervalDays` 是否合法：必须存在且为 1..90 的整数。 */
    fun intervalValid(raw: Any?): Boolean {
        val n = wholeNumber(raw) ?: return false
        return n in RepeatRule.MIN_INTERVAL_DAYS.toLong()..RepeatRule.MAX_INTERVAL_DAYS.toLong()
    }

    /**
     * 读取/同步/备份时的“生效模式”解析（ToA §2.1）：
     * - `repeatMode` 缺失/未知 → NONE；
     * - `WEEKLY` 只校验 `repeatWeekdays` 是否为 1..127 的整数（非法或缺省 → NONE 降级）；
     * - `INTERVAL` 只校验 `repeatIntervalDays` 是否为 1..90 的整数（非法或缺省 → NONE 降级）；
     * - 非生效字段（连同其类型异常）一律忽略，不影响降级结果。
     *
     * 降级只影响引擎/统计/提醒/读投影的生效值，不修改原始数据、不拒收、不崩溃。
     * 写端校验仍由 [validationError] 负责（非法输入抛错给调用方）。
     */
    fun effectiveMode(data: Map<String, Any?>): String {
        val raw = data["repeatMode"]
        if (raw !is String) return RepeatRule.MODE_NONE
        return when (raw) {
            RepeatRule.MODE_WEEKLY -> if (weekdaysValid(data["repeatWeekdays"])) RepeatRule.MODE_WEEKLY else RepeatRule.MODE_NONE
            RepeatRule.MODE_INTERVAL -> if (intervalValid(data["repeatIntervalDays"])) RepeatRule.MODE_INTERVAL else RepeatRule.MODE_NONE
            else -> RepeatRule.MODE_NONE
        }
    }

    /** 可空 Long（epochDay）：只接受整数值，否则 null；Boolean/String 等非法类型视为缺失。 */
    fun safeNullableLong(raw: Any?): Long? = wholeNumber(raw)

    /** 0/1（或 Boolean）→ Boolean；其它值按 false。 */
    fun safeBoolean(raw: Any?): Boolean = when (raw) {
        is Boolean -> raw
        else -> (wholeNumber(raw) ?: 0L) == 1L
    }

    /**
     * 把任意 Number/Boolean 转成“整数值”的 Long：整型直接取；浮点仅当是有限且无小数部分的数值
     * （如 JSON 解析出来的 2.0）；NaN/Infinity/带小数的数 → null（非法）。
     */
    fun wholeNumber(raw: Any?): Long? = when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        is Short -> raw.toLong()
        is Byte -> raw.toLong()
        is Double -> if (raw.isFinite() && raw == Math.rint(raw) && raw >= Long.MIN_VALUE.toDouble() && raw <= Long.MAX_VALUE.toDouble()) raw.toLong() else null
        is Float -> if (raw.isFinite() && raw == Math.rint(raw.toDouble())) raw.toLong() else null
        is java.math.BigInteger -> raw.toLong()
        is java.math.BigDecimal -> runCatching { raw.toBigIntegerExact().longValueExact() }.getOrNull()
        else -> null
    }

    // ---------------- 规则校验 ----------------

    /**
     * 校验重复规则；返回 null 表示合法，否则是可直接展示的中文原因。
     *
     * - `NONE` 不校验重复参数（总是合法）；
     * - `WEEKLY` 只校验 `weekdays ∈ 1..127`；`INTERVAL` 只校验 `intervalDays ∈ 1..90`；其它模式值非法；
     * - 重复模式下 `effectiveEpochDay` 必须非空；
     * - `endEpochDay`（若有）不得早于生效日，也不得早于当前活动期 `activeEpochDay`。
     *
     * @param activeEpochDay 当前活动 occurrence 的本地日期（截止日不能早于当前期），可为 null。
     * @param todayEpochDay 保留参数（与接口约定一致）；截止日校验不依赖今天（允许把当前期改到未来）。
     */
    fun validationError(
        mode: String,
        weekdays: Int,
        intervalDays: Int,
        endEpochDay: Long?,
        effectiveEpochDay: Long?,
        activeEpochDay: Long?,
        todayEpochDay: Long,
    ): String? {
        if (mode == RepeatRule.MODE_NONE) return null
        if (mode !in RepeatRule.MODES) return "重复方式无效：$mode"
        if (mode == RepeatRule.MODE_WEEKLY && weekdays !in 1..RepeatRule.ALL_WEEKDAYS) {
            return "每周重复至少要选择一天"
        }
        if (mode == RepeatRule.MODE_INTERVAL &&
            intervalDays !in RepeatRule.MIN_INTERVAL_DAYS..RepeatRule.MAX_INTERVAL_DAYS
        ) {
            return "间隔天数应在 ${RepeatRule.MIN_INTERVAL_DAYS}..${RepeatRule.MAX_INTERVAL_DAYS} 天之间"
        }
        val effective = effectiveEpochDay ?: return "重复规则缺少生效日期"
        if (endEpochDay != null && endEpochDay < effective) return "截止日期不能早于规则生效日期"
        if (endEpochDay != null && activeEpochDay != null && endEpochDay < activeEpochDay) {
            return "截止日期不能早于当前日程日期"
        }
        return null
    }

    /** 写端归一：把非生效字段复位为默认值（对齐 ToA §2.1）。不校验，不抛异常。 */
    fun normalizeDraft(
        mode: String,
        weekdays: Int,
        intervalDays: Int,
        endEpochDay: Long?,
        autoSkipOverdue: Boolean,
    ): TaskRepeatDraft = when (mode) {
        RepeatRule.MODE_WEEKLY -> TaskRepeatDraft(
            mode = RepeatRule.MODE_WEEKLY,
            weekdays = weekdays,
            intervalDays = RepeatRule.DEFAULT_INTERVAL_DAYS,
            endEpochDay = endEpochDay,
            autoSkipOverdue = autoSkipOverdue,
        )
        RepeatRule.MODE_INTERVAL -> TaskRepeatDraft(
            mode = RepeatRule.MODE_INTERVAL,
            weekdays = RepeatRule.ALL_WEEKDAYS,
            intervalDays = intervalDays,
            endEpochDay = endEpochDay,
            autoSkipOverdue = autoSkipOverdue,
        )
        // NONE / 未知模式：全部复位为默认值（写端归一时的 NONE 语义：weekdays=127, interval=2,
        // end=null, autoSkip=false）。
        else -> clearedDraft()
    }

    /** 关闭/复位后的草稿（NONE 全部复位：weekdays=127, interval=2, end=null, autoSkip=false）。 */
    fun clearedDraft(): TaskRepeatDraft = TaskRepeatDraft(
        mode = RepeatRule.MODE_NONE,
        weekdays = RepeatRule.ALL_WEEKDAYS,
        intervalDays = RepeatRule.DEFAULT_INTERVAL_DAYS,
        endEpochDay = null,
        autoSkipOverdue = false,
    )

    fun isRepeating(mode: String): Boolean = mode == RepeatRule.MODE_WEEKLY || mode == RepeatRule.MODE_INTERVAL

    // ---------------- 时间 ----------------

    fun epochDayOf(millis: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(millis).atZone(zone).toLocalDate().toEpochDay()

    /** 未来日期新建日程的默认时刻（与 Android 的 `DEFAULT_TARGET_DUE_TIME` 一致）。 */
    const val DEFAULT_TARGET_DUE_HOUR = 9

    /**
     * 新建日程的默认到期时刻（与 Android `defaultDue` 完全一致）：
     * - [targetDate] 非空且不是今天 → 该日 09:00；
     * - 今天 / 未指定 → 当前时刻 + 1 小时，再向下取整到整点（14:19 → 15:00；23:59 → 次日 00:00）。
     */
    fun defaultDueAt(nowMillis: Long, targetDate: LocalDate?, zone: ZoneId): Long {
        val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
        val today = now.toLocalDate()
        if (targetDate != null && targetDate != today) {
            return targetDate.atTime(DEFAULT_TARGET_DUE_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
        }
        return now.plusHours(1).withMinute(0).withSecond(0).withNano(0).toInstant().toEpochMilli()
    }

    fun todayEpochDay(nowMillis: Long, zone: ZoneId): Long = epochDayOf(nowMillis, zone)

    /** 锚点日期：`dueAt ?: startAt ?: endAt` 的本地日期；全无则今天。 */
    fun anchorEpochDay(dueAt: Long?, startAt: Long?, endAt: Long?, zone: ZoneId, todayEpochDay: Long): Long {
        val millis = dueAt ?: startAt ?: endAt ?: return todayEpochDay
        return epochDayOf(millis, zone)
    }

    private fun anchorTime(dueAt: Long?, startAt: Long?, endAt: Long?, zone: ZoneId): LocalTime {
        val anchor = dueAt ?: startAt ?: endAt ?: return LocalTime.MIDNIGHT
        return Instant.ofEpochMilli(anchor).atZone(zone).toLocalTime()
    }

    /** 某一期的到期时刻：epochDay 对应本地日期 + 任务当前到期本地时分（全无则 00:00）。 */
    fun scheduledAt(epochDay: Long, dueAt: Long?, startAt: Long?, endAt: Long?, zone: ZoneId): Long {
        val time = anchorTime(dueAt, startAt, endAt, zone)
        return LocalDate.ofEpochDay(epochDay).atTime(time).atZone(zone).toInstant().toEpochMilli()
    }

    /**
     * 某一期的开始时刻：保持任务原有的 startAt 相对基准的相对偏移。
     * - 任务有 `startAt` 才生成；没有 `startAt` → null（保持原值/null）。
     * - 基准取 `dueAt ?: startAt ?: endAt`（与锚点时分同一基准）；原 `startAt` 与基准的差即偏移。
     *   （有 dueAt 时就是 `start - due`；无 dueAt 时以 startAt 自身为基准，偏移 0，结束时相对它算 `end - start`。）
     */
    fun startAtFor(scheduledAt: Long, dueAt: Long?, startAt: Long?, endAt: Long? = null): Long? {
        val start = startAt ?: return null
        val base = dueAt ?: startAt ?: endAt ?: return null
        return scheduledAt + (start - base)
    }

    /** 某一期的结束时刻：任务有 `endAt` 才生成；基准同 [startAtFor]（`dueAt ?: startAt ?: endAt`）。 */
    fun endAtFor(scheduledAt: Long, dueAt: Long?, endAt: Long?, startAt: Long? = null): Long? {
        val end = endAt ?: return null
        val base = dueAt ?: startAt ?: endAt ?: return null
        return scheduledAt + (end - base)
    }

    // ---------------- 日期展开 ----------------

    /** 某日期的位图：周一 = bit0 … 周日 = bit6。 */
    fun weekdayBit(epochDay: Long): Int = 1 shl (LocalDate.ofEpochDay(epochDay).dayOfWeek.value - 1)

    fun matchesWeekday(weekdays: Int, epochDay: Long): Boolean = (weekdays and weekdayBit(epochDay)) != 0

    /** 读取/计算用的安全 weekdays（非生效模式或非法值 → 127）。 */
    private fun safeWeekdayMask(mode: String, weekdays: Int): Int =
        if (weekdays in 1..RepeatRule.ALL_WEEKDAYS) weekdays else RepeatRule.ALL_WEEKDAYS

    private fun safeStep(mode: String, intervalDays: Int): Int =
        if (intervalDays in RepeatRule.MIN_INTERVAL_DAYS..RepeatRule.MAX_INTERVAL_DAYS) {
            intervalDays
        } else {
            RepeatRule.DEFAULT_INTERVAL_DAYS
        }

    /**
     * 严格晚于 [lastEpochDay] 的下一个候选日期；没有（超过截止日 / 规则不重复 / 非法降级）返回 null。
     *
     * - `INTERVAL`：`last + step`，若早于生效日则沿步点向前跳到 ≥ 生效日（§2 约定：不早于生效日、保持步点）；
     * - `WEEKLY`：从 `max(last + 1, 生效日)` 起找第一个命中位图的星期；
     * - `endEpochDay` 含当天；非法模式/字段按 NONE（返回 null）或默认值降级，不抛异常。
     */
    fun nextEpochDayAfter(
        lastEpochDay: Long,
        mode: String,
        weekdays: Int,
        intervalDays: Int,
        effectiveEpochDay: Long?,
        endEpochDay: Long?,
    ): Long? {
        if (!isRepeating(mode)) return null
        val effective = effectiveEpochDay
        val candidate = when (mode) {
            RepeatRule.MODE_INTERVAL -> {
                val step = safeStep(mode, intervalDays).toLong()
                var day = lastEpochDay + step
                if (effective != null && day < effective) {
                    val missing = effective - day
                    day += ((missing + step - 1) / step) * step
                }
                day
            }
            RepeatRule.MODE_WEEKLY -> {
                val mask = safeWeekdayMask(mode, weekdays)
                var day = lastEpochDay + 1
                if (effective != null && day < effective) day = effective
                var guard = 0
                while (!matchesWeekday(mask, day) && guard < 7) {
                    day++
                    guard++
                }
                if (!matchesWeekday(mask, day)) return null
                day
            }
            else -> return null
        }
        if (endEpochDay != null && candidate > endEpochDay) return null
        return candidate
    }

    /**
     * 对账生成用的候选日期：从 [effectiveEpochDay] 起（首个后续期严格晚于生效日）按规则展开到 [limitEpochDay]（含），
     * 跳过 [exclude] 中已落行的日期；`INTERVAL` 保持周期相位（从生效日起每 N 天，而不是从当前活动期再 +N 天）。
     *
     * 锚点（首期）不在这里生成——由调用方按 [anchorEpochDay] 单独落行（锚点可早于生效日、可在未来）。
     */
    fun candidateDaysFromEffective(
        effectiveEpochDay: Long,
        mode: String,
        weekdays: Int,
        intervalDays: Int,
        endEpochDay: Long?,
        limitEpochDay: Long,
        exclude: Set<Long> = emptySet(),
        maxCount: Int = MAX_GENERATED_PER_RECONCILE,
    ): List<Long> {
        if (!isRepeating(mode)) return emptyList()
        if (effectiveEpochDay > limitEpochDay) return emptyList()
        val cap = maxCount.coerceIn(0, MAX_GENERATED_PER_RECONCILE)
        if (cap == 0) return emptyList()
        val out = ArrayList<Long>()
        var cursor = effectiveEpochDay - 1
        while (out.size < cap) {
            val next = nextEpochDayAfter(cursor, mode, weekdays, intervalDays, effectiveEpochDay, endEpochDay) ?: break
            if (next > limitEpochDay) break
            if (next !in exclude) out += next
            cursor = next
        }
        return out
    }

    /**
     * 校验生效字段（写端使用）：`repeatMode` 必须为已知模式；`WEEKLY` 的 `repeatWeekdays` 为 1..127 整数，
     * `INTERVAL` 的 `repeatIntervalDays` 为 1..90 整数。返回 null 或中文错误。
     */
    fun activeFieldError(mode: String, weekdays: Any?, intervalDays: Any?): String? = when (mode) {
        RepeatRule.MODE_NONE -> null
        RepeatRule.MODE_WEEKLY -> if (weekdaysValid(weekdays)) null else "每周重复至少要选择一天"
        RepeatRule.MODE_INTERVAL -> if (intervalValid(intervalDays)) null
        else "间隔天数应在 ${RepeatRule.MIN_INTERVAL_DAYS}..${RepeatRule.MAX_INTERVAL_DAYS} 天之间"
        else -> "重复方式无效：$mode"
    }

    /**
     * 生成所有 `(lastEpochDay, limitEpochDay]` 内的候选日期（不含 [lastEpochDay] 本身），按日期升序，
     * 最多 [maxCount]（默认/上限 3660）条。
     *
     * @param limitEpochDay 常规对账传今天；提醒预测可传未来日期。
     */
    fun epochDaysUpTo(
        lastEpochDay: Long,
        mode: String,
        weekdays: Int,
        intervalDays: Int,
        effectiveEpochDay: Long?,
        endEpochDay: Long?,
        limitEpochDay: Long,
        maxCount: Int = MAX_GENERATED_PER_RECONCILE,
    ): List<Long> {
        if (!isRepeating(mode)) return emptyList()
        val cap = maxCount.coerceIn(0, MAX_GENERATED_PER_RECONCILE)
        if (cap == 0) return emptyList()
        val out = ArrayList<Long>()
        var last = lastEpochDay
        while (out.size < cap) {
            val next = nextEpochDayAfter(last, mode, weekdays, intervalDays, effectiveEpochDay, endEpochDay) ?: break
            if (next > limitEpochDay) break
            out += next
            last = next
        }
        return out
    }

    // ---------------- 状态/统计 ----------------

    fun isOverdue(status: String, epochDay: Long, todayEpochDay: Long): Boolean =
        status == RepeatRule.STATUS_PENDING && epochDay < todayEpochDay

    /** 该 status 是否为合法 occurrence 状态。 */
    fun isValidStatus(status: String): Boolean = status in RepeatRule.STATUSES
}

// ---------------- Merger.Entity 读取扩展（容错；不修改原始数据） ----------------

/** 原始 mode（未校验，未知值原样返回；缺失 → NONE）。 */
fun Merger.Entity.rawRepeatMode(): String = (data["repeatMode"] as? String) ?: RepeatRule.MODE_NONE

/**
 * 生效的 repeatMode（读取/同步/统计/提醒口径）：未知模式或**生效字段非法/缺省** → NONE（降级，不崩溃）。
 * 保留原始 data 不改写。写端合法性由 [TaskRepeatRules.validationError] 负责。
 */
fun Merger.Entity.repeatMode(): String = TaskRepeatRules.effectiveMode(data)

/** 原始 mode 字符串（未做生效字段降级校验；缺失/非 String → NONE）。 */
fun Merger.Entity.repeatModeRaw(): String = when (val raw = data["repeatMode"]) {
    is String -> raw
    else -> RepeatRule.MODE_NONE
}

/** `repeatWeekdays`（非生效模式读取 → 127；WEEKLY 生效时按原始整数 1..127，读取容错兜底 127）。 */
fun Merger.Entity.repeatWeekdays(): Int = when (repeatModeRaw()) {
    RepeatRule.MODE_WEEKLY -> TaskRepeatRules.safeWeekdays(data["repeatWeekdays"])
    else -> RepeatRule.ALL_WEEKDAYS
}

/** `repeatIntervalDays`（非生效模式读取 → 2；INTERVAL 生效时按原始整数 1..90，读取容错兜底 2）。 */
fun Merger.Entity.repeatIntervalDays(): Int = when (repeatModeRaw()) {
    RepeatRule.MODE_INTERVAL -> TaskRepeatRules.safeIntervalDays(data["repeatIntervalDays"])
    else -> RepeatRule.DEFAULT_INTERVAL_DAYS
}

fun Merger.Entity.repeatEndEpochDay(): Long? = TaskRepeatRules.safeNullableLong(data["repeatEndEpochDay"])

fun Merger.Entity.repeatEffectiveEpochDay(): Long? = TaskRepeatRules.safeNullableLong(data["repeatEffectiveEpochDay"])

/** `repeatAutoSkipOverdue`：存储为 0/1 Long，也兼容 Boolean / JSON Number；其它 → false。 */
fun Merger.Entity.repeatAutoSkipOverdue(): Boolean = TaskRepeatRules.safeBoolean(data["repeatAutoSkipOverdue"])

/** 原始 autoSkip 数值（写回时用；不是 0/1 的按 false）。 */
fun Merger.Entity.repeatAutoSkipStored(): Long = if (repeatAutoSkipOverdue()) 1L else 0L

/** 实体上的重复草稿（已按模式归一；不含 effective）。 */
fun Merger.Entity.repeatDraft(): TaskRepeatDraft = TaskRepeatDraft(
    mode = repeatMode(),
    weekdays = repeatWeekdays(),
    intervalDays = repeatIntervalDays(),
    endEpochDay = repeatEndEpochDay(),
    autoSkipOverdue = repeatAutoSkipOverdue(),
)

/** 实体是否处于有效重复状态（非法 mode/生效字段 → false，即 NONE 降级）。 */
fun Merger.Entity.isRepeatingTask(): Boolean = repeatMode() != RepeatRule.MODE_NONE

/** 实体是否声明了某个受支持的重复模式（只看 mode 原始值；用于提醒预测资格判定等降级前的场景）。 */
fun Merger.Entity.repeatModeDeclared(): Boolean = repeatModeRaw().let { it == RepeatRule.MODE_WEEKLY || it == RepeatRule.MODE_INTERVAL }

fun Merger.Entity.isOccurrence(): Boolean = type == RepeatRule.ENTITY_TYPE

/** occurrence 的 taskUuid：优先 data，缺失/非法时从 id 的 `@` 前解析。 */
fun Merger.Entity.occurrenceTaskUuid(): String {
    val raw = data["taskUuid"] as? String
    if (!raw.isNullOrBlank()) return raw
    return id.substringBeforeLast(RepeatRule.OCCURRENCE_ID_SEPARATOR, "")
}

/** occurrence 的 epochDay：优先 data，缺失/非法时从 id 的 `@` 后解析（仍非法 → 返回 Long.MIN_VALUE 兜底）。 */
fun Merger.Entity.occurrenceEpochDay(): Long {
    TaskRepeatRules.wholeNumber(data["epochDay"])?.let { return it }
    return id.substringAfterLast(RepeatRule.OCCURRENCE_ID_SEPARATOR, "").toLongOrNull() ?: Long.MIN_VALUE
}

fun Merger.Entity.occurrenceScheduledAt(): Long =
    TaskRepeatRules.wholeNumber(data["scheduledAt"]) ?: 0L

/** occurrence 状态：缺省/未知按 PENDING 兜底（只读容错；写端只写合法状态）。 */
fun Merger.Entity.occurrenceStatus(): String {
    val s = data["status"] as? String
    return if (s != null && TaskRepeatRules.isValidStatus(s)) s else RepeatRule.STATUS_PENDING
}

fun Merger.Entity.occurrenceDoneAt(): Long? = TaskRepeatRules.wholeNumber(data["doneAt"])

fun Merger.Entity.occurrenceSkippedAt(): Long? = TaskRepeatRules.wholeNumber(data["skippedAt"])

/** occurrence 合成 id。 */
fun occurrenceId(taskUuid: String, epochDay: Long): String =
    "$taskUuid${RepeatRule.OCCURRENCE_ID_SEPARATOR}$epochDay"
