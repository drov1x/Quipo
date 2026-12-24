package app.quipo.data

import android.annotation.SuppressLint
import android.content.Context
import java.security.SecureRandom
import java.util.UUID

/**
 * 同步相关偏好。
 *
 * 现阶段只做「设置界面 + 本地保存」，真正的网络同步还没接 ——
 * 这里先把 deviceId、配对码、同步范围这些"必须提前定下来的东西"落盘，
 * 接算法时不用再改 UI 和数据格式。
 */
object SyncPrefs {

    private const val FILE = "sync"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_AUTO_SYNC = "auto_sync"
    private const val KEY_BACKGROUND_SYNC = "background_sync"
    private const val KEY_PEER_CODE = "peer_code"          // 本机当前展示的配对码
    private const val KEY_PEER_CODE_AT = "peer_code_at"    // 生成时间，用于 2 分钟过期
    /** 配对码有效期：5 分钟。太短的话从另一台设备走过去就过期了。 */
    const val PAIR_CODE_TTL_MS = 5 * 60 * 1000L

    private const val KEY_SHARE_PATH = "share_path"
    private const val KEY_SCOPE_PREFIX = "scope_"          // 各类数据的同步开关
    private const val KEY_SCOPE_DEFAULTS_NORMALIZED = "scope_defaults_normalized_v2"
    const val SCOPE_SETTINGS = "settings"                  // 全局主题色（appearance）所在范围

    private fun prefs(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** 本机设备号：装机时生成一次，之后永不变。 */
    @Synchronized
    @SuppressLint("ApplySharedPref") // 身份必须立刻落盘：apply 的后台写若丢了，并发生成/被 kill 会导致永久「密钥不匹配」
    fun deviceId(context: Context): String {
        val p = prefs(context)
        p.getString(KEY_DEVICE_ID, null)?.let { return it }
        val id = UUID.randomUUID().toString().replace("-", "").take(8)
        // 身份必须立刻落盘：并发生成两个 id、或者写完就被杀进程，都会导致永久「密钥不匹配」
        p.edit().putString(KEY_DEVICE_ID, id).commit()
        return id
    }

    fun lastSyncAt(context: Context): Long = prefs(context).getLong("last_sync_at", 0L)

    fun setLastSyncAt(context: Context, at: Long) {
        prefs(context).edit().putLong("last_sync_at", at).apply()
    }

    fun lastSyncMessage(context: Context): String =
        prefs(context).getString("last_sync_msg", "") ?: ""

    fun setLastSyncMessage(context: Context, msg: String) {
        prefs(context).edit().putString("last_sync_msg", msg).apply()
    }

    fun deviceName(context: Context): String =
        prefs(context).getString(KEY_DEVICE_NAME, null)
            ?: android.os.Build.MODEL.orEmpty().ifBlank { "未命名设备" }

    fun setDeviceName(context: Context, name: String) {
        prefs(context).edit().putString(KEY_DEVICE_NAME, name.take(20)).apply()
    }

    fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
    }

    fun autoSync(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO_SYNC, true)

