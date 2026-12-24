package app.quipo.sync.lan

import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DNS-SD / mDNS 广播与发现（纯 JDK，无第三方依赖），与 Android 的 NsdManager 对齐：
 *
 * - 服务类型：`_dshsync._tcp.local`；实例名：`dshsync-<deviceId>`（Android 靠实例名前 8 位识别设备号）；
 * - 本机还广播 SRV 目标 `<hostname>.local` 与对应 A 记录（IPv4），并额外带 TXT `deviceId/name/platform`；
 * - 响应 PTR / SRV / TXT / A / ANY 查询，支持压缩指针解码、QU 位、老式单播查询（源端口 ≠ 5353）；
 * - 同时主动查询 `_dshsync._tcp.local` 的 PTR，把同一 Wi-Fi 下的 Android / 其他 PC 收进 [discovered]。
 *
 * 安全边界与 Android 一致：mDNS 只做发现，不传输数据；配对仍要 6 位配对码 + HMAC。
 * 同一局域网内的设备能看到本机 deviceId 与展示名（TXT），这是 DNS-SD 的固有属性。
 *
 * 测试用 [MdnsConfig] 指定私有组播组/端口，避免依赖本机 5353 端口与其他 mDNS 软件。
 */
class MdnsService(
    private val deviceId: String,
    private val deviceName: () -> String,
    private val port: Int,
    private val config: MdnsConfig = MdnsConfig(),
    private val onPeer: ((DiscoveredPeer) -> Unit)? = null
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

    private data class HostAddress(
        val address: String,
        val lastSeen: Long,
        val expiresAt: Long
    )

    private data class HostEntry(
        /** 每个 A 记录单独记 lastSeen/TTL：旧地址只按自己的 TTL 过期，不会因新地址持续公告而永不过期。 */
        val addresses: LinkedHashMap<String, HostAddress> = LinkedHashMap(),
        var lastSeen: Long = 0L
    )

    private val running = AtomicBoolean(false)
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
    val hostLabel: String = config.hostLabel ?: "quipo-$deviceId"
    val hostTarget: String = "$hostLabel.local"
    private val groupAddress: InetAddress = InetAddress.getByName(config.group)

    val isRunning: Boolean get() = running.get()
    val lastError: String? get() = error

    /** 本机广播的 IPv4（用于 A 记录）。 */
    val advertiseAddresses: List<String> = (config.advertiseAddresses ?: preferredLocalAddresses())
        .filter { it.isNotBlank() }
        .distinct()
        .ifEmpty { listOf("127.0.0.1") }

    // ---------------- 生命周期 ----------------

    fun start(): Boolean = synchronized(this) {
        if (running.get()) return true
        error = null
        try {
            val s = MulticastSocket(null as SocketAddress?)
            s.reuseAddress = true
            s.bind(InetSocketAddress(config.port))
            s.timeToLive = 255
            // false = 允许回环，同一台机器上的两个实例/测试才能互相看见
            runCatching { s.loopbackMode = false }
            val iface = chooseInterface()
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
            s.soTimeout = 250
            socket = s
            running.set(true)
            thread = Thread({ loop(s) }, "quipo-mdns").apply {
                isDaemon = true
                start()
            }
            true
        } catch (t: Throwable) {
            error = t.message ?: t.javaClass.simpleName
            running.set(false)
            runCatching { socket?.close() }
            socket = null
            false
        }
    }

    fun stop() {
        running.set(false)
        runCatching { socket?.close() }
        val t = synchronized(this) { thread.also { thread = null } }
        runCatching { t?.join(1000) }
        synchronized(this) { socket = null }
        synchronized(stateLock) {
            services.clear()
            hosts.clear()
            lastNotified = emptyMap()
        }
    }

    override fun close() = stop()

    /** 当前发现到的其他设备（按 deviceId 去重，过滤自己与过期项）。 */
    fun discovered(): List<DiscoveredPeer> {
        val now = System.currentTimeMillis()
        return synchronized(stateLock) { snapshotLocked(now) }
    }

    // ---------------- 网络循环 ----------------

    private fun loop(s: MulticastSocket) {
        val buffer = ByteArray(4096)
        var lastQueryAt = 0L
        var lastAnnounceAt = Long.MIN_VALUE
        try {
            while (running.get() && !s.isClosed) {
                val now = System.currentTimeMillis()
                if (lastAnnounceAt == Long.MIN_VALUE || now - lastAnnounceAt >= config.announceIntervalMs) {
                    runCatching { sendAnnouncement(s) }
                    lastAnnounceAt = now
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
            if (running.get()) error = e.message ?: "mDNS socket 已关闭"
        } catch (t: Throwable) {
            if (running.get()) error = t.message ?: t.javaClass.simpleName
        }
    }

    private fun handlePacket(s: MulticastSocket, packet: DatagramPacket) {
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
            answers = answers.distinctBy { it.name to it.type },
            additionals = additionals.distinctBy { it.name to it.type }
        )
        val dest = if (unicast) InetSocketAddress(packet.address, packet.port)
        else InetSocketAddress(groupAddress, config.port)
        runCatching { s.send(DatagramPacket(response, response.size, dest)) }
    }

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
     * Android 的 NsdManager 作为 responder 时，对 PTR 查询可能只回 PTR；解析实例本来就需要
     * 客户端再发 SRV/TXT/A 查询。PC 不能假设对端一定把附加记录塞进 PTR 应答。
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
                        val haveA = hosts[target]?.addresses?.values?.any { it.expiresAt > now } == true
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
            add("platform=windows")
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
            // RFC 6762 cache-flush：A 记录带 cache-flush 位时，先清掉该主机旧的 A 记录，
            // 再写入本包内的 A；同一包多条 A（多地址）会一起保留。否则手机换 IP 后旧地址仍排在前面。
            records.forEach { rec ->
                if (rec.data is MdnsDns.RData.A && rec.cacheFlush) {
                    hosts[rec.name.trimEnd('.').lowercase()]?.addresses?.clear()
                }
            }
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
                                        "deviceid" -> entry.txtDeviceId = item.substring(eq + 1)
                                    }
                                }
                            }
                            entry.lastSeen = now
                        }
                    }
                    is MdnsDns.RData.A -> {
                        val key = rec.name.trimEnd('.').lowercase()
                        val host = hosts.getOrPut(key) { HostEntry() }
                        val ttlMs = rec.ttlSeconds.coerceAtLeast(0).toLong() * 1_000L
                        if (ttlMs <= 0L) {
                            // TTL=0 是 goodbye：删掉这个地址
                            host.addresses.remove(d.address)
                        } else {
                            host.addresses[d.address] = HostAddress(d.address, now, now + ttlMs)
                        }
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
            while (hit.hasNext()) {
                val h = hit.next().value
                val ait = h.addresses.entries.iterator()
                while (ait.hasNext()) if (ait.next().value.expiresAt <= now) ait.remove()
                if (h.addresses.isEmpty() || h.lastSeen < now - config.expireMs * 2) hit.remove()
            }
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
            // 只取未过期地址；多个存活地址时选最近一次被公告的（手机换 IP 后新地址最新），
            // 不再取插入顺序里的第一个旧地址。
            val live = host.addresses.values.filter { it.expiresAt > now }
            if (live.isEmpty()) return@forEach
            val preferred = live.filter { !it.address.startsWith("169.254.") }.ifEmpty { live }
            val ip = preferred.maxByOrNull { it.lastSeen }?.address ?: return@forEach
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
        val all = runCatching { LanAddress.localIpv4Addresses() }.getOrDefault(emptyList())
        val lan = all.filter { !it.startsWith("169.254.") && !it.startsWith("127.") }
        return lan.ifEmpty { all }.ifEmpty { listOf("127.0.0.1") }
    }

    private fun chooseInterface(): NetworkInterface? {
        fun usable(ni: NetworkInterface?): Boolean =
            ni != null && runCatching { ni.isUp && ni.supportsMulticast() }.getOrDefault(false)
        val candidates = advertiseAddresses + runCatching { LanAddress.localIpv4Addresses() }.getOrDefault(emptyList())
        candidates.forEach { addr ->
            if (addr.startsWith("127.") || addr.startsWith("169.254.")) return@forEach
            val ni = runCatching { NetworkInterface.getByInetAddress(InetAddress.getByName(addr)) }.getOrNull()
            if (usable(ni)) return ni
        }
        val all = runCatching { Collections.list(NetworkInterface.getNetworkInterfaces()) }.getOrDefault(emptyList())
        return all.firstOrNull { ni ->
            usable(ni) && !runCatching { ni.isLoopback }.getOrDefault(false) &&
                ni.inetAddresses.toList().any { it is Inet4Address }
        } ?: runCatching { NetworkInterface.getByInetAddress(InetAddress.getByName("127.0.0.1")) }.getOrNull()
    }

    companion object {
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
