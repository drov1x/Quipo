package app.quipo.core

import java.security.MessageDigest
import java.time.LocalDate
import java.util.UUID

/**
 * 番茄/专注跨端统计契约（`tmp/F04-stats-sync-design.md` §2–§5）。
 *
 * - 一次**自然完成的工作轮** = 一行不可变贡献 `pomodoro_contribution`；
 * - 贡献 ID 两端统一：`pc1-<origin8>-<uid32>`；
 * - 统计、最近记录、每日明细、MCP 只读贡献（本地 + 同步来的），原始会话只用于备份/追溯；
 * - 时间归属在**工作轮开始时**固化（来源本地日/分钟/时区偏移），查看端永不重算历史。
 *
 * 本文件是纯 Kotlin（不依赖 SQLite / Compose），两端同口径。
 */

/** 一条番茄统计贡献（脱敏汇总，不含标题/备注/runToken/原始会话 id）。 */
data class PomodoroContribution(
    /** 贡献 ID `pc1-<origin8>-<uid32>`；也是同步实体的 id。 */
    val uuid: String,
    /** 来源设备 8 位 hex（op 信封 origin）。 */
    val origin: String,
    /** 工作轮开始时刻（epoch ms），只用于排序/展示。 */
    val startedAt: Long,
    /** 来源本地日（`LocalDate.toEpochDay()`）。 */
    val epochDay: Long,
    /** 来源本地分钟 0..1439。 */
    val minuteOfDay: Int,
    /** 工作轮开始时的来源时区偏移（东八 = 480）。 */
    val tzOffsetMinutes: Int,
    /** 设定专注分钟（20–50）。 */
    val minutes: Int,
    /** 任务 UUID；自由专注为 null；允许悬空（任务已删）。 */
    val taskUuid: String?,
    /** 恒为 1，统计按 Σcount。 */
    val count: Int = 1
) {
    /** 来源本地小时 0..23。 */
    val hourOfDay: Int get() = (minuteOfDay / 60).coerceIn(0, 23)

    /** `HH:mm`（来源本地）。 */
    val timeLabel: String get() = "%02d:%02d".format(hourOfDay, minuteOfDay % 60)

    /** wire data，字段顺序固定：v,startedAt,epochDay,minuteOfDay,tzOffsetMinutes,minutes,taskUuid,count。 */
    fun toData(): LinkedHashMap<String, Any?> = linkedMapOf(
        "v" to 1L,
        "startedAt" to startedAt,
        "epochDay" to epochDay,
        "minuteOfDay" to minuteOfDay.toLong(),
        "tzOffsetMinutes" to tzOffsetMinutes.toLong(),
        "minutes" to minutes.toLong(),
        "taskUuid" to taskUuid,
        "count" to count.toLong()
    )

    companion object {
        const val TYPE = "pomodoro_contribution"
        const val VERSION = 1

        /** 从同步投影读取；字段缺失/非法返回 null（坏行不进入统计）。 */
        fun fromEntity(entity: Merger.Entity): PomodoroContribution? {
            if (entity.deleted) return null
            val data = entity.data
            val startedAt = number(data["startedAt"]) ?: return null
            val epochDay = number(data["epochDay"]) ?: return null
            val minuteOfDay = number(data["minuteOfDay"])?.toInt() ?: return null
            val minutes = number(data["minutes"])?.toInt() ?: return null
            if (minutes <= 0) return null
            // 与 Android decode 一致：clamp 而不是取模（-1→0、1440→1439）。
            val normalizedMinute = minuteOfDay.coerceIn(0, 1439)
            return PomodoroContribution(
                uuid = entity.id,
                origin = entity.origin.lowercase(),
                startedAt = startedAt,
                epochDay = epochDay,
                minuteOfDay = normalizedMinute,
                tzOffsetMinutes = number(data["tzOffsetMinutes"])?.toInt() ?: 0,
                minutes = minutes,
                taskUuid = (data["taskUuid"] as? String)?.takeIf { it.isNotBlank() },
                count = number(data["count"])?.toInt() ?: 1
            )
        }

        private fun number(v: Any?): Long? = when (v) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull()
            else -> null
        }
    }
}

/** 稳定 ID 规则（两端必须逐字节一致）。 */
object PomodoroIds {
    private val ORIGIN = Regex("^[0-9a-f]{8}$")
    private val UID32 = Regex("^[0-9a-f]{32}$")