    fun setAutoSync(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SYNC, value).apply()
    }

    /**
     * 后台同步：用常驻通知的前台服务在 App 退到后台后继续监听 + 定期同步。
     * 默认开；关掉后只有打开 App（前台）时才同步。
     */
    fun backgroundSync(context: Context): Boolean =
        prefs(context).getBoolean(KEY_BACKGROUND_SYNC, true)

    fun setBackgroundSync(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_BACKGROUND_SYNC, value).apply()
    }

    /** 后台同步服务该不该跑：同步启用 + 自动同步 + 后台同步，三者都开。 */
    fun backgroundSyncWanted(context: Context): Boolean =
        enabled(context) && autoSync(context) && backgroundSync(context)

    /** 与某台设备配对后的共享密钥（hex）。局域网交换用它校验。 */
    fun pairSecret(context: Context, peerDeviceId: String): String? {
        if (peerDeviceId.isBlank()) return null
        val raw = prefs(context).getString("secret_$peerDeviceId", null) ?: return null
        val valid = raw.length == 64 && raw.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        if (!valid) {
            // 坏 key（老版本/备份恢复/手工改过）：删掉，让上层走「重新配对」而不是一直 401
            prefs(context).edit().remove("secret_$peerDeviceId").apply()
            return null
        }
        return raw.lowercase()
    }

    /** 当前配对码还剩几秒（0 = 没有或已过期）。 */
    fun pairCodeRemainingSeconds(context: Context): Int {
        val at = prefs(context).getLong(KEY_PEER_CODE_AT, 0L)
        if (at == 0L) return 0
        val elapsed = (System.currentTimeMillis() - at) / 1000
        val left = (PAIR_CODE_TTL_MS / 1000) - elapsed
        return if (left > 0) left.toInt() else 0
    }

    @SuppressLint("ApplySharedPref") // commit=true 由调用方显式要求同步落盘（配对是低频操作）
    fun setPairSecret(context: Context, peerDeviceId: String, secret: String, commit: Boolean = false) {
        val editor = prefs(context).edit().putString("secret_$peerDeviceId", secret)
        // 配对是低频操作，值得同步落盘：响应丢失/进程被杀都会留下半配对状态
        if (commit) editor.commit() else editor.apply()
    }

    /**
     * 配对成功时把「密钥 + 对方地址」一次性原子落盘（并清掉同一地址下的旧设备号）。
     *
     * 不能先写 secret 再写 addr：接收配对的设备 B 的配对页每 1.5s 轮询，若刚好读到
     * 「有 secret、还没 addr」的中间态，会出现 A 能连 B、B 的「同步」按钮却停在
     * 「待连接」的不对称现象。这里同一编辑器一次 commit，避免半配对状态被看到。
     */
    @SuppressLint("ApplySharedPref")
    fun savePeerPairing(
        context: Context,
        peerDeviceId: String,
        secret: String,
        address: String?,
        commit: Boolean = true
    ) {
        val p = prefs(context)
        val editor = p.edit().putString("secret_$peerDeviceId", secret)
        if (!address.isNullOrBlank()) {
            editor.putString("addr_$peerDeviceId", address)
            // 同一地址上换了设备号（重装/清数据后 deviceId 变了）：顺手清掉旧设备号
            p.all.entries
                .filter { (key, value) ->
                    key.startsWith("addr_") && value == address && key != "addr_$peerDeviceId"
                }
                .map { it.key.removePrefix("addr_") }
                .forEach { id ->
                    editor.remove("secret_$id")
                    editor.remove("addr_$id")
                }
        }
        if (commit) editor.commit() else editor.apply()
    }

    /** 配对时记住对方的地址，之后「局域网同步」可以直接连，不必依赖发现。 */
    fun peerAddress(context: Context, peerDeviceId: String): String? =
        prefs(context).getString("addr_$peerDeviceId", null)

    fun setPeerAddress(context: Context, peerDeviceId: String, address: String) {
        prefs(context).edit().putString("addr_$peerDeviceId", address).apply()
    }

    fun removePeer(context: Context, peerDeviceId: String) {
        prefs(context).edit()
            .remove("secret_$peerDeviceId")
            .remove("addr_$peerDeviceId")
            .apply()
    }

    /**
     * 同一个地址上换了设备号（重装/清数据后 deviceId 变了）时，把旧设备号的配对记录清掉。
     *
     * 不清的话列表里会同时有两行同一个地址，点旧的必然 401、而且永远重试。
     */
    fun prunePeersByAddress(context: Context, keepId: String, address: String) {
        val p = prefs(context)
        val stale = p.all.entries
            .filter { (key, value) -> key.startsWith("addr_") && value == address }
            .map { it.key.removePrefix("addr_") }
            .filter { it != keepId }
        if (stale.isEmpty()) return
        val editor = p.edit()
        stale.forEach { id ->
            editor.remove("secret_$id")
            editor.remove("addr_$id")
        }
        editor.apply()
    }

    fun pairedPeers(context: Context): List<String> =
        prefs(context).all.keys.filter { it.startsWith("secret_") }.map { it.removePrefix("secret_") }

    // ---------------- 配对失败限流（滑动窗口 + 指数退避） ----------------

    private const val KEY_PAIR_FAILURE_TIMES = "pair_failure_times" // 失败时间戳（毫秒，逗号分隔）
    private const val LEGACY_PAIR_FAILURES = "pair_failures"         // 旧版本：失败次数
    private const val LEGACY_PAIR_FAILURE_AT = "pair_failure_at"     // 旧版本：最后一次失败时间

    /** 记录到的失败时间戳（毫秒，升序，最多 40 条）；旧版本的计数/时间键会迁移过来。 */
    fun pairFailureTimes(context: Context): List<Long> {
        val p = prefs(context)
        val raw = p.getString(KEY_PAIR_FAILURE_TIMES, null)
        if (raw != null) {
            return raw.split(',')
                .mapNotNull { it.trim().toLongOrNull() }
                .filter { it > 0L }
                .sorted()
        }
        // 兼容旧版本：只有失败次数 + 最后一次失败时间，按同一时刻的连续失败迁移
        val legacyCount = p.getInt(LEGACY_PAIR_FAILURES, 0).coerceIn(0, PairRateLimiter.MAX_FAILURE_RECORDS)
        val legacyAt = p.getLong(LEGACY_PAIR_FAILURE_AT, 0L)
        return if (legacyCount > 0 && legacyAt > 0L) List(legacyCount) { legacyAt } else emptyList()
    }

    /**
     * 记录一次 /pair 失败。
     *
     * 用 commit 同步落盘：如果 apply 还没写完进程就被杀，失败记录会丢，限流会被绕过。
     */
    @Synchronized
    @SuppressLint("ApplySharedPref") // 限流计数必须同步落盘：apply 的后台写若随进程被杀丢掉，限流就被绕过
    fun recordPairFailure(context: Context, now: Long = System.currentTimeMillis()) {
        val times = PairRateLimiter.appendAndPrune(pairFailureTimes(context), now)
        prefs(context).edit()
            .putString(KEY_PAIR_FAILURE_TIMES, times.joinToString(","))
            .remove(LEGACY_PAIR_FAILURES)
            .remove(LEGACY_PAIR_FAILURE_AT)
            .commit()
    }

    /** 距离解除 /pair 限流还剩多少毫秒（0 = 可以尝试配对）。 */
    fun pairLockRemainingMs(context: Context, now: Long = System.currentTimeMillis()): Long =
        PairRateLimiter.lockRemainingMs(pairFailureTimes(context), now)

    /** 配对成功 / 用户换了新配对码后清空失败记录。 */
    @SuppressLint("ApplySharedPref") // 与失败记录同理：清锁定要立刻生效且可跨进程重启
    fun clearPairFailures(context: Context) {
        prefs(context).edit()
            .remove(KEY_PAIR_FAILURE_TIMES)
            .remove(LEGACY_PAIR_FAILURES)
            .remove(LEGACY_PAIR_FAILURE_AT)
            .commit()
    }

    /** 共享目录（文件夹同步）。空串表示用应用自己的外部目录。 */
    fun sharePath(context: Context): String =
        prefs(context).getString(KEY_SHARE_PATH, "") ?: ""

    fun setSharePath(context: Context, path: String) {
        prefs(context).edit().putString(KEY_SHARE_PATH, path.trim()).apply()
    }

    /**
     * 同步范围：true = 参与同步，全部范围默认开启（含 [SCOPE_SETTINGS]：它只控制全局主题色）。
     */
    fun scope(context: Context, key: String): Boolean =
        prefs(context).getBoolean(KEY_SCOPE_PREFIX + key, true)

    fun setScope(context: Context, key: String, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SCOPE_PREFIX + key, value).apply()
    }

    /**
     * 一次性规范化历史 `scope_settings=false`。
     *
     * 改动前 settings 范围没有任何实体，关掉它不可能抑制过数据，因此旧 false 不是有效用户意图；
     * 不规范化会让新上线的主题色同步被无感阻止。标记保证只覆盖历史值一次，之后内部显式配置不再被改。
     */
    fun normalizeLegacyScopes(context: Context) {
        val p = prefs(context)
        if (p.getBoolean(KEY_SCOPE_DEFAULTS_NORMALIZED, false)) return
        val key = KEY_SCOPE_PREFIX + SCOPE_SETTINGS
        if (p.contains(key) && !p.getBoolean(key, true)) {
            p.edit().putBoolean(key, true).commit()
        }
        p.edit().putBoolean(KEY_SCOPE_DEFAULTS_NORMALIZED, true).commit()
    }

    /**
     * 生成一个新的 6 位配对码（5 分钟过期，重新生成即可）。
     *
     * 用 [SecureRandom] 而不是 Kotlin 的 Random：配对码是局域网里唯一的配对凭证，
     * 可预测的伪随机序列会让 6 位码（90 万种）被直接算出来。
     */
    @SuppressLint("ApplySharedPref") // 新码 + 清零失败计数一起同步落盘：避免界面已显示新码、进程被杀后旧码/旧锁定又回来
    fun newPairCode(context: Context): String {
        val p = prefs(context)
        val previous = p.getString(KEY_PEER_CODE, null)
        var code: String
        do {
            code = (secureRandom.nextInt(900_000) + 100_000).toString()
        } while (code == previous)
        p.edit()
            .putString(KEY_PEER_CODE, code)
            .putLong(KEY_PEER_CODE_AT, System.currentTimeMillis())
            // 换新码 = 用户想重新开始，把「尝试太多」的锁定一起清掉
            .remove(KEY_PAIR_FAILURE_TIMES)
            .remove(LEGACY_PAIR_FAILURES)
            .remove(LEGACY_PAIR_FAILURE_AT)
            .commit()
        return code
    }

    /** 当前展示中的配对码；过期返回 null。 */
    fun currentPairCode(context: Context): String? {
        val p = prefs(context)
        val code = p.getString(KEY_PEER_CODE, null) ?: return null
        val at = p.getLong(KEY_PEER_CODE_AT, 0L)
        val expired = System.currentTimeMillis() - at > PAIR_CODE_TTL_MS
        return if (expired) null else code
    }

    private val secureRandom: SecureRandom by lazy { SecureRandom() }
}

