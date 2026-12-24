package app.quipo.sync

import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.Locale

/**
 * 局域网网卡 / IPv4 选择（纯 JDK，无 Android 依赖）。
 *
 * Android 真机上常有一堆干扰网卡：`tun`/`tap`（VPN）、`rmnet`/`ccmni`（蜂窝）、
 * `p2p`、虚拟网桥等。mDNS 只应在真实局域网（Wi-Fi / 有线 / 热点）上收发：
 * 广播一个对方根本连不上的地址（比如运营商内网 10.x 或 VPN 地址）只会让设备"看起来在线、实际连不上"。
 *
 * 排序：`wlan`/`wifi`(0) → `eth`(1) → 热点 `ap`/`swlan`(2) → 其它(5)；被排除的网卡名直接跳过。
 */
internal object MdnsNetwork {

    /** 明确不是局域网业务网卡的前缀（VPN / 蜂窝 / 隧道 / 容器虚拟网桥）。 */
    private val EXCLUDED_PREFIXES = listOf(
        "tun", "tap", "ppp", "rmnet", "ccmni", "pdp", "clat", "v4-", "dummy",
        "sit", "ip6tnl", "gre", "erspan", "wg", "vpn", "tailscale", "zt",
        "docker", "veth", "virbr", "br-"
    )

    data class Candidate(
        val iface: NetworkInterface,
        val ipv4: Inet4Address,
        val rank: Int,
        val order: Int
    )

    fun isExcluded(name: String): Boolean {
        val n = name.lowercase(Locale.ROOT)
        return EXCLUDED_PREFIXES.any { n.startsWith(it) }
    }

    fun interfaceRank(name: String): Int {
        val n = name.lowercase(Locale.ROOT)
        return when {
            isExcluded(n) -> EXCLUDED_RANK
            n.startsWith("wlan") || n.startsWith("wifi") || n.startsWith("wi-fi") -> 0
            n.startsWith("eth") || n.startsWith("en") -> 1
            n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") -> 2
            else -> 5
        }
    }

    /**
     * 可用的局域网 IPv4（已排序）。
     *
     * @param requireMulticast mDNS 需要网卡支持组播；只有 `localAddress()`（HTTP 对外地址）才允许
     *        使用不支持组播的网卡，避免出现"能连但搜不到"时连 IP 都不显示。
     */
    fun candidates(requireMulticast: Boolean = true): List<Candidate> {
        val interfaces = runCatching { Collections.list(NetworkInterface.getNetworkInterfaces()) }
            .getOrDefault(emptyList())
        val out = ArrayList<Candidate>()
        interfaces.forEachIndexed { order, iface ->
            val name = runCatching { iface.name }.getOrNull().orEmpty()
            val up = runCatching { iface.isUp }.getOrDefault(false)
            val loopback = runCatching { iface.isLoopback }.getOrDefault(true)
            val virtual = runCatching { iface.isVirtual }.getOrDefault(true)
            if (!up || loopback || virtual || isExcluded(name)) return@forEachIndexed
            val rank = interfaceRank(name)
            if (rank >= EXCLUDED_RANK) return@forEachIndexed
            if (requireMulticast && !runCatching { iface.supportsMulticast() }.getOrDefault(false)) {
                return@forEachIndexed
            }
            runCatching { iface.inetAddresses.toList() }.getOrDefault(emptyList())
                .filterIsInstance<Inet4Address>()
                .forEach { addr ->
                    if (addr.isLoopbackAddress || addr.isLinkLocalAddress) return@forEach
                    out += Candidate(iface, addr, rank, order)
                }
        }
        return out.sortedWith(compareBy<Candidate> { it.rank }.thenBy { it.order })
    }

