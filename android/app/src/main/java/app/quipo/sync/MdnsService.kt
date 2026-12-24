package app.quipo.sync

import java.net.BindException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 自实现的 DNS-SD / mDNS 广播与发现（纯 JDK，无 Android 依赖），替代系统 `NsdManager`。
 *
 * 为什么不用 `NsdManager`：真机上 Android 之间的 NSD 注册/解析不稳定（解析报
 * `Key cannot be empty`、刷新搜索后新 listener 收不到旧设备缓存、只在重新注册时可见）。
 * PC 端已有同一套自实现且能稳定发现，这里直接对齐 Windows `MdnsService` 的线格式：
 *
 * - 服务类型：`_dshsync._tcp.local`；实例名：`dshsync-<deviceId>`；
 * - SRV 目标 `<hostLabel>.local`（默认 `android-<deviceId>.local`）+ 对应 A 记录（本机局域网 IPv4）；
 * - TXT：`deviceId=<id>`、`name=<展示名>`、`platform=android`（Windows 端 `platform=windows`）；
 * - 响应 PTR / SRV / TXT / A / ANY 查询，支持压缩指针、QU 位、老式单播查询（源端口 ≠ 5353）；
 * - 主动查询 `_dshsync._tcp.local` 的 PTR（3s）并周期通告（15s）；发现缓存 ~20s 过期；
 * - 收到只有 PTR 的应答时主动补查 SRV / TXT / A，不依赖对端把附加记录塞进 PTR 应答。
 *
 * 同一进程里由 [LanSync] 共用一个实例：广播与发现共用同一个 5353 socket，`setAdvertising`
 * 只切"是否应答查询/主动通告"，发现能力始终保留。
 *
 * 安全边界：mDNS 只做发现，不传输数据，也不鉴权；配对仍要 6 位配对码 + HMAC。
 * Android 侧绝不把 mDNS 发现到的地址自动写进已配对设备的地址（见 [PeerDiscoveryPolicy]）。
 *
 * 测试用 [MdnsConfig] 指定私有组播组/端口与 127.0.0.1，避免依赖本机 5353 端口与其他 mDNS 软件。
 */