    /** 规范化设备号：去空白、转小写，必须 8 位 hex。 */
    fun normalizeOrigin(raw: String?): String? =
        raw?.trim()?.lowercase()?.takeIf { ORIGIN.matches(it) }

    fun isValidOrigin(origin: String): Boolean = ORIGIN.matches(origin)

    fun isValidUid(uid: String): Boolean = UID32.matches(uid)

    /** `pc1-<origin8>-<uid32>`。 */
    fun contributionId(origin: String, uid32: String): String {
        require(isValidOrigin(origin)) { "origin 必须是 8 位小写 hex：$origin" }
        require(isValidUid(uid32)) { "uid 必须是 32 位小写 hex：$uid32" }
        return "pc1-$origin-$uid32"
    }

    /** 新工作轮的稳定 uid（开始时生成一次，暂停/恢复/切任务/重启都不变）。 */
    fun newWorkUid(): String = UUID.randomUUID().toString().replace("-", "").lowercase()

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    /**
     * 旧会话确定性迁移 uid（§3.1）：
     * `sha256("quipo-pomo-legacy-v1|"+origin+"|"+startedAt+"|"+minutes+"|"+(taskUuid?:"-")+"|"+(runToken?:"-")+"|"+occurrenceIndex)` 前 32 位。
     */
    fun legacyUid(
        origin: String,
        startedAt: Long,
        minutes: Int,
        taskUuid: String?,
        runToken: String? = null,
        occurrenceIndex: Int = 1
    ): String = sha256Hex(
        "quipo-pomo-legacy-v1|$origin|$startedAt|$minutes|${taskUuid ?: "-"}|${runToken ?: "-"}|$occurrenceIndex"
    ).take(32)

    /** 旧运行快照没有 workUid 时的确定性兜底（一旦算出写回快照，重试稳定）。 */
    fun fallbackWorkUid(workStartedAt: Long, workSeconds: Long, taskId: String?): String =
        sha256Hex("run|$workStartedAt|$workSeconds|${taskId ?: "-"}").take(32)
}

/** 某一天的番茄汇总。 */
data class PomodoroDay(
    val epochDay: Long,
    val count: Int,
    val minutes: Int
) {
    fun date(): LocalDate = LocalDate.ofEpochDay(epochDay)
}

/** 按任务聚合的番茄汇总。 */
data class PomodoroTaskStat(
    val taskUuid: String?,
    val count: Int,
    val minutes: Int
)

/** 番茄统计的统一结果（UI / 小组件 / MCP 共用唯一来源）。 */
data class PomodoroStats(
    /** 查看端锚点日（today，epochDay）：周期窗口与“今”标签都用它，不用系统当前日。 */
    val anchorEpochDay: Long,
    val todayCount: Int,
    val todayMinutes: Int,
    val weekCount: Int,
    val weekMinutes: Int,
    val monthCount: Int,
    val monthMinutes: Int,
    /** 本月分钟 / 已过天数（含今天，≥1）。 */
    val dailyAverageMinutes: Int,
    /** 目标格数（固定 4）。 */
    val goal: Int,
    val last7Days: List<PomodoroDay>,
    val last28Days: List<PomodoroDay>,
    val streak: Int,
    val longest: Int,
    val totalCount: Int,
    val totalMinutes: Int,
    /** 近 28 天 24 小时分布。 */
    val hourCounts: List<Int>,
    val bestHour: Int?,
    val topTasks28: List<PomodoroTaskStat>,
    val topTasks7: List<PomodoroTaskStat>,
    /** 最近记录（startedAt 降序，并列按 ID 降序）；UI 取前 N 条。 */
    val recent: List<PomodoroContribution>,
    /** 全部时间按任务累计。 */
    val byTask: List<PomodoroTaskStat>
) {
    /** 今日目标进度格：前 `min(todayCount, goal)` 格点亮。 */
    val todayGoalFilled: Int get() = minOf(todayCount, goal)

    /** MCP `stats_overview.pomodoro` 的 5 个兼容字段。 */
    fun mcpFields(): LinkedHashMap<String, Any?> = linkedMapOf(
        "todayCount" to todayCount,
        "todayMinutes" to todayMinutes,
        "weekCount" to weekCount,
        "totalCount" to totalCount,
        "last7Days" to last7Days.map { it.count }
    )
}