/**
 * /pair 失败限流的纯计算部分（滑动窗口 + 指数退避）。
 *
 * 规则：
 * - 5 分钟窗口内失败达到 5 次 → 从最后一次失败起锁 60 秒；
 * - 锁到期后再次失败（窗口内累计 6 次）→ 锁 120 秒，之后 240 / 480 / 960…，封顶 15 分钟；
 * - 窗口外的失败自动过期；配对成功或用户换新配对码后清零。
 *
 * 独立成纯函数、时间由调用方注入，方便单测覆盖窗口过期/退避封顶等边界。
 */
internal object PairRateLimiter {
    const val MAX_FAILURES = 5
    const val WINDOW_MS = 5 * 60 * 1000L
    const val BASE_LOCK_MS = 60 * 1000L
    const val MAX_LOCK_MS = 15 * 60 * 1000L
    const val MAX_FAILURE_RECORDS = 40

    /** 给定失败时间戳与当前时间，返回还需锁定的毫秒数（0 = 未锁定）。 */
    fun lockRemainingMs(failureTimes: List<Long>, now: Long): Long {
        val recent = inWindow(failureTimes, now)
        if (recent.size < MAX_FAILURES) return 0L
        val last = recent.last()
        val extra = (recent.size - MAX_FAILURES).coerceIn(0, 4)
        val lockMs = (BASE_LOCK_MS shl extra).coerceAtMost(MAX_LOCK_MS)
        return (last + lockMs - now).coerceAtLeast(0L)
    }

    /** 追加一次失败时间戳并裁掉窗口外/超出上限的记录（返回升序列表）。 */
    fun appendAndPrune(failureTimes: List<Long>, now: Long): List<Long> =
        (inWindow(failureTimes, now) + now).takeLast(MAX_FAILURE_RECORDS)

    private fun inWindow(failureTimes: List<Long>, now: Long): List<Long> =
        failureTimes.filter { it > now - WINDOW_MS && it <= now }.sorted()
}
