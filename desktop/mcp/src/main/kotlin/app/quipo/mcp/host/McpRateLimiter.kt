package app.quipo.mcp.host

/** 工具类别，决定使用哪一档限流。 */
enum class McpToolKind { READ, WRITE, DESTRUCTIVE, ACTION }

/**
 * 限流配置，默认值与设计稿 §7.2 一致：
 * 读 60/分、写 20/分、破坏性 5/分、动作类（如 `sync_trigger`）30 秒一次。
 */
data class McpRateLimitConfig(
    val readPerMinute: Int = 60,
    val writePerMinute: Int = 20,
    val destructivePerMinute: Int = 5,
    val actionIntervalMs: Long = 30_000L
) {
    companion object {
        fun defaults(): McpRateLimitConfig = McpRateLimitConfig()
    }
}

/** 限流结果；拒绝时 [retryAfterMs] > 0。 */
data class RateDecision(val allowed: Boolean, val retryAfterMs: Long = 0L)

/**
 * 按 toolName 分桶的滑动窗口限流器（线程安全）。
 *
 * READ/WRITE/DESTRUCTIVE 使用 60 秒滑动窗口；ACTION 使用固定间隔。
 * 同一个工具名应以稳定的 [McpToolKind] 调用；若类别变化，该桶会重置。
 * 时间来源是 [nowProvider]，测试可注入可变时钟。
 */
class McpRateLimiter(
    private val config: McpRateLimitConfig,
    private val nowProvider: () -> Long
) {

    private class Bucket(val kind: McpToolKind) {
        val timestamps = ArrayDeque<Long>()
        var lastActionAt: Long? = null
    }

    private val lock = Any()
    private val buckets = HashMap<String, Bucket>()

    fun check(toolName: String, kind: McpToolKind): RateDecision = synchronized(lock) {
        val now = nowProvider()
        val existing = buckets[toolName]
        val bucket = if (existing == null || existing.kind != kind) {
            Bucket(kind).also { buckets[toolName] = it }
        } else {
            existing
        }
        when (kind) {
            McpToolKind.ACTION -> checkAction(bucket, now)
            else -> checkWindow(bucket, limitFor(kind), now)
        }
    }

    fun reset() = synchronized(lock) {
        buckets.clear()
    }

    private fun limitFor(kind: McpToolKind): Int = when (kind) {
        McpToolKind.READ -> config.readPerMinute
        McpToolKind.WRITE -> config.writePerMinute
        McpToolKind.DESTRUCTIVE -> config.destructivePerMinute
        McpToolKind.ACTION -> Int.MAX_VALUE
    }

    private fun checkWindow(bucket: Bucket, limit: Int, now: Long): RateDecision {
        while (bucket.timestamps.isNotEmpty() && bucket.timestamps.first() <= now - WINDOW_MS) {
            bucket.timestamps.removeFirst()
        }
        if (limit <= 0) return RateDecision(false, WINDOW_MS)
        val oldest = bucket.timestamps.firstOrNull()
        if (oldest != null && bucket.timestamps.size >= limit) {
            return RateDecision(false, (oldest + WINDOW_MS - now).coerceAtLeast(1L))
        }
        bucket.timestamps.addLast(now)
        return RateDecision(true)
    }

    private fun checkAction(bucket: Bucket, now: Long): RateDecision {
        val interval = config.actionIntervalMs
        if (interval <= 0) return RateDecision(true)
        val last = bucket.lastActionAt
        if (last != null && now - last < interval) {
            return RateDecision(false, (interval - (now - last)).coerceAtLeast(1L))
        }
        bucket.lastActionAt = now
        return RateDecision(true)
    }

    private companion object {
        const val WINDOW_MS: Long = 60_000L
    }
}
