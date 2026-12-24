package app.quipo.domain

/**
 * F06 课表设置的跨端 wire 契约与本地规范化（纯逻辑，无 Android 依赖）。
 *
 * 同步实体：`type = "timetable"`、`id = "main"`、`data.settingsVersion = 1`。
 * 字段顺序固定为 [FIELD_ORDER]；布尔一律写 0/1，读端兼容 `true/false`、`"1"/"0"`、`1/0`。
 * `periods` 是 `start-end;start-end;...`（分钟），至少 1 段，每段 `0 <= start < end <= 1440`。
 */
object TimetableWire {

    const val SETTINGS_VERSION = 1
    const val ID = "main"
    const val TYPE = "timetable"

    /** 至少 1 节、最多 24 节（两端统一）。 */
    const val MIN_PERIODS = 1
    const val MAX_PERIODS = 24

    /** 新数据总周数范围（旧备份超过时保守读取）。 */
    const val MIN_WEEKS = 1
    const val MAX_WEEKS = 40

    /** wire `data` 的字段顺序（互操作向量按此顺序）。 */
    val FIELD_ORDER = listOf(
        "settingsVersion", "semesterMonday", "totalWeeks", "showWeekends", "showInactiveCourses",
        "morning", "afternoon", "evening", "periodMinutes", "breakMinutes", "periods"
    )

    /** 规范化布尔读取：true/false、1/0、\"1\"/\"0\"。无法识别返回 null。 */
    fun boolOf(value: Any?): Boolean? = when (value) {
        is Boolean -> value
        is Number -> value.toInt() != 0
        is String -> when (value.trim().lowercase()) {
            "1", "true" -> true
            "0", "false", "" -> false
            else -> null
        }
        else -> null
    }

    /** 写端布尔：只写 0/1。 */
    fun wireBool(value: Boolean): Int = if (value) 1 else 0

    /** 周末列隐藏时，新建/改到周六日是否应自动打开周末显示。 */
    fun shouldAutoShowWeekends(weekday: Int, showWeekends: Boolean): Boolean =
        weekday >= 6 && !showWeekends

    /** 节次列表 → `start-end;...`。 */
    fun encodePeriods(periods: List<PeriodTime>): String =
        periods.joinToString(";") { "${it.startMinute}-${it.endMinute}" }

    /** `start-end;...` → 节次列表；格式/范围非法返回 null（空串也非法）。 */
    fun parsePeriods(raw: String?): List<PeriodTime>? {
        if (raw.isNullOrBlank()) return null
        val out = ArrayList<PeriodTime>()
        raw.split(';').forEach { item ->
            val parts = item.trim().split('-')
            if (parts.size != 2) return null
            val start = parts[0].trim().toIntOrNull() ?: return null
            val end = parts[1].trim().toIntOrNull() ?: return null
            if (start < 0 || end > 1440 || start >= end) return null
            out += PeriodTime(start, end)
        }
        return out.ifEmpty { null }
    }

    /**
     * 把设置规范化成可安全存储/同步的形态：
     * - 节数、时长、课间夹到合法范围；
     * - `periods` 与上午/下午/晚上节数不一致、为空或含非法时间时，按参数重建（单一真源）；
     * - 总节数 1..24；总周数至少 1（>40 的旧数据保留，不静默截断）。
     */
    fun normalize(settings: TimetableSettings): TimetableSettings {
        var morning = settings.morningCount.coerceIn(0, 8)
        var afternoon = settings.afternoonCount.coerceIn(0, 8)
        var evening = settings.eveningCount.coerceIn(0, 8)
        // 读/同步/备份旧异常：全 0 回退完整默认（4/4/3 + 默认 11 节），不是“上午 1 节”
        val fallback = morning + afternoon + evening == 0
        if (fallback) {
            morning = 4
            afternoon = 4
            evening = 3
        }
        // 最多 24 节：从晚上、下午依次削掉超出部分
        var overflow = (morning + afternoon + evening) - MAX_PERIODS
        if (overflow > 0) {
            val cutEvening = minOf(overflow, evening); evening -= cutEvening; overflow -= cutEvening
            val cutAfternoon = minOf(overflow, afternoon); afternoon -= cutAfternoon; overflow -= cutAfternoon
            val cutMorning = minOf(overflow, morning); morning -= cutMorning
        }
        val periodMinutes = settings.periodMinutes.coerceIn(
            TimetableSettings.MIN_PERIOD_MINUTES, TimetableSettings.MAX_PERIOD_MINUTES
        )
        val breakMinutes = settings.breakMinutes.coerceIn(0, 30)
        val expected = morning + afternoon + evening
        val existing = settings.periods
        val validExisting = existing.isNotEmpty() &&
            existing.size == expected &&
            existing.all { it.startMinute >= 0 && it.endMinute <= 1440 && it.startMinute < it.endMinute }
        val periods = if (!fallback && validExisting) {
            existing
        } else {
            TimetableSettings.generatePeriods(
                morning,
                afternoon,
                evening,
                if (fallback) 45 else periodMinutes,
                if (fallback) 5 else breakMinutes
            )
        }
        return settings.copy(
            // 读取夹 1..100（>40 的旧数据保留并提示）；新保存由 writeError 限 1..40
            totalWeeks = settings.totalWeeks.coerceIn(MIN_WEEKS, 100),
            morningCount = morning,
            afternoonCount = afternoon,
            eveningCount = evening,
            periodMinutes = if (fallback) 45 else periodMinutes,
            breakMinutes = if (fallback) 5 else breakMinutes,
            periods = periods.ifEmpty {
                TimetableSettings.generatePeriods(4, 4, 3, 45, 5)
            }
        )
    }

