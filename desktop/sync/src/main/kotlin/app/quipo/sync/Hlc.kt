package app.quipo.sync

import java.util.Locale

/**
 * 混合逻辑时钟（HLC）。
 *
 * 格式固定 23 个字符（13 位物理时间 + 4 位 counter + 4 位设备后缀，再加两个 `-`）：
 * ```
 * 00068f3a1b2c-0001-d3ab
 * └─13位物理毫秒─┘└计数┘└设备号前4位┘
 * ```
 * 因为每段定长且十六进制，**合法 HLC 的字符串字典序 == 因果序**，可以直接比较、排序、当数据库索引。
 *
 * 为什么不直接用墙钟：两台设备差几分钟很常见，甚至用户手动改时间；
 * 纯墙钟会出现「先改的反而时间更晚」，合并就会丢数据。
 * HLC 保证：同一个设备的两次事件严格递增；收到远端事件后本地一定比它大。
 *
 * P1-1 加固：
 * - [parse]/[normalize]/[isValid] 校验格式（13 位物理 + 4 位计数 + 1~4 位设备号）；
 * - [compare] 先归一化再比较：**畸形 HLC 永远小于合法 HLC**，不能靠字符串巧合「恒胜」；
 * - [Clock] 的 16 位计数到 0xFFFF 后再+1 会进位到物理毫秒（counter 归零），不会掩成 0000 导致 HLC 倒退。
 */
object Hlc {

    const val SEPARATOR = '-'

    /** 16 位逻辑计数上限（4 位十六进制）。 */
    const val MAX_COUNTER = 0xFFFF

    /** 13 位十六进制物理毫秒上限（`%013x` 能表示的最大值）。 */
    const val MAX_PHYSICAL = 0xFFFF_FFFF_FFFFFL

    /** 严格格式：13 位十六进制物理毫秒 - 4 位十六进制计数 - 1~4 位设备号（字母数字）。 */
    private val PATTERN = Regex("^([0-9a-fA-F]{13})-([0-9a-fA-F]{4})-([0-9A-Za-z]{1,4})$")

    /** 解析结果：物理毫秒 + 逻辑计数。 */
    data class Stamp(val physical: Long, val counter: Int)

    fun format(physical: Long, counter: Int, device: String): String =
        String.format(
            Locale.ROOT,
            "%013x-%04x-%s",
            physical,
            counter and MAX_COUNTER,
            device.take(4).ifEmpty { "0000" }
        )

    /**
     * 严格解析 HLC。畸形（长度不对、非十六进制、缺段…）返回 null。
     *
     * 注意：这里要求完整合法格式（与 [normalize] 一致），不再接受缺少前导零的短写法——
     * 短写法在字符串序里会排到合法 HLC 之后，是「畸形 HLC 恒胜」的根源之一。
     */
    fun parse(hlc: String): Stamp? {
        val m = PATTERN.matchEntire(hlc) ?: return null
        val physical = m.groupValues[1].toLong(16)
        val counter = m.groupValues[2].toInt(16)
        return Stamp(physical, counter)
    }

    /**
     * 把合法 HLC 归一化成规范形式（小写、定长、设备号保留前 4 位）；畸形返回 null。
     *
     * 例：`00000000003E8-000A-D3AB` → `00000000003e8-000a-d3ab`。
     */
    fun normalize(hlc: String): String? {
        val m = PATTERN.matchEntire(hlc) ?: return null
        val physical = m.groupValues[1].toLong(16)
        val counter = m.groupValues[2].toInt(16)
        val device = m.groupValues[3].lowercase(Locale.ROOT)
        return format(physical, counter, device)
    }

    /** 是否是合法 HLC（可归一化）。 */
    fun isValid(hlc: String): Boolean = normalize(hlc) != null

    /**
     * HLC 比较：先归一化，再按定长十六进制 + 设备号字典序比较（== 因果序）。
     *
     * - 一边合法、一边畸形 → 合法的大（畸形 HLC 不能恒胜）；
     * - 两边都畸形 → 退回原串字典序，至少保证比较结果是确定的（避免随机胜负）。
     */
    fun compare(a: String, b: String): Int {
        val na = normalize(a)
        val nb = normalize(b)
        return when {
            na != null && nb != null -> na.compareTo(nb)
            na != null -> 1
            nb != null -> -1
            else -> a.compareTo(b)
        }
    }

    fun max(a: String?, b: String?): String? = when {
        a == null -> b
        b == null -> a
        else -> if (compare(a, b) >= 0) a else b
    }

    /**
     * 一台设备的时钟。**不是线程安全的**，调用方需要加锁（SyncEngine 内部串行化）。
     *
     * @param lastHlc 上次持久化的 HLC（可以是任意设备的合法 HLC；会归一化成当前设备号）。
     *                畸形/空串会被忽略，从 0 开始。
     */
    class Clock(
        device: String,
        lastHlc: String? = null,
        /** 允许注入的墙钟，测试用。 */
        private val wallClock: () -> Long = { System.currentTimeMillis() }
    ) {
        val device: String = device.take(4).ifEmpty { "0000" }
        private var physical: Long = 0
        private var counter: Int = 0

        var last: String = ""
            private set

        init {
            val stamp = lastHlc?.let { parse(it) }
            if (stamp != null) {
                physical = stamp.physical
                counter = stamp.counter
                last = format(physical, counter, device)
            }
        }

        /** 本地事件。严格大于上一次返回的 HLC（包括 16 位计数回绕时进位到物理毫秒）。 */
        fun next(): String {
            val wall = wallClock().coerceIn(0L, MAX_PHYSICAL)
            if (wall > physical) {
                physical = wall
                counter = 0
            } else {
                advance()
            }
            last = format(physical, counter, device)
            return last
        }

        /** 收到远端事件后推进本地时钟（返回值可用作本条本地事件的时间戳）。 */
        fun receive(remote: String): String {
            val wall = wallClock().coerceIn(0L, MAX_PHYSICAL)
            val stamp = parse(remote) ?: return next()
            val maxPhysical = maxOf(physical, wall, stamp.physical)
            val desired = when {
                maxPhysical == physical && maxPhysical == stamp.physical ->
                    maxOf(counter, stamp.counter) + 1
                maxPhysical == stamp.physical -> stamp.counter + 1
                maxPhysical == physical -> counter + 1
                else -> 0
            }
            physical = maxPhysical
            if (desired > MAX_COUNTER) {
                // 16 位计数回绕：进位到物理毫秒，而不是把计数掩成 0000 造成 HLC 倒退
                if (physical < MAX_PHYSICAL) {
                    physical += 1
                    counter = 0
                } else {
                    counter = MAX_COUNTER
                }
            } else {
                counter = desired
            }
            last = format(physical, counter, device)
            return last
        }

        /** 同一物理毫秒内计数 +1；计数到顶就进位到下一毫秒。 */
        private fun advance() {
            if (counter < MAX_COUNTER) {
                counter += 1
            } else if (physical < MAX_PHYSICAL) {
                physical += 1
                counter = 0
            }
            // physical 也到 13 位上限（约公元 146000 年）时保持合法值，不再递增
        }
    }
}
