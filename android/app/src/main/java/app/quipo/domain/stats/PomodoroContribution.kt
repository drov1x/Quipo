package app.quipo.domain.stats

import app.quipo.sync.Json
import java.security.MessageDigest
import java.util.UUID

/**
 * 跨端同步的「脱敏统计贡献」纯模型（`tmp/F04-stats-sync-design.md` §2.1）。
 *
 * 一行 = 一次自然完成的工作轮；原始番茄会话（`pomodoro_sessions`）不同步、只留本机。
 * [id] 形如 `pc1-<origin8>-<uid32>`，[origin] 是来源设备号（8 位小写十六进制）。
 *
 * 时间归属在**工作轮开始时**固化：来源本地 [epochDay] / [minuteOfDay] / [tzOffsetMinutes]，
 * 查看端永远不重算历史归属（§1.2）。
 */
data class PomodoroContribution(
    val id: String,
    val origin: String,
    val startedAt: Long,
    val epochDay: Long,
    val minuteOfDay: Int,
    val tzOffsetMinutes: Int,
    val minutes: Int,
    val taskUuid: String?,
    val count: Int = 1
) {
    /** ID 里的 32 位十六进制部分（新会话 = workUid）。 */
    val uid32: String get() = id.substringAfterLast('-')

    /** 来源本地小时（0..23），用于 24h 分布。 */
    val hour: Int get() = (minuteOfDay / 60).coerceIn(0, 23)

    /** 排序键：`startedAt desc, id desc`（§1.2）。 */
    val sortKey: String get() = "%013d|%s".format(startedAt, id)
}

/**
 * Room 行（`app.quipo.data.PomodoroContribution`）→ 纯统计模型。
 * 同步键在行里叫 `uuid`（= `pc1-...`），统计模型里叫 `id`。
 */
fun app.quipo.data.PomodoroContribution.toStatsContribution(): PomodoroContribution =
    PomodoroContribution(
        id = uuid,
        origin = origin,
        startedAt = startedAt,
        epochDay = epochDay,
        minuteOfDay = minuteOfDay,
        tzOffsetMinutes = tzOffsetMinutes,
        minutes = minutes,
        taskUuid = taskUuid,
        count = count
    )

/**
 * 贡献 ID 规范（§3.1）与 wire 编解码（§2.1 / §7.3）。
 *
 * 两端必须逐字节一致；这里集中实现，UI/数据层/测试都只调这一份。
 */
object PomodoroContributionIds {

    const val PREFIX = "pc1"

    /** 旧会话确定性 ID 的域分隔前缀（§3.1）。 */
    const val LEGACY_PREFIX = "quipo-pomo-legacy-v1"

    private val ORIGIN = Regex("^[0-9a-f]{8}$")
    private val UID32 = Regex("^[0-9a-f]{32}$")

    /** 新工作轮的 workUid：32 位小写十六进制。 */
    fun newWorkUid(): String = UUID.randomUUID().toString().replace("-", "").lowercase()

    /** 把任意写法的 uid 规整成 32 位小写十六进制；非法返回 null。 */
    fun normalizeUid(raw: String): String? {
        val v = raw.trim().lowercase().replace("-", "")
        return v.takeIf { UID32.matches(it) }
    }

    /** `pc1-<origin8>-<uid32>`；origin/uid 不合法直接抛错（契约违规是 bug，不静默）。 */
    fun of(origin: String, uid32: String): String {
        val o = origin.trim().lowercase()
        require(ORIGIN.matches(o)) { "origin 必须是 8 位小写十六进制：$origin" }
        require(UID32.matches(uid32)) { "uid32 必须是 32 位小写十六进制：$uid32" }
        return "$PREFIX-$o-$uid32"
    }

    /** 合法贡献 ID → (origin8, uid32)；不合法返回 null。 */
    fun parse(id: String): Pair<String, String>? {
        val parts = id.split('-')
        if (parts.size != 3 || parts[0] != PREFIX) return null
        if (!ORIGIN.matches(parts[1]) || !UID32.matches(parts[2])) return null
        return parts[1] to parts[2]
    }

