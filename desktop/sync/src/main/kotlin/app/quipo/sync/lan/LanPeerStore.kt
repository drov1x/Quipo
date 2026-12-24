package app.quipo.sync.lan

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger

/**
 * `/pair` 失败限流参数（toPC §10.2）：
 *
 * - `windowMs` 窗口内失败达到 `maxFailures` 次 → 从最后一次失败起锁 `baseLockMs`；
 * - 窗口内继续失败 → 锁定时长翻倍（60s → 120s → 240s → 480s → 960s…），封顶 `maxLockMs`；
 * - 窗口外的失败自动过期；配对成功或生成新配对码后清零。
 *
 * 默认值就是协议值：5 次 / 5 分钟 / 60 秒起 / 15 分钟封顶。
 * 测试可以传入更小的阈值，不必真的等 5 分钟。
 */
data class LanPairRateLimit(
    val maxFailures: Int = 5,
    val windowMs: Long = 5 * 60 * 1000L,
    val baseLockMs: Long = 60 * 1000L,
    val maxLockMs: Long = 15 * 60 * 1000L,
    val maxFailureRecords: Int = 40,
) {
    init {
        require(maxFailures >= 1) { "maxFailures 必须 >= 1" }
        require(windowMs > 0L) { "windowMs 必须 > 0" }
        require(baseLockMs > 0L) { "baseLockMs 必须 > 0" }
        require(maxLockMs > 0L) { "maxLockMs 必须 > 0" }
        require(maxFailureRecords >= maxFailures) { "maxFailureRecords 必须 >= maxFailures" }
    }
}

/**
 * 配对关系与配对状态的本地持久化（线程安全、文件后端 JSON，不依赖 Android）。
 *
 * 文件内容（单个 JSON 对象，原子替换写入）：
 * ```json
 * {
 *   "version": 1,
 *   "localName": "Windows PC",
 *   "pairCode": "123456",
 *   "pairCodeIssuedAt": 1765000000000,
 *   "pairFailureTimes": [1765000000000],
 *   "peers": {
 *     "a1b2c3d4": {
 *       "name": "Pixel",
 *       "address": "192.168.1.20:45871",
 *       "secretHex": "<64 位 hex>",
 *       "pairedAt": 1765000000000
 *     }
 *   }
 * }
 * ```
 *
 * 约定：
 * - 所有修改都在锁内“生成新状态 → 落盘 → 提交内存”，落盘失败不会留下半写入的配对；
 * - 配对码 / 失败记录 / 本机设备名也一起持久化，重启后仍能限流；
 * - 文件损坏时把原文件改名为 `*.corrupt` 并从空状态启动（重新配对即可恢复），
 *   不让一个坏文件把应用启动卡死；
 * - `secretHex` 是 32 字节随机数的 64 位小写 hex；加载时跳过非法条目。
 *
 * @param file 存储路径（例如应用数据目录下的 `lan-pair.json`）；父目录不存在会在首次写入时创建。
 * @param pairCodeTtlMs 配对码有效期，默认 5 分钟；测试可注入更短值。
 * @param clock 当前时间（毫秒），测试可注入假时钟验证 TTL / 退避，不必 sleep。
 */