    /**
     * 本机对外广播的 IPv4（A 记录）。
     *
     * 只广播**实际选中的那张网卡**（[MdnsService] 只会 join 这一张）上的 IPv4：多网卡分属不同网段时，
     * 若把另一张网卡的地址也塞进 A 记录，对端（PC 取第一条非 169.254 的 A）可能拿到一个本机根本没在
     * 该网段应答 mDNS 的地址。同一张网卡上的多个 IPv4 都保留。
     *
     * 优先支持组播的局域网网卡；个别机型 `supportsMulticast()` 误报 false 时退回普通局域网网卡，
     * 仍尝试加入组播组（[MdnsService] 会再兜底不带网卡的 joinGroup）。一个局域网地址都没有时返回
     * 空列表，由 [MdnsService] 兜底 127.0.0.1（同机/回环测试仍可用，真机上没有局域网地址时本来也搜不到）。
     */
    fun advertiseIpv4Addresses(): List<String> {
        val ordered = orderedCandidates()
        val primary = ordered.firstOrNull()?.iface ?: return emptyList()
        return ordered
            .filter { it.iface == primary }
            .map { it.ipv4.hostAddress.orEmpty().substringBefore('%') }
            .filter { it.isNotBlank() }
            .distinct()
    }

    /**
     * HTTP `/hello` 与 `X-Address` 使用的本机地址：优先站点本地（10/8、172.16/12、192.168/16）的
     * 局域网 IPv4，没有站点本地地址时用第一张可用局域网网卡的 IPv4；完全没有可用 IPv4 返回 null。
     *
     * 与 [advertiseIpv4Addresses] 同一张网卡（mDNS 实际 join 的那张）：先看支持组播的网卡，
     * 再回退普通局域网网卡，保证 `/hello`、`X-Address` 与 A 记录指向同一张网卡。
     */
    fun localIpv4Address(): String? {
        val ordered = orderedCandidates()
        val primary = ordered.firstOrNull()?.iface ?: return null
        val onPrimary = ordered.filter { it.iface == primary }
        return (onPrimary.firstOrNull { it.ipv4.isSiteLocalAddress } ?: onPrimary.firstOrNull())
            ?.ipv4
            ?.hostAddress
            ?.substringBefore('%')
    }

    /** 支持组播的候选网卡在前，普通局域网网卡在后（按 IP 去重），顺序即网卡优先级。 */
    private fun orderedCandidates(): List<Candidate> {
        val multicast = candidates(requireMulticast = true)
        val fallback = candidates(requireMulticast = false)
            .filter { c -> multicast.none { it.ipv4 == c.ipv4 } }
        return multicast + fallback
    }

    /**
     * 为 mDNS 选一张网卡：优先 [preferredAddresses] 所属且支持组播的网卡，其次按排名选第一张
     * 支持组播的局域网网卡，再尝试普通局域网网卡（个别机型组播标志误报），最后才退回 loopback
     * （仅测试/无局域网环境）。
     */
    fun chooseInterface(preferredAddresses: List<String>): NetworkInterface? {
        preferredAddresses
            .filter { !it.startsWith("127.") && !it.startsWith("169.254.") }
            .forEach { ip ->
                val iface = runCatching { NetworkInterface.getByInetAddress(InetAddress.getByName(ip)) }.getOrNull()
                if (multicastCapable(iface)) return iface
            }
        candidates(requireMulticast = true).firstOrNull()?.let { return it.iface }
        candidates(requireMulticast = false).firstOrNull()?.let { return it.iface }
        val loopback = runCatching {
            NetworkInterface.getByInetAddress(InetAddress.getByName("127.0.0.1"))
        }.getOrNull()
        return ifaceIfMulticast(loopback)
    }

    private fun multicastCapable(iface: NetworkInterface?): Boolean =
        iface != null && runCatching { iface.isUp && iface.supportsMulticast() }.getOrDefault(false)

    private fun ifaceIfMulticast(iface: NetworkInterface?): NetworkInterface? =
        iface?.takeIf { multicastCapable(it) }

    private const val EXCLUDED_RANK = 9
}
