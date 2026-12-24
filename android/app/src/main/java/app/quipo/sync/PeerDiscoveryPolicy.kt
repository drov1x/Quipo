package app.quipo.sync

/**
 * mDNS 发现结果 → [LanSync.Peer] 的纯策略（无 Android 依赖，便于单测）。
 *
 * 安全立场与 Windows 端一致：mDNS 未鉴权，同一广播域里的攻击者可以伪造
 * `dshsync-<已配对 deviceId>` 的 SRV/A 记录，把同步包或配对码引到自己的地址上。
 * 因此：
 * 1. **已配对且已有保存地址**：`Peer.host/port` 用已保存的受信地址，发现到的地址不采用；
 * 2. **已配对但还没有/无法解析保存地址**：可以用发现地址仅做「附近设备」展示与手动重新配对目标，
 *    但**绝不落盘**；配对列表里的「待连接」由认证成功的 `/sync`（`X-Address`）来修复；
 * 3. **未配对**：正常返回发现地址（只是配对入口）；
 * 4. 自己（deviceId 相同）与非法地址一律过滤。
 *
 * 本策略是纯函数，只读「是否已配对 / 已保存地址」，不写任何偏好；落盘由调用方决定
 * （Android 发现路径不会把 mDNS 地址写入已配对设备的地址）。
 */
internal object PeerDiscoveryPolicy {

    private val SAFE_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val CONTROL = Regex("[\\s\\u0000-\\u001F\\u007F]+")

    /**
     * @param deviceId mDNS 上报的设备号（TXT 或实例名解析结果）
     * @param name 对端展示名
     * @param address 发现到的 `IPv4:port`
     * @param selfDeviceId 本机设备号（过滤自己）
     * @param paired 本机是否保存了与该设备号的配对密钥
     * @param storedAddress 本机已保存的该设备地址（可为 null / 旧格式 / 主机名）
     * @return 用于 UI 的 Peer；自己或地址非法时返回 null
     */
    fun toPeer(
        deviceId: String,
        name: String,
        address: String,
        selfDeviceId: String,
        paired: Boolean,
        storedAddress: String?
    ): LanSync.Peer? {
        val id = deviceId.trim()
        if (!SAFE_ID.matches(id)) return null
        if (id.equals(selfDeviceId.trim(), ignoreCase = true)) return null
        val discovered = parseEndpoint(address, requireIpv4 = true) ?: return null
        // 展示名压成单行（控制字符/换行/连续空白折叠），并限制长度
        val displayName = name.replace(CONTROL, " ").trim().take(40).ifBlank { id }

        if (!paired) {
            return LanSync.Peer(id, displayName, discovered.first, discovered.second, paired = false)
        }

        val storedRaw = storedAddress?.trim().orEmpty()
        val stored = if (storedRaw.isEmpty()) null else parseEndpoint(storedRaw, requireIpv4 = false)
        // 已配对：优先已保存的受信地址；没有/解析不了时才展示发现地址（只展示不落盘）
        val endpoint = stored ?: discovered
        return LanSync.Peer(id, displayName, endpoint.first, endpoint.second, paired = true)
    }

    /** 解析 `host:port`；[requireIpv4] 时 host 必须是点分十进制 IPv4（mDNS 的 A 记录只会是 IPv4）。 */
    private fun parseEndpoint(address: String?, requireIpv4: Boolean): Pair<String, Int>? {
        val raw = address?.trim().orEmpty()
        if (raw.isEmpty() || raw.length > 300) return null
        if (raw.any { it.isWhitespace() || it.isISOControl() }) return null
        if (raw.contains('/') || raw.contains('?') || raw.contains('#') || raw.contains('@')) return null
        val idx = raw.lastIndexOf(':')
        if (idx <= 0 || idx == raw.length - 1) return null
        val host = raw.substring(0, idx)
        val port = raw.substring(idx + 1).toIntOrNull() ?: return null
        if (port !in 1..65535) return null
        if (host.contains(':')) return null // IPv6 暂不支持（[v6]:port 会在上面被 lastIndexOf 拆坏，这里直接拒绝）
        if (requireIpv4) {
            if (!isIpv4(host) || host == "0.0.0.0") return null
        } else {
            if (host.isEmpty() || host.length > 253) return null
            if (host.any { it.isWhitespace() || it.isISOControl() || it == '[' || it == ']' }) return null
        }
        return host to port
    }

    private fun isIpv4(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        return parts.all { part ->
            part.isNotEmpty() && part.length <= 3 && part.all { it in '0'..'9' } &&
                part.toIntOrNull()?.let { it in 0..255 } == true
        }
    }
}
