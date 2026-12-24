package app.quipo.sync.lan

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections
import java.util.Locale

/**
 * 局域网地址解析/格式化与本机地址探测（mDNS 之外的“手动地址”方案）。
 *
 * 支持：
 * - `192.168.1.10:45871`、`192.168.1.10`（缺省端口用 [DEFAULT_PORT]）；
 * - 主机名 `my-pc.local:45871`；
 * - IPv6 `[fe80::1]:45871`，或裸 `fe80::1`（缺省端口）。
 *
 * 不负责 mDNS；发现由后续阶段另做。
 */
object LanAddress {

    const val DEFAULT_PORT: Int = 45871

    data class HostPort(val host: String, val port: Int) {
        override fun toString(): String = LanAddress.format(host, port)
    }

    /**
     * 解析 `host` / `host:port` / `[v6]:port`。
     * 空串、带 scheme（`http://`）、空白/控制字符、非法端口等一律返回 null。
     */
    fun parse(address: String?, defaultPort: Int = DEFAULT_PORT): HostPort? {
        val raw = address?.trim().orEmpty()
        if (raw.isEmpty() || raw.length > 300) return null
        if (defaultPort !in 1..65535) return null
        if (raw.contains("://") || raw.contains('/') || raw.contains('?') || raw.contains('#') || raw.contains('@')) return null
        if (raw.any { it.isWhitespace() || it.isISOControl() }) return null

        val host: String
        val portText: String?
        if (raw.startsWith("[")) {
            val end = raw.indexOf(']')
            if (end <= 1) return null
            host = raw.substring(1, end)
            val rest = raw.substring(end + 1)
            portText = when {
                rest.isEmpty() -> null
                rest.startsWith(":") -> rest.substring(1)
                else -> return null
            }
            if (!isValidHost(host, ipv6 = true)) return null
        } else {
            when (raw.count { it == ':' }) {
                0 -> {
                    host = raw
                    portText = null
                }
                1 -> {
                    host = raw.substringBefore(':')
                    portText = raw.substringAfter(':')
                }
                else -> {
                    // 裸 IPv6 地址（没有端口）
                    host = raw
                    portText = null
                    if (!isValidHost(host, ipv6 = true)) return null
                }
            }
            if (!isValidHost(host, ipv6 = host.contains(':'))) return null
        }

        val port = if (portText == null) {
            defaultPort
        } else {
            val parsed = portText.toIntOrNull() ?: return null
            if (parsed !in 1..65535) return null
            parsed
        }
        return HostPort(host, port)
    }

    /** 格式化 host:port；IPv6 自动加方括号。 */
    fun format(host: String, port: Int): String {
        val h = host.trim().removePrefix("[").removeSuffix("]")
        return if (h.contains(':')) "[$h]:$port" else "$h:$port"
    }

    /** 规范化成 `host:port`；解析失败返回 null。 */
    fun canonical(address: String?, defaultPort: Int = DEFAULT_PORT): String? =
        parse(address, defaultPort)?.let { format(it.host, it.port) }

    /** 两个地址是否指向同一个 host:port（主机名大小写不敏感）。 */
    fun sameEndpoint(a: String?, b: String?, defaultPort: Int = DEFAULT_PORT): Boolean {
        val pa = parse(a, defaultPort) ?: return false
        val pb = parse(b, defaultPort) ?: return false
        return pa.port == pb.port && pa.host.equals(pb.host, ignoreCase = true)
    }

    /**
     * 本机在局域网里的地址（`ip:port`）。
     *
     * 排序规则参考 Android 端：优先物理以太网/Wi-Fi，其次其它网卡，最后虚拟网卡/VPN；
     * 只取 IPv4，优先站点本地地址（10/8、172.16/12、192.168/16），排除 loopback/link-local。
     * 找不到任何局域网网卡时退回 `127.0.0.1:port`（同机测试/仅回环场景仍可用）。
     */
    fun defaultLocalAddress(port: Int = DEFAULT_PORT): String {
        val safePort = port.coerceIn(1, 65535)
        val host = runCatching { detectLocalIpv4() }.getOrNull() ?: "127.0.0.1"
        return format(host, safePort)
    }

    /** 当前机器所有非回环 IPv4（按推荐顺序）；用于诊断/UI 展示。 */
    fun localIpv4Addresses(): List<String> = runCatching {
        candidates()
            .filter { !it.address.isLoopbackAddress }
            .map { it.address.hostAddress.substringBefore('%') }
            .distinct()
    }.getOrDefault(emptyList())