    fun isValid(id: String): Boolean = parse(id) != null

    /**
     * 旧会话迁移用的确定性 uid32（§3.1）。
     *
     * `sha256Hex("quipo-pomo-legacy-v1|<origin>|<startedAt>|<minutes>|<taskUuid|->|<runToken|->|<occurrenceIndex>")`
     * 取前 32 位；[occurrenceIndex] 从 1 起，仅在同一设备内前六项完全相同的多行之间按本地 id 升序递增。
     */
    fun legacyUid32(
        origin: String,
        startedAt: Long,
        minutes: Int,
        taskUuid: String?,
        runToken: String?,
        occurrenceIndex: Int
    ): String {
        val canonical = listOf(
            LEGACY_PREFIX,
            // 与 Desktop 一致：origin 参与哈希前先规整为小写。
            origin.trim().lowercase(),
            startedAt.toString(),
            minutes.toString(),
            taskUuid ?: "-",
            runToken ?: "-",
            occurrenceIndex.toString()
        ).joinToString("|")
        return sha256Hex(canonical).take(32)
    }

    /**
     * 旧运行快照没有 workUid 时的确定性兜底（§3.1）：
     * `sha256("run|"+workStartedAt+"|"+workSeconds+"|"+taskId)` 前 32 位。
     * 任务缺省段统一为 `-`（不写字符串 "null"），两端算法一致。
     */
    fun runFallbackUid32(workStartedAt: Long, workSeconds: Int, taskId: Long?): String =
        sha256Hex("run|" + workStartedAt + "|" + workSeconds + "|" + (taskId?.toString() ?: "-")).take(32)

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/**
 * 贡献的 wire `data` 编解码（§2.1）。
 *
 * 字段顺序固定为 `v,startedAt,epochDay,minuteOfDay,tzOffsetMinutes,minutes,taskUuid,count`，
 * 便于互操作向量；[FIELDS] 是两端共同断言的顺序。
 */
object PomodoroContributionWire {

    const val VERSION = 1

    val FIELDS = listOf(
        "v", "startedAt", "epochDay", "minuteOfDay",
        "tzOffsetMinutes", "minutes", "taskUuid", "count"
    )

    /** 纯模型 → 有序 data map（taskUuid 缺失写 null，字段仍然存在）。 */
    fun encode(c: PomodoroContribution): Map<String, Any?> = linkedMapOf(
        "v" to VERSION,
        "startedAt" to c.startedAt,
        "epochDay" to c.epochDay,
        "minuteOfDay" to c.minuteOfDay,
        "tzOffsetMinutes" to c.tzOffsetMinutes,
        "minutes" to c.minutes,
        "taskUuid" to c.taskUuid,
        "count" to c.count
    )

    fun encodeJson(c: PomodoroContribution): String = Json.write(encode(c))

    /**
     * data map → 纯模型。缺 `v/startedAt/epochDay/minuteOfDay/minutes` 视为损坏返回 null；
     * `tzOffsetMinutes` 缺省 0、`count` 缺省 1、`taskUuid` 缺省 null（向前兼容）。
     */
    fun decode(id: String, origin: String, data: Map<String, Any?>): PomodoroContribution? {
        val startedAt = (data["startedAt"] as? Number)?.toLong() ?: return null
        val epochDay = (data["epochDay"] as? Number)?.toLong() ?: return null
        val minuteOfDay = (data["minuteOfDay"] as? Number)?.toInt() ?: return null
        val minutes = (data["minutes"] as? Number)?.toInt() ?: return null
        val taskUuid = (data["taskUuid"] as? String)?.takeIf { it.isNotBlank() }
        return PomodoroContribution(
            id = id,
            origin = origin,
            startedAt = startedAt,
            epochDay = epochDay,
            minuteOfDay = minuteOfDay.coerceIn(0, 1439),
            tzOffsetMinutes = (data["tzOffsetMinutes"] as? Number)?.toInt() ?: 0,
            minutes = minutes,
            taskUuid = taskUuid,
            count = (data["count"] as? Number)?.toInt() ?: 1
        )
    }
}