class LanPeerStore(
    private val file: File,
    private val pairCodeTtlMs: Long = PAIR_CODE_TTL_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    init {
        require(pairCodeTtlMs > 0L) { "pairCodeTtlMs 必须 > 0" }
    }

    /** 一台已配对设备。`secretHex` 与 `secret` 是同一个值的两种叫法。 */
    data class Peer(
        val deviceId: String,
        val name: String,
        val address: String,
        val secretHex: String,
        val pairedAt: Long,
    ) {
        val secret: String get() = secretHex

        /** 地址中的 host（解析失败为 null）；方便上层展示/重连。 */
        val host: String? get() = LanAddress.parse(address)?.host

        /** 地址中的 port（解析失败为 null）。 */
        val port: Int? get() = LanAddress.parse(address)?.port
    }

    /** [attemptPair] 的结果。 */
    sealed class PairAttemptResult {
        /** 当前处于配对限流中；`remainingMs` 是还差的毫秒数。 */
        data class Locked(val remainingMs: Long) : PairAttemptResult()

        /** 配对码错误/过期；本次失败已计入限流。 */
        object BadCode : PairAttemptResult()

        /** 配对成功；新 secret 已落盘，peer 已保存（含地址）。 */
        data class Success(val peer: Peer) : PairAttemptResult()
    }

    private data class State(
        val localName: String = "",
        val pairCode: String? = null,
        val pairCodeIssuedAt: Long = 0L,
        val pairFailureTimes: List<Long> = emptyList(),
        val peers: Map<String, Peer> = emptyMap(),
    )

    private val lock = Any()
    private var state: State = loadState()

    // ---------------- 已配对设备 ----------------

    /** 所有已配对设备（按 deviceId 排序）。 */
    fun peers(): List<Peer> = synchronized(lock) {
        state.peers.values.sortedBy { it.deviceId }
    }

    fun peer(deviceId: String): Peer? = synchronized(lock) {
        state.peers[deviceId.trim()]
    }

    /** 该设备对应的 64 位 hex 共享密钥；不存在/损坏返回 null。 */
    fun secret(deviceId: String): String? = peer(deviceId)?.secretHex?.takeIf { LanCrypto.isValidSecretHex(it) }

    /**
     * 按地址找已配对设备（用于客户端 `sync(address)`）。
     * 同一地址理论上只有一台设备（配对时按地址清理旧条目）；万一有多条，取最近配对的。
     */
    fun peerForAddress(address: String, defaultPort: Int = LanAddress.DEFAULT_PORT): Peer? = synchronized(lock) {
        val target = LanAddress.parse(address, defaultPort) ?: return@synchronized null
        state.peers.values
            .filter { LanAddress.sameEndpoint(it.address, target.toString(), defaultPort) }
            .maxByOrNull { it.pairedAt }
    }

    /**
     * 新增或更新一台设备。
     *
     * @param secretHex 64 位 hex（大小写均可，按小写保存）；非法直接抛 [IllegalArgumentException]。
     * @param pruneSameAddress 为 true 时顺带删掉同一地址上的其它旧设备号（重装后的幽灵条目）；
     *        配对流程会传 true，普通更新默认 false。
     * @param pairedAt 配对时间；<= 0 时使用当前时钟。
     */
    fun upsertPeer(
        deviceId: String,
        name: String,
        address: String,
        secretHex: String,
        pairedAt: Long = clock(),
        pruneSameAddress: Boolean = false,
    ): Peer = synchronized(lock) {
        require(LanCrypto.isValidDeviceId(deviceId)) { "设备号必须是 1–64 位 [A-Za-z0-9_-]" }
        require(LanCrypto.isValidSecretHex(secretHex)) { "共享密钥必须是 64 位 hex" }
        val peer = Peer(
            deviceId = deviceId,
            name = name.trim().take(MAX_DEVICE_NAME_LENGTH),
            address = normalizeAddress(address),
            secretHex = secretHex.trim().lowercase(Locale.ROOT),
            pairedAt = if (pairedAt > 0L) pairedAt else clock(),
        )
        val peers = LinkedHashMap(state.peers)
        if (pruneSameAddress && peer.address.isNotEmpty()) {
            peers.entries.removeIf { (id, other) ->
                id != deviceId && LanAddress.sameEndpoint(other.address, peer.address)
            }
        }
        peers[deviceId] = peer
        commit(state.copy(peers = peers))
        peer
    }

    /** 更新已配对设备的地址；设备不存在返回 false。空串表示清空地址。 */
    fun setPeerAddress(deviceId: String, address: String): Boolean = synchronized(lock) {
        val id = deviceId.trim()
        val existing = state.peers[id] ?: return@synchronized false
        val normalized = normalizeAddress(address)
        if (existing.address == normalized) return@synchronized true
        val peers = LinkedHashMap(state.peers)
        peers[id] = existing.copy(address = normalized)
        commit(state.copy(peers = peers))
        true
    }

    /** 删除一台已配对设备；返回是否真的删掉了。 */
    fun removePeer(deviceId: String): Boolean = synchronized(lock) {
        val id = deviceId.trim()
        if (!state.peers.containsKey(id)) return@synchronized false
        val peers = LinkedHashMap(state.peers)
        peers.remove(id)
        commit(state.copy(peers = peers))
        true
    }

    /** 清空所有已配对设备；返回删除数量。 */
    fun clearPeers(): Int = synchronized(lock) {
        val count = state.peers.size
        if (count == 0) return@synchronized 0
        commit(state.copy(peers = emptyMap()))
        count
    }

    /**
     * 删除指向同一地址、但不是 [keepId] 的旧配对记录；返回删除数量。
     * 同一地址换设备号（重装/清数据）时调用，避免列表里出现永远 401 的幽灵条目。
     */
    fun prunePeersByAddress(
        keepId: String,
        address: String,
        defaultPort: Int = LanAddress.DEFAULT_PORT,
    ): Int = synchronized(lock) {
        val target = LanAddress.parse(address, defaultPort) ?: return@synchronized 0
        val stale = state.peers.entries.filter { (id, peer) ->
            id != keepId && LanAddress.sameEndpoint(peer.address, target.toString(), defaultPort)
        }
        if (stale.isEmpty()) return@synchronized 0
        val peers = LinkedHashMap(state.peers)
        stale.forEach { peers.remove(it.key) }
        commit(state.copy(peers = peers))
        stale.size
    }

    // ---------------- 本机设备名 ----------------

    /** 持久化的本机展示名；默认空串（此时服务端/客户端回退到 [LanSyncHost.deviceName]）。 */
    fun localDeviceName(): String = synchronized(lock) { state.localName }

    /** 设置本机展示名（trim 后最多 64 字符；空串表示交回 `LanSyncHost.deviceName()` 决定）。 */
    fun setLocalDeviceName(name: String) = synchronized(lock) {
        val normalized = name.trim().take(MAX_DEVICE_NAME_LENGTH)
        if (normalized == state.localName) return@synchronized
        commit(state.copy(localName = normalized))
    }

    // ---------------- 配对码 ----------------

    /**
     * 生成新的 6 位配对码（5 分钟有效，SecureRandom），并清零失败记录/限流。
     * 新码保证与上一个不同。
     */
    fun newPairCode(now: Long = clock()): String = synchronized(lock) {
        val previous = state.pairCode
        var code: String
        do {
            code = LanCrypto.randomPairCode()
        } while (code == previous)
        commit(
            state.copy(
                pairCode = code,
                pairCodeIssuedAt = now,
                pairFailureTimes = emptyList(),
            )
        )
        code
    }

    /** [newPairCode] 的别名，语义相同：生成并安装一个新配对码。 */
    fun generatePairCode(now: Long = clock()): String = newPairCode(now)

    /** 当前有效配对码；没有生成或已过期返回 null。 */
    fun currentPairCode(now: Long = clock()): String? = synchronized(lock) {
        activePairCode(state, now)
    }

    /** 当前有效配对码的过期时间戳；没有有效码返回 null。 */
    fun pairCodeExpiresAt(now: Long = clock()): Long? = synchronized(lock) {
        if (activePairCode(state, now) == null) null else state.pairCodeIssuedAt + pairCodeTtlMs
    }

    /** 当前配对码还剩多少毫秒（0 = 没有或已过期）；UI 倒计时用。 */
    fun pairCodeRemainingMs(now: Long = clock()): Long = synchronized(lock) {
        val code = activePairCode(state, now) ?: return@synchronized 0L
        if (code.isEmpty()) 0L else (state.pairCodeIssuedAt + pairCodeTtlMs - now).coerceAtLeast(0L)
    }

    /** 作废当前配对码（不影响失败记录/限流）。 */
    fun clearPairCode() = synchronized(lock) {
        if (state.pairCode == null) return@synchronized
        commit(state.copy(pairCode = null, pairCodeIssuedAt = 0L))
    }

    // ---------------- 配对失败限流 ----------------

    /** 距离解除 `/pair` 限流还剩多少毫秒（0 = 可以尝试）。 */
    fun pairLockRemainingMs(
        now: Long = clock(),
        rateLimit: LanPairRateLimit = LanPairRateLimit(),
    ): Long = synchronized(lock) {
        lockRemainingMsLocked(state.pairFailureTimes, now, rateLimit)
    }

    /**
     * 记录一次配对失败（低层入口；服务端走 [attemptPair] 的原子校验）。
     * 返回记录后仍需锁定的毫秒数（0 = 尚未触发锁定）。
     */
    fun recordPairFailure(
        now: Long = clock(),
        rateLimit: LanPairRateLimit = LanPairRateLimit(),
    ): Long = synchronized(lock) {
        val failures = appendFailureLocked(state.pairFailureTimes, now, rateLimit)
        commit(state.copy(pairFailureTimes = failures))
        lockRemainingMsLocked(failures, now, rateLimit)
    }

    /** 清零配对失败记录/限流（配对成功或换新码时自动调用）。 */
    fun clearPairFailures() = synchronized(lock) {
        if (state.pairFailureTimes.isEmpty()) return@synchronized
        commit(state.copy(pairFailureTimes = emptyList()))
    }

    /**
     * 原子地完成一次 `/pair` 校验：检查锁定 → 校验配对码 → 失败计数或成功发密钥并存 peer。
     *
     * 整个过程在 store 锁内完成并同步落盘，因此并发猜码不会因为读到同一个旧计数而多试几次。
     *
     * @param code 客户端提交的配对码（会 trim）；null/空串按错误处理。
     * @param peerId 对端设备号；服务端应先用 `[A-Za-z0-9_-]{1,64}` 校验并拒绝非法值（400）。
     *        这里遇到非法 peerId 时不会记录失败，直接返回 [PairAttemptResult.BadCode]。
     * @param name 可选的对端展示名（协议扩展字段；Android 不发送，PC↔PC 会发送）。
     * @param address 对端可达地址（`ip:port`）；非法/空则回退用调用方给的 remote 地址。
     */
    fun attemptPair(
        code: String?,
        peerId: String,
        name: String = "",
        address: String = "",
        now: Long = clock(),
        rateLimit: LanPairRateLimit = LanPairRateLimit(),
    ): PairAttemptResult = synchronized(lock) {
        val locked = lockRemainingMsLocked(state.pairFailureTimes, now, rateLimit)
        if (locked > 0L) return@synchronized PairAttemptResult.Locked(locked)

        val expected = activePairCode(state, now)
        val given = code?.trim()
        val codeOk = expected != null && given != null && LanCrypto.constantTimeEquals(given, expected)
        if (!codeOk) {
            val failures = appendFailureLocked(state.pairFailureTimes, now, rateLimit)
            commit(state.copy(pairFailureTimes = failures))
            return@synchronized PairAttemptResult.BadCode
        }
        // 配对码对了，但设备号非法：服务端正常会先返回 400；这里不计失败，避免被畸形请求锁死。
        if (!LanCrypto.isValidDeviceId(peerId)) return@synchronized PairAttemptResult.BadCode

        val existing = state.peers[peerId]
        val finalName = name.trim().take(MAX_DEVICE_NAME_LENGTH).ifBlank { existing?.name.orEmpty() }
        val finalAddress = normalizeAddress(address).ifBlank { existing?.address.orEmpty() }
        val peer = Peer(
            deviceId = peerId,
            name = finalName,
            address = finalAddress,
            secretHex = LanCrypto.randomSecretHex(),
            pairedAt = now,
        )
        val peers = LinkedHashMap(state.peers)
        if (peer.address.isNotEmpty()) {
            peers.entries.removeIf { (id, other) ->
                id != peerId && LanAddress.sameEndpoint(other.address, peer.address)
            }
        }
        peers[peerId] = peer
        // 配对成功：发新密钥 + 清零失败记录，一次落盘。
        commit(state.copy(peers = peers, pairFailureTimes = emptyList()))
        PairAttemptResult.Success(peer)
    }

    // ---------------- 持久化 ----------------

    private fun commit(next: State) {
        persistState(next)
        state = next
    }

    private fun activePairCode(s: State, now: Long): String? {
        val code = s.pairCode ?: return null
        if (s.pairCodeIssuedAt <= 0L) return null
        if (now - s.pairCodeIssuedAt > pairCodeTtlMs) return null
        return code
    }

    private fun lockRemainingMsLocked(
        failureTimes: List<Long>,
        now: Long,
        limit: LanPairRateLimit,
    ): Long {
        val recent = failureTimes.filter { it > now - limit.windowMs && it <= now }.sorted()
        if (recent.size < limit.maxFailures) return 0L
        val last = recent.last()
        val lockMs = lockMsFor(recent.size, limit)
        return (last + lockMs - now).coerceAtLeast(0L)
    }

    private fun lockMsFor(failureCount: Int, limit: LanPairRateLimit): Long {
        val extra = (failureCount - limit.maxFailures).coerceIn(0, MAX_BACKOFF_DOUBLINGS)
        var lockMs = limit.baseLockMs
        repeat(extra) {
            if (lockMs < limit.maxLockMs) {
                lockMs = if (lockMs > Long.MAX_VALUE / 2) Long.MAX_VALUE else lockMs * 2
            }
        }
        return lockMs.coerceAtMost(limit.maxLockMs)
    }

    private fun appendFailureLocked(
        failureTimes: List<Long>,
        now: Long,
        limit: LanPairRateLimit,
    ): List<Long> {
        val recent = failureTimes.filter { it > now - limit.windowMs && it <= now }.sorted()
        val capacity = maxOf(limit.maxFailureRecords, limit.maxFailures).coerceAtLeast(1)
        return (recent + now).sorted().takeLast(capacity)
    }

    private fun normalizeAddress(address: String): String {
        val raw = address.trim()
        if (raw.isEmpty()) return ""
        return LanAddress.canonical(raw, LanAddress.DEFAULT_PORT) ?: raw.take(MAX_ADDRESS_LENGTH)
    }

    private fun loadState(): State {
        if (!file.isFile) return State()
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (e: IOException) {
            logger.log(Level.WARNING, "读取配对存储失败: $file", e)
            return State()
        }
        return try {
            decodeState(text)
        } catch (e: RuntimeException) {
            logger.log(Level.WARNING, "配对存储内容损坏，已隔离并重新开始: $file", e)
            quarantineCorruptFile()
            State()
        }
    }

    private fun decodeState(text: String): State {
        val root = LanJson.parseObject(text) ?: throw IllegalArgumentException("顶层不是 JSON 对象")
        val localName = (root["localName"] as? String)?.trim()?.take(MAX_DEVICE_NAME_LENGTH) ?: ""
        val issuedAt = (root["pairCodeIssuedAt"] as? Number)?.toLong() ?: 0L
        val rawCode = (root["pairCode"] as? String)?.trim()
        val pairCode = rawCode?.takeIf { c -> isValidPairCode(c) && issuedAt > 0L }
        val failures = (root["pairFailureTimes"] as? List<*>)
            ?.mapNotNull { (it as? Number)?.toLong() }
            ?.filter { it > 0L }
            ?.sorted()
            ?: emptyList()

        val peersRaw = root["peers"]
        if (peersRaw != null && peersRaw !is Map<*, *>) throw IllegalArgumentException("peers 不是对象")
        val peers = LinkedHashMap<String, Peer>()
        (peersRaw as? Map<*, *>)?.forEach { (rawKey, rawValue) ->
            val id = rawKey as? String ?: return@forEach
            val item = rawValue as? Map<*, *> ?: return@forEach
            if (!LanCrypto.isValidDeviceId(id)) return@forEach
            val secret = ((item["secretHex"] as? String) ?: (item["secret"] as? String))
                ?.trim()
                ?.lowercase(Locale.ROOT)
                ?: return@forEach
            if (!LanCrypto.isValidSecretHex(secret)) return@forEach
            val name = (item["name"] as? String)?.trim()?.take(MAX_DEVICE_NAME_LENGTH) ?: ""
            val address = normalizeAddress((item["address"] as? String).orEmpty())
            val pairedAt = (item["pairedAt"] as? Number)?.toLong() ?: 0L
            peers[id] = Peer(id, name, address, secret, pairedAt)
        }
        return State(
            localName = localName,
            pairCode = pairCode,
            pairCodeIssuedAt = if (pairCode != null) issuedAt else 0L,
            pairFailureTimes = failures,
            peers = peers,
        )
    }

    private fun encodeState(s: State): String {
        val peers = LinkedHashMap<String, Any?>()
        s.peers.toSortedMap().forEach { (id, peer) ->
            peers[id] = linkedMapOf(
                "name" to peer.name,
                "address" to peer.address,
                "secretHex" to peer.secretHex,
                "pairedAt" to peer.pairedAt,
            )
        }
        val root = linkedMapOf<String, Any?>(
            "version" to STORE_VERSION,
            "localName" to s.localName,
            "pairCode" to s.pairCode,
            "pairCodeIssuedAt" to s.pairCodeIssuedAt,
            "pairFailureTimes" to s.pairFailureTimes,
            "peers" to peers,
        )
        return LanJson.write(root)
    }

    private fun persistState(next: State) {
        val target = file.absoluteFile
        val parent = target.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("无法创建配对存储目录: $parent")
        }
        val tmp = File(parent ?: target, "${target.name}.${UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(encodeState(next), Charsets.UTF_8)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            // 移动成功后 tmp 已不存在；失败时清掉临时文件，避免留下一堆 .tmp。
            runCatching { Files.deleteIfExists(tmp.toPath()) }
        }
    }

    private fun quarantineCorruptFile() {
        runCatching {
            val source = file.absoluteFile
            if (!source.isFile) return
            val parent = source.parentFile ?: return
            var target = File(parent, "${source.name}.corrupt")
            if (target.exists()) target = File(parent, "${source.name}.corrupt.${System.currentTimeMillis()}")
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val STORE_VERSION: Int = 1
        const val PAIR_CODE_TTL_MS: Long = 5 * 60 * 1000L
        const val PAIR_CODE_LENGTH: Int = 6
        const val MAX_DEVICE_NAME_LENGTH: Int = 64
        const val MAX_ADDRESS_LENGTH: Int = 300

        /** 指数退避最多翻倍这么多次（之后由 maxLockMs 封顶）。 */
        private const val MAX_BACKOFF_DOUBLINGS: Int = 20

        private val logger: Logger = Logger.getLogger(LanPeerStore::class.java.name)

        /** 是否为合法的 6 位数字配对码。 */
        internal fun isValidPairCode(code: String): Boolean =
            code.length == PAIR_CODE_LENGTH && code.all { it in '0'..'9' }
    }
}