    private fun detectLocalIpv4(): String? {
        val all = candidates()
        val siteLocal = all.firstOrNull {
            it.address.isSiteLocalAddress && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress
        }
        val nonLoopback = siteLocal
            ?: all.firstOrNull { !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress }
            ?: all.firstOrNull { !it.address.isLoopbackAddress }
        return nonLoopback?.address?.hostAddress?.substringBefore('%')
    }

    private data class Candidate(val rank: Int, val order: Int, val address: Inet4Address)

    private fun candidates(): List<Candidate> {
        val interfaces = runCatching { Collections.list(NetworkInterface.getNetworkInterfaces()) }
            .getOrDefault(emptyList())
        val result = ArrayList<Candidate>()
        interfaces.forEachIndexed { ifaceOrder, iface ->
            val usable = runCatching { iface.isUp && !iface.isLoopback && !iface.isVirtual }.getOrDefault(false)
            // 回环接口仍保留，作为最后的兜底
            val isLoopbackIface = runCatching { iface.isLoopback }.getOrDefault(false)
            if (!usable && !isLoopbackIface) return@forEachIndexed
            val addresses = runCatching { Collections.list(iface.inetAddresses) }.getOrDefault(emptyList())
            addresses.filterIsInstance<Inet4Address>().forEach { address ->
                val rank = if (isLoopbackIface) 20 else interfaceRank(iface.name)
                result += Candidate(rank = rank, order = ifaceOrder, address = address)
            }
        }
        return result.sortedWith(compareBy<Candidate> { it.rank }.thenBy { it.order })
    }

    private fun interfaceRank(name: String): Int {
        val n = name.lowercase(Locale.ROOT)
        return when {
            n.startsWith("ethernet") || n.startsWith("eth") || n.startsWith("wi-fi") ||
                n.startsWith("wifi") || n.startsWith("wlan") || n.startsWith("en") -> 0
            n.startsWith("vethernet") || n.startsWith("vmware") || n.startsWith("virtualbox") ||
                n.startsWith("vbox") || n.contains("virtual") || n.contains("hyper-v") ||
                n.contains("docker") || n.startsWith("br-") || n.startsWith("veth") ||
                n.startsWith("tun") || n.startsWith("tap") || n.startsWith("utun") ||
                n.contains("vpn") || n.contains("tailscale") || n.contains("zerotier") ||
                n.startsWith("wsl") -> 9
            else -> 5
        }
    }

    private fun isValidHost(host: String, ipv6: Boolean): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        if (ipv6) {
            // IPv6 字面量：可选 %zone（作用域 id），主体按 IPv6 结构校验。
            // 这样 "1.2.3.4:5678:9" 之类带多余冒号的串不会被误当成裸 IPv6。
            val zoneIndex = host.indexOf('%')
            if (zoneIndex != host.lastIndexOf('%')) return false
            val body = if (zoneIndex >= 0) host.substring(0, zoneIndex) else host
            val zone = if (zoneIndex >= 0) host.substring(zoneIndex + 1) else ""
            if (zone.isNotEmpty() && !zone.all { it.isLetterOrDigit() || it == '-' || it == '_' || it == '.' }) return false
            return isValidIpv6Literal(body)
        }
        return host.all {
            it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '-' || it == '_'
        }
    }

    /** 严格校验 IPv6 字面量（支持 `::` 压缩与末尾内嵌 IPv4），不触发 DNS。 */
    private fun isValidIpv6Literal(body: String): Boolean {
        if (body.length !in 2..45) return false
        if (body.count { it == ':' } < 2) return false
        if (!body.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return false
        if (body.contains(":::")) return false
        val compressedIndex = body.indexOf("::")
        if (compressedIndex >= 0 && body.indexOf("::", compressedIndex + 1) >= 0) return false
        val compressed = compressedIndex >= 0
        val left = if (compressed) body.substring(0, compressedIndex) else body
        val right = if (compressed) body.substring(compressedIndex + 2) else ""
        val leftGroups = if (left.isEmpty()) emptyList() else left.split(':')
        val rightGroups = if (right.isEmpty()) emptyList() else right.split(':')
        val groups = leftGroups + rightGroups
        var count = 0
        groups.forEachIndexed { index, group ->
            if (group.isEmpty()) return false
            val octets = if (group.contains('.')) {
                if (index != groups.lastIndex || !isValidIpv4(group)) return false
                2
            } else {
                if (group.length > 4 || !group.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return false
                1
            }
            count += octets
        }
        return if (compressed) count <= 7 else count == 8
    }

    private fun isValidIpv4(value: String): Boolean {
        val parts = value.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } && part.toInt() in 0..255
        }
    }
}