    /**
     * **新保存**（UI/Store/MCP）的校验：返回中文错误，null = 通过。
     *
     * 与 [normalize] 不同：这里不修复，明确拒绝（尤其合计 0 节），不静默改成 1 节或默认。
     */
    fun writeError(settings: TimetableSettings, existingTotalWeeks: Int? = null): String? {
        val counts = listOf(settings.morningCount, settings.afternoonCount, settings.eveningCount)
        if (counts.any { it !in 0..8 }) return "上午/下午/晚上节数必须在 0–8 之间"
        val sum = counts.sum()
        if (sum == 0) return "至少保留1节"
        if (sum > MAX_PERIODS) return "每天最多 $MAX_PERIODS 节"
        /*
         * 只拒绝“新增/改为越界”：
         * - 1..40 永远允许；
         * - 旧行本来就 >40 且本次没有改它（incoming == existing 原值）→ 允许保存其它字段并保留；
         * - 其它 >40（无现存行、或 60→59 这类不同越界值）→ 拒绝。
         */
        val unchangedLegacy = existingTotalWeeks != null &&
            existingTotalWeeks > MAX_WEEKS &&
            settings.totalWeeks == existingTotalWeeks
        if (settings.totalWeeks !in MIN_WEEKS..MAX_WEEKS && !unchangedLegacy) {
            return "总周数必须在 $MIN_WEEKS–$MAX_WEEKS 之间"
        }
        if (settings.periodMinutes !in
            TimetableSettings.MIN_PERIOD_MINUTES..TimetableSettings.MAX_PERIOD_MINUTES
        ) {
            return "每节时长必须在 ${TimetableSettings.MIN_PERIOD_MINUTES}–${TimetableSettings.MAX_PERIOD_MINUTES} 分钟之间"
        }
        if (settings.breakMinutes !in 0..30) return "课间必须在 0–30 分钟之间"
        return null
    }

    /** 设置 → 规范 wire map（字段顺序固定，布尔 0/1）。 */
    fun toWire(settings: TimetableSettings): LinkedHashMap<String, Any?> {
        val s = normalize(settings)
        return linkedMapOf(
            "settingsVersion" to SETTINGS_VERSION,
            "semesterMonday" to s.semesterMonday.toEpochDay(),
            "totalWeeks" to s.totalWeeks,
            "showWeekends" to wireBool(s.showWeekends),
            "showInactiveCourses" to wireBool(s.showInactiveCourses),
            "morning" to s.morningCount,
            "afternoon" to s.afternoonCount,
            "evening" to s.eveningCount,
            "periodMinutes" to s.periodMinutes,
            "breakMinutes" to s.breakMinutes,
            "periods" to encodePeriods(s.periods)
        )
    }

    /**
     * 设置页的一次性提示判定：外部（同步/恢复）变更把内存值换成了**不同的非默认值**时才提示。
     * 本机保存、AI 写入（非外部代际）与默认值不提示。
     */
    fun shouldNoticeRemote(
        previous: TimetableSettings,
        loaded: TimetableSettings,
        external: Boolean
    ): Boolean = external && loaded != previous && loaded != TimetableSettings()

    /** wire map（可能缺字段/旧端布尔形态）→ 设置；字段缺失按默认补齐。 */
    fun fromWire(data: Map<String, Any?>): TimetableSettings {
        val base = TimetableSettings()
        fun int(key: String, fallback: Int): Int =
            (data[key] as? Number)?.toInt() ?: data[key]?.toString()?.toIntOrNull() ?: fallback
        val epochDay = (data["semesterMonday"] as? Number)?.toLong()
            ?: data["semesterMonday"]?.toString()?.toLongOrNull()
        val rawPeriods = data["periods"] as? String
        val parsed = parsePeriods(rawPeriods)
        val morning = int("morning", base.morningCount)
        val afternoon = int("afternoon", base.afternoonCount)
        val evening = int("evening", base.eveningCount)
        val periodMinutes = int("periodMinutes", base.periodMinutes)
        val breakMinutes = int("breakMinutes", base.breakMinutes)
        return normalize(
            TimetableSettings(
                semesterMonday = epochDay?.let { java.time.LocalDate.ofEpochDay(it) } ?: base.semesterMonday,
                totalWeeks = int("totalWeeks", base.totalWeeks),
                showWeekends = boolOf(data["showWeekends"]) ?: base.showWeekends,
                // 缺省为 1（与两端页面默认一致）
                showInactiveCourses = boolOf(data["showInactiveCourses"]) ?: true,
                morningCount = morning,
                afternoonCount = afternoon,
                eveningCount = evening,
                periodMinutes = periodMinutes,
                breakMinutes = breakMinutes,
                periods = parsed ?: TimetableSettings.generatePeriods(
                    morning, afternoon, evening, periodMinutes, breakMinutes
                )
            )
        )
    }
}
