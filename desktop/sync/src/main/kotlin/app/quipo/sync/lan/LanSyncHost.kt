package app.quipo.sync.lan

/**
 * 局域网传输层与同步引擎之间的唯一接口。
 *
 * 传输层只负责：HTTP 端点、配对码/密钥、HMAC、限流、超时和并发上限；
 * 它不知道 bundle 格式、合并算法或数据库。引擎层实现本接口即可：
 * - 服务端收到对端 bundle 时调用 [applyIncomingBundle]；
 * - 服务端回包 / 客户端发起同步时调用 [buildOutgoingBundle]。
 *
 * 线程模型：服务端可能同时处理多个 `/sync`（大 body 并发上限默认 4），
 * 客户端也会在自己的线程调用本接口；因此实现必须自行保证线程安全
 * （例如与引擎的 `@Synchronized` 方法配合，或在实现里加锁）。
 */
interface LanSyncHost {

    /** 本机设备号，必须满足 1–64 位 `[A-Za-z0-9_-]`（服务端启动时会校验）。 */
    fun deviceId(): String

    /** 本机展示名（写入 `/hello`、`/pair` 响应和可选配对扩展字段）。 */
    fun deviceName(): String

    /**
     * 解析并应用对端 bundle（完整 zip 字节）。
     *
     * 返回实际应用的 op 数；整包拒绝/无法解析时返回 0。
     * 抛异常会被传输层当作服务端错误（服务端回 500 / 客户端标记 APPLY_FAILED），
     * 已应用的变更不会被回滚。
     */
    fun applyIncomingBundle(zip: ByteArray): Int

    /**
     * 生成本机全量 bundle zip；没有可发内容时返回 null。
     * 返回空数组也按“没有内容”处理（协议禁止 200 空 body）。
     */
    fun buildOutgoingBundle(): ByteArray?

    /**
     * 成功应用对端 bundle 后的通知（可为空实现）；异常会被传输层吞掉，不影响本次同步。
     *
     * @param originDeviceId 提供该 bundle 的对端设备号：服务端为请求方，客户端为响应方；
     *   中转时可据此排除来源，避免把对方刚发来的数据立刻回推给它。未知时为 null。
     */
    fun onApplied(applied: Int, originDeviceId: String? = null) {}
}