internal class MdnsService(
    private val deviceId: String,
    private val deviceName: () -> String,
    private val port: Int,
    private val config: MdnsConfig = MdnsConfig(),
    private val onPeer: ((DiscoveredPeer) -> Unit)? = null,
    advertise: Boolean = true
) : AutoCloseable {

    data class MdnsConfig(
        val group: String = "224.0.0.251",
        val port: Int = 5353,
        val serviceType: String = "_dshsync._tcp",
        val instancePrefix: String = "dshsync-",
        val ttlSeconds: Int = 120,
        val queryIntervalMs: Long = 3_000L,
        val announceIntervalMs: Long = 15_000L,
        val expireMs: Long = 20_000L,
        /** 广播的 IPv4（null = 自动选本机局域网 IPv4）；测试可固定成 127.0.0.1。 */
        val advertiseAddresses: List<String>? = null,
        /** SRV 目标主机名（不含 .local）；默认按 deviceId 唯一命名。 */
        val hostLabel: String? = null
    )

    data class DiscoveredPeer(
        val deviceId: String,
        val name: String,
        val address: String,
        val lastSeen: Long
    )

    private data class ServiceEntry(
        val instance: String,
        var port: Int? = null,
        var target: String? = null,
        var txtName: String? = null,
        var txtDeviceId: String? = null,
        var lastSeen: Long = 0L,
        var lastSrvQueryAt: Long = 0L,
        var lastTxtQueryAt: Long = 0L,
        var lastAQueryAt: Long = 0L
    )

    private data class HostEntry(
        val addresses: LinkedHashSet<String> = LinkedHashSet(),
        var lastSeen: Long = 0L
    )

    private val running = AtomicBoolean(false)
    /** 是否对外广播（应答查询 + 主动通告）；发现会话只读，不受影响。 */
    @Volatile private var advertising: Boolean = advertise
    @Volatile private var forceAnnounce: Boolean = false
    private val stateLock = Any()
    private val services = LinkedHashMap<String, ServiceEntry>()
    private val hosts = LinkedHashMap<String, HostEntry>()
    private var lastNotified: Map<String, DiscoveredPeer> = emptyMap()

    private var socket: MulticastSocket? = null
    private var thread: Thread? = null
    @Volatile
    private var error: String? = null

    val serviceTypeFqdn: String = config.serviceType.trimEnd('.') + ".local"
    val instanceLabel: String = config.instancePrefix + deviceId
    val instanceFqdn: String = "$instanceLabel.$serviceTypeFqdn"
    val hostLabel: String = config.hostLabel ?: "android-$deviceId"
    val hostTarget: String = "$hostLabel.local"
    private val groupAddress: InetAddress = InetAddress.getByName(config.group)

    val isRunning: Boolean get() = running.get()
    val isAdvertising: Boolean get() = advertising
    val lastError: String? get() = error

    /** 本机广播的 IPv4（用于 A 记录）。 */
    val advertiseAddresses: List<String> = (config.advertiseAddresses ?: preferredLocalAddresses())
        .filter { it.isNotBlank() }
        .distinct()
        .ifEmpty { listOf("127.0.0.1") }

    // ---------------- 生命周期 ----------------

    @Synchronized
    fun start(): Boolean {
        if (running.get()) return true
        error = null
        var s: MulticastSocket? = null
        try {
            s = MulticastSocket(null as SocketAddress?)
            s.reuseAddress = true
            s.bind(InetSocketAddress(config.port))
            s.timeToLive = 255
            // false = 允许回环：同一台机器上的两个实例/测试才能互相看见，也避免部分机型收不到自己的组播
            runCatching { s.loopbackMode = false }
            val iface = MdnsNetwork.chooseInterface(advertiseAddresses)
            if (iface != null) {
                runCatching { s.networkInterface = iface }
                val joined = runCatching {
                    s.joinGroup(InetSocketAddress(groupAddress, config.port), iface)
                }.isSuccess
                if (!joined) {
                    runCatching { s.joinGroup(groupAddress) }.getOrThrow()
                }
            } else {
                s.joinGroup(groupAddress)
            }
            s.soTimeout = RECEIVE_TIMEOUT_MS
            socket = s
            running.set(true)
            thread = Thread({ loop(s) }, "quipo-mdns").apply {
                isDaemon = true
                start()
            }
            return true
        } catch (t: Throwable) {
            error = describeStartFailure(t)
            running.set(false)
            runCatching { s?.close() }
            socket = null
            return false
        }
    }

    private fun describeStartFailure(t: Throwable): String {
        val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return when (t) {
            is BindException -> "mDNS 端口 ${config.port} 绑定失败（$reason）"
            is SocketException -> "mDNS 组播/网卡不可用（$reason）"
            else -> "mDNS 启动失败（$reason）"
        }
    }

    fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        val t = synchronized(this) { thread.also { thread = null } }
        runCatching { t?.join(STOP_JOIN_TIMEOUT_MS) }
        synchronized(this) { socket = null }
        synchronized(stateLock) {
            services.clear()
            hosts.clear()
            lastNotified = emptyMap()
        }
    }

    override fun close() = stop()

    /** 切换"是否对外广播"：不重建 socket，只影响应答查询与主动通告。 */
    fun setAdvertising(enabled: Boolean) {
        if (advertising == enabled) return
        advertising = enabled
        if (enabled) forceAnnounce = true
    }

    /** 当前发现到的其他设备（按 deviceId 去重，过滤自己与过期项）。 */
    fun discovered(): List<DiscoveredPeer> {
        val now = System.currentTimeMillis()
        return synchronized(stateLock) { snapshotLocked(now) }
    }

    // ---------------- 网络循环 ----------------

    private fun loop(s: MulticastSocket) {
        val buffer = ByteArray(MAX_PACKET_BYTES)
        var lastQueryAt = 0L
        var lastAnnounceAt = Long.MIN_VALUE
        try {
            while (running.get() && !s.isClosed) {
                val now = System.currentTimeMillis()
                if (advertising &&
                    (forceAnnounce || lastAnnounceAt == Long.MIN_VALUE ||
                        now - lastAnnounceAt >= config.announceIntervalMs)
                ) {
                    forceAnnounce = false
                    lastAnnounceAt = now
                    runCatching { sendAnnouncement(s) }
                }
                if (now - lastQueryAt >= config.queryIntervalMs) {
                    runCatching { sendQuery(s) }
                    lastQueryAt = now
                }
                // 兜底：即使对端只回 PTR / 丢了响应，也周期性补查未解析完的 SRV/TXT/A
                runCatching { sendFollowUps(s, now) }
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    s.receive(packet)
                } catch (e: SocketTimeoutException) {
                    continue
                }
                runCatching { handlePacket(s, packet) }
            }
        } catch (e: SocketException) {
            if (running.get()) error = "mDNS 接收中断（${e.message ?: "socket 已关闭"}）"
        } catch (t: Throwable) {
            if (running.get()) error = "mDNS 接收异常（${t.message ?: t.javaClass.simpleName}）"
        } finally {
            // 线程无论怎么退出都不能让 isRunning 继续报 true，否则上层 watchdog 不会重建
            running.set(false)
            runCatching { s.close() }
        }
    }

    private fun handlePacket(s: MulticastSocket, packet: DatagramPacket) {
        if (packet.length <= 0 || packet.length > MAX_PACKET_BYTES) return
        val bytes = packet.data.copyOf(packet.length)
        val msg = runCatching { MdnsDns.decode(bytes) }.getOrNull() ?: return
        val records = msg.answers + msg.authorities + msg.additionals
        if (records.isNotEmpty()) {
            processRecords(records)
            // 不依赖对端在 PTR 应答里附带 SRV/TXT/A：收到 PTR 后若信息不全，立刻按实例补查
            sendFollowUps(s, System.currentTimeMillis())
            notifyPeers()
        }
        if (!msg.isResponse && msg.questions.isNotEmpty()) {
            answerQueries(s, msg, packet)
        }
    }

    // ---------------- 响应查询 ----------------

    private fun answerQueries(s: MulticastSocket, msg: MdnsDns.Message, packet: DatagramPacket) {
        if (!advertising) return
        val ttl = config.ttlSeconds
        val answers = ArrayList<MdnsDns.Record>()
        val additionals = ArrayList<MdnsDns.Record>()
        msg.questions.forEach { q ->
            val qn = q.name.trimEnd('.')
            when {
                MdnsDns.nameEquals(qn, serviceTypeFqdn) && (q.type == MdnsDns.TYPE_PTR || q.type == MdnsDns.TYPE_ANY) -> {
                    answers += ptrRecord()
                    answers += srvRecord()
                    answers += txtRecord()
                    additionals += aRecords()
                }
                MdnsDns.nameEquals(qn, instanceFqdn) &&
                    (q.type == MdnsDns.TYPE_SRV || q.type == MdnsDns.TYPE_TXT || q.type == MdnsDns.TYPE_ANY) -> {
                    if (q.type == MdnsDns.TYPE_SRV || q.type == MdnsDns.TYPE_ANY) answers += srvRecord()
                    if (q.type == MdnsDns.TYPE_TXT || q.type == MdnsDns.TYPE_ANY) answers += txtRecord()
                    additionals += aRecords()
                }
                MdnsDns.nameEquals(qn, hostTarget) && (q.type == MdnsDns.TYPE_A || q.type == MdnsDns.TYPE_ANY) -> {
                    answers += aRecords()
                }
                qn == "_services._dns-sd._udp.local" && (q.type == MdnsDns.TYPE_PTR || q.type == MdnsDns.TYPE_ANY) -> {
                    answers += MdnsDns.Record(qn, MdnsDns.TYPE_PTR, ttl, MdnsDns.RData.Ptr(serviceTypeFqdn))
                }
            }
        }
        if (answers.isEmpty()) return
        val legacy = packet.port != config.port
        val unicast = legacy || msg.questions.any { it.unicastResponse }
        val response = MdnsDns.encodeResponse(
            id = if (legacy) msg.id else 0,
            legacy = legacy,
            questions = if (legacy) msg.questions else emptyList(),
            answers = dedupe(answers),
            additionals = dedupe(additionals)
        )
        val dest = if (unicast) InetSocketAddress(packet.address, packet.port)
        else InetSocketAddress(groupAddress, config.port)
        runCatching { s.send(DatagramPacket(response, response.size, dest)) }
    }

    /** 同名同类型同数据去重；多张网卡的多个 A 记录（同名同类型、不同地址）都要保留。 */
    private fun dedupe(records: List<MdnsDns.Record>): List<MdnsDns.Record> =
        records.distinctBy { Triple(it.name.lowercase(), it.type, it.data) }

    private fun sendQuery(s: MulticastSocket) {
        val bytes = MdnsDns.encodeQuery(
            0,
            listOf(MdnsDns.Question(serviceTypeFqdn, MdnsDns.TYPE_PTR))
        )
        s.send(DatagramPacket(bytes, bytes.size, groupAddress, config.port))
    }

    /**
     * 发现 PTR 后主动补查：SRV（端口/目标）、TXT（展示名）、A（IPv4）。
     *
     * 不假设对端一定把附加记录塞进 PTR 应答（Android 系统 NSD / 部分 mDNS 实现只回 PTR）。
     * 同一实例的补查按 followUpInterval 限频；SRV 一到就只补 A，避免无谓查询。
     */
    private fun sendFollowUps(s: MulticastSocket, now: Long) {
        val interval = config.queryIntervalMs.coerceAtMost(800L)
        data class PendingQuery(val name: String, val type: Int)
        val queries = ArrayList<PendingQuery>()
        synchronized(stateLock) {
            services.values.forEach { entry ->
                if (now - entry.lastSeen > config.expireMs) return@forEach
                val needSrv = entry.port == null || entry.target == null
                if (needSrv && now - entry.lastSrvQueryAt >= interval) {
                    entry.lastSrvQueryAt = now
                    queries += PendingQuery(entry.instance, MdnsDns.TYPE_SRV)
                    if (entry.txtName == null && entry.txtDeviceId == null && now - entry.lastTxtQueryAt >= interval) {
                        entry.lastTxtQueryAt = now
                        queries += PendingQuery(entry.instance, MdnsDns.TYPE_TXT)
                    }
                }
                if (!needSrv) {
                    val target = entry.target
                    if (target != null) {
                        val haveA = hosts[target]?.addresses?.isNotEmpty() == true
                        if (!haveA && now - entry.lastAQueryAt >= interval) {
                            entry.lastAQueryAt = now
                            queries += PendingQuery(target, MdnsDns.TYPE_A)
                        }
                    }
                }
            }
        }
        queries.forEach { q ->
            runCatching {
                val bytes = MdnsDns.encodeQuery(0, listOf(MdnsDns.Question(q.name, q.type)))
                s.send(DatagramPacket(bytes, bytes.size, groupAddress, config.port))
            }
        }
    }

    private fun sendAnnouncement(s: MulticastSocket) {
        val answers = listOf(ptrRecord(), srvRecord(), txtRecord())
        val additionals = aRecords()
        val bytes = MdnsDns.encodeResponse(0, legacy = false, questions = emptyList(), answers = answers, additionals = additionals)
        s.send(DatagramPacket(bytes, bytes.size, groupAddress, config.port))
    }

    private fun ptrRecord() = MdnsDns.Record(
        serviceTypeFqdn, MdnsDns.TYPE_PTR, config.ttlSeconds, MdnsDns.RData.Ptr(instanceFqdn)
    )

    private fun srvRecord() = MdnsDns.Record(
        instanceFqdn, MdnsDns.TYPE_SRV, config.ttlSeconds,
        MdnsDns.RData.Srv(0, 0, port, hostTarget), cacheFlush = true
    )

    private fun txtRecord() = MdnsDns.Record(
        instanceFqdn, MdnsDns.TYPE_TXT, config.ttlSeconds,
        MdnsDns.RData.Txt(txtEntries()), cacheFlush = true
    )

    private fun txtEntries(): List<String> {
        val name = deviceName().replace(Regex("[\\r\\n\\u0000]"), " ").trim().take(40)
        return buildList {
            add("deviceId=$deviceId")
            add("platform=android")
            if (name.isNotEmpty()) add("name=$name")
        }
    }

    private fun aRecords(): List<MdnsDns.Record> = advertiseAddresses.map { ip ->
        MdnsDns.Record(hostTarget, MdnsDns.TYPE_A, config.ttlSeconds, MdnsDns.RData.A(ip), cacheFlush = true)
    }

    // ---------------- 发现状态 ----------------

    private fun processRecords(records: List<MdnsDns.Record>) {
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            // 同一响应里同名多条 A 记录（多网卡）只清一次旧地址；cache-flush 的新公告
            // 必须替换旧 A，否则设备换 IP 后旧地址会一直排在集合前面被优先选中。
            val flushedHosts = HashSet<String>()
            records.forEach { rec ->
                when (val d = rec.data) {
                    is MdnsDns.RData.Ptr -> {
                        if (MdnsDns.nameEquals(rec.name, serviceTypeFqdn)) {
                            val target = d.target.trimEnd('.').lowercase()
                            if (parseDeviceId(target) != null && target.endsWith(serviceTypeFqdn)) {
                                val entry = services.getOrPut(target) { ServiceEntry(target) }
                                entry.lastSeen = now
                            }
                        }
                    }
                    is MdnsDns.RData.Srv -> {
                        val key = rec.name.trimEnd('.').lowercase()
                        if (key.endsWith(".$serviceTypeFqdn")) {
                            val entry = services.getOrPut(key) { ServiceEntry(key) }
                            entry.port = d.port
                            entry.target = d.target.trimEnd('.').lowercase()
                            entry.lastSeen = now
                        }
                    }
                    is MdnsDns.RData.Txt -> {
                        val key = rec.name.trimEnd('.').lowercase()
                        if (key.endsWith(".$serviceTypeFqdn")) {
                            val entry = services.getOrPut(key) { ServiceEntry(key) }
                            d.entries.forEach { item ->
                                val eq = item.indexOf('=')
                                if (eq > 0) {
                                    when (item.substring(0, eq).lowercase()) {
                                        "name" -> entry.txtName = item.substring(eq + 1).takeIf { it.isNotBlank() }
                                        "deviceid" -> entry.txtDeviceId =
                                            item.substring(eq + 1).trim().lowercase().takeIf { it.isNotEmpty() }
                                    }
                                }
                            }
                            entry.lastSeen = now
                        }
                    }
                    is MdnsDns.RData.A -> {
                        val key = rec.name.trimEnd('.').lowercase()
                        val host = hosts.getOrPut(key) { HostEntry() }
                        if (rec.cacheFlush && flushedHosts.add(key)) host.addresses.clear()
                        host.addresses += d.address
                        host.lastSeen = now
                        services.values.forEach { s -> if (s.target == key) s.lastSeen = now }
                    }
                    is MdnsDns.RData.Raw -> Unit
                }
            }
            // 清理过期条目，避免长时间运行后无限增长
            val expireAt = now - config.expireMs
            val sit = services.entries.iterator()
            while (sit.hasNext()) if (sit.next().value.lastSeen < expireAt) sit.remove()
            val hit = hosts.entries.iterator()
            while (hit.hasNext()) if (hit.next().value.lastSeen < now - config.expireMs * 2) hit.remove()
        }
    }

    private fun snapshotLocked(now: Long): List<DiscoveredPeer> {
        val out = ArrayList<DiscoveredPeer>()
        services.forEach { (_, s) ->
            if (now - s.lastSeen > config.expireMs) return@forEach
            val id = s.txtDeviceId?.takeIf { isValidId(it) } ?: parseDeviceId(s.instance) ?: return@forEach
            if (id == deviceId) return@forEach
            val p = s.port ?: return@forEach
            val target = s.target ?: return@forEach
            val host = hosts[target] ?: return@forEach
            // 没有 cache-flush 的老对端可能继续追加；取最新的非链路本地地址，避免选中旧 IP
            val ip = host.addresses.lastOrNull { !it.startsWith("169.254.") } ?: host.addresses.lastOrNull() ?: return@forEach
            val name = s.txtName?.takeIf { it.isNotBlank() } ?: id
            out += DiscoveredPeer(id, name.take(40), "$ip:$p", s.lastSeen)
        }
        return out.distinctBy { it.deviceId }
    }

    private fun notifyPeers() {
        val now = System.currentTimeMillis()
        val current = synchronized(stateLock) { snapshotLocked(now) }.associateBy { it.deviceId }
        val changed = synchronized(stateLock) {
            val diff = current.filter { (id, peer) -> lastNotified[id] != peer }
            lastNotified = current
            diff
        }
        changed.values.forEach { peer -> runCatching { onPeer?.invoke(peer) } }
    }

    // ---------------- 工具 ----------------

    private fun preferredLocalAddresses(): List<String> {
        val lan = MdnsNetwork.advertiseIpv4Addresses()
        return lan.ifEmpty { listOf("127.0.0.1") }
    }

    companion object {
        private const val RECEIVE_TIMEOUT_MS = 250
        /** 一次读多大：mDNS 报文理论上限 9000 字节（RFC 6762 §17），普通包远小于此。 */
        private const val MAX_PACKET_BYTES = 9_000
        private const val STOP_JOIN_TIMEOUT_MS = 1_000L
        private val ID_PATTERN = Regex("^[0-9a-fA-F]{8}$")

        fun isValidId(id: String): Boolean = ID_PATTERN.matches(id)

        /** 从 `dshsync-<deviceId>`（或带重试后缀的实例名）解析 8 位设备号。 */
        fun parseDeviceId(instanceName: String): String? {
            val label = instanceName.trimEnd('.').substringBefore('.')
            val prefix = "dshsync-"
            if (!label.startsWith(prefix, ignoreCase = true)) return null
            val rest = label.substring(prefix.length)
            val id = rest.take(8)
            if (!isValidId(id)) return null
            // 只允许 `dshsync-<id>` 或 `dshsync-<id>-<数字>`，避免误认无关服务
            if (rest.length > 8 && !Regex("^[0-9]+$").matches(rest.substring(8).removePrefix("-"))) return null
            return id.lowercase()
        }
    }
}