/**
 * 唯一统计来源：从贡献集合计算全部指标。
 *
 * @param contributions 全部未删除贡献（本地 + 各设备）
 * @param today 查看端当前本地日（周期锚点；周一起周、1 日起月）
 */
fun computePomodoroStats(
    contributions: List<PomodoroContribution>,
    today: LocalDate
): PomodoroStats {
    val todayEpoch = today.toEpochDay()
    val monday = today.minusDays((today.dayOfWeek.value - 1).toLong()).toEpochDay()
    val monthStart = today.withDayOfMonth(1).toEpochDay()

    // 每条贡献只算一次；count 异常时按至少 1 计，避免负值吞数据。
    data class Row(val c: PomodoroContribution, val n: Int)
    // 与 Android 对齐：count 用贡献行原值；minutes 只 Σminutes（不乘 count）。
    // 异常 minutes<=0 的行跳过（不计次数、不计分钟）；Android 同步改一致。
    val rows = contributions.filter { it.minutes > 0 }.map { Row(it, it.count) }

    fun inRange(row: Row, from: Long, to: Long): Boolean = row.c.epochDay in from..to

    val todayRows = rows.filter { it.c.epochDay == todayEpoch }
    val weekRows = rows.filter { inRange(it, monday, todayEpoch) }
    val monthRows = rows.filter { inRange(it, monthStart, todayEpoch) }
    val rows28 = rows.filter { inRange(it, todayEpoch - 27, todayEpoch) }
    val rows7 = rows.filter { inRange(it, todayEpoch - 6, todayEpoch) }

    fun count(list: List<Row>) = list.sumOf { it.n }
    fun minutes(list: List<Row>) = list.sumOf { it.c.minutes }

    fun daySeries(days: Int): List<PomodoroDay> {
        val byDay = rows.groupBy { it.c.epochDay }
        return (days - 1 downTo 0).map { offset ->
            val d = todayEpoch - offset
            val group = byDay[d].orEmpty()
            PomodoroDay(d, count(group), minutes(group))
        }
    }

    // 连续/最长连续只把 count>0 的贡献日视为活跃日。
    val activeDays = rows.filter { it.n > 0 }.map { it.c.epochDay }.toSortedSet()
    var streak = 0
    var cursor = if (todayEpoch in activeDays) todayEpoch else todayEpoch - 1
    while (cursor in activeDays) {
        streak++
        cursor--
    }
    var longest = 0
    var run = 0
    var previous: Long? = null
    activeDays.forEach { d ->
        run = if (previous != null && d == previous!! + 1) run + 1 else 1
        longest = maxOf(longest, run)
        previous = d
    }

    val hourCounts = MutableList(24) { 0 }
    rows28.forEach { hourCounts[it.c.hourOfDay] += it.n }
    val bestHour = hourCounts.indices.filter { hourCounts[it] > 0 }
        .maxByOrNull { hourCounts[it] } // 并列时 maxByOrNull 返回第一个 = 最小小时

    fun taskStats(list: List<Row>): List<PomodoroTaskStat> =
        list.groupBy { it.c.taskUuid }
            .map { (task, group) -> PomodoroTaskStat(task, count(group), minutes(group)) }
            .sortedWith(
                compareByDescending<PomodoroTaskStat> { it.minutes }
                    .thenBy { it.taskUuid ?: "" }
            )

    val recent = rows.map { it.c }.sortedWith(
        compareByDescending<PomodoroContribution> { it.startedAt }.thenByDescending { it.uuid }
    )

    return PomodoroStats(
        anchorEpochDay = todayEpoch,
        todayCount = count(todayRows),
        todayMinutes = minutes(todayRows),
        weekCount = count(weekRows),
        weekMinutes = minutes(weekRows),
        monthCount = count(monthRows),
        monthMinutes = minutes(monthRows),
        // 与 Android 一致：整数除法（向下取整）。
        dailyAverageMinutes = if (monthRows.isEmpty()) 0 else minutes(monthRows) / today.dayOfMonth,
        goal = 4,
        last7Days = daySeries(7),
        last28Days = daySeries(28),
        streak = streak,
        longest = longest,
        totalCount = count(rows),
        totalMinutes = minutes(rows),
        hourCounts = hourCounts,
        bestHour = bestHour,
        topTasks28 = taskStats(rows28).take(10),
        topTasks7 = taskStats(rows7).take(3),
        recent = recent,
        byTask = taskStats(rows)
    )
}
