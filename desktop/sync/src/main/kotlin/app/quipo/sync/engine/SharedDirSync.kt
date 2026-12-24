package app.quipo.sync.engine

import app.quipo.sync.Hlc
import java.io.File
import java.util.UUID

/**
 * 共享目录同步：和 Android 端 `SyncEngine.syncNow(shareDir)` 的行为保持一致（toPC §9）。
 *
 * 1. 本地有新 op → 写一份自己的全量包（临时文件 → rename）；
 * 2. 读取不属于自己、还没处理过的 zip，严格校验后应用（整包拒绝的记 `rejected:`，不再重试）；
 * 3. 应用了新的远端 op → 写一份全量“中继包”，让只收不发的节点也能把数据传给第三台；
 * 4. 清理：保留最新 20 个 zip，同步删除对应的 `applied:*` 状态。
 *
 * 不负责 UI / 定时；由 [SyncManager] 或 CLI 调用。
 */
class SharedDirSync(
    private val engine: SyncEngine,
    private val backend: SyncBackend,
    private val scopes: () -> Set<String>
) {

    data class Result(
        val sentOps: Int,
        val relayed: Boolean,
        val received: Int,
        val applied: Int,
        val bundles: Int,
        val rejected: Int,
        val message: String
    )

    companion object {
        const val KEEP_BUNDLES = 20
        const val STATE_SENT_OWN = "shared_sent_own"
        const val STATE_RELAY_PENDING = "relay_pending"
    }

    @Synchronized
    fun sync(dir: File): Result {
        dir.mkdirs()
        // 首次接入/老数据没有 op 历史时补基线（只处理没有 op 的行；正常同步时是空操作）
        runCatching { engine.rebaselineMissing(scopes()) }
        val self = backend.deviceId
        val ownMax = ownMaxHlc(self)

        // 1. 本机有新 op 才写自己的包（全量历史）
        var sentOps = 0
        val lastSentOwn = backend.getState(STATE_SENT_OWN)
        // 目录里已经没有自己的包（被清理/换了新共享目录）时也要补写一份，否则新加入的设备拿不到历史
        val hasOwnBundle = dir.listFiles { f -> f.isFile && f.name.startsWith("bundle-$self-") }?.isNotEmpty() == true
        val ownIsNew = ownMax != null &&
            (lastSentOwn == null || Hlc.compare(ownMax, lastSentOwn) > 0 || !hasOwnBundle)
        if (ownIsNew) {
            sentOps = writeBundle(dir, self, relay = false)
            if (sentOps > 0) backend.setState(STATE_SENT_OWN, ownMax)
        }

        // 2. 应用别人的包
        var received = 0
        var applied = 0
        var bundles = 0
        var rejected = 0
        val incoming = dir.listFiles { f ->
            f.isFile && f.name.endsWith(".zip") && !f.name.startsWith("bundle-$self-")
        }?.sortedBy { it.name }.orEmpty()
        incoming.forEach { file ->
            val stateKey = "applied:${file.name}"
            if (backend.getState(stateKey) != null) return@forEach
            val result = runCatching { engine.applyBundle(file) }
            if (result.isSuccess) {
                val r = result.getOrThrow()
                received += r.ops
                applied += r.applied
                bundles++
                backend.setState(stateKey, "1")
            } else {
                rejected++
                val reason = result.exceptionOrNull()?.message?.take(160) ?: "unknown"
                backend.setState(stateKey, "rejected:$reason")
            }
        }
        if (applied > 0) backend.setState(STATE_RELAY_PENDING, "1")

        // 3. 中继：应用了新的远端 op，或局域网入站后留下的标志
        var relayed = false
        if (backend.getState(STATE_RELAY_PENDING) == "1") {
            val relayOps = writeBundle(dir, self, relay = true)
            if (relayOps > 0) {
                relayed = true
                backend.setState(STATE_RELAY_PENDING, "0")
                ownMax?.let { backend.setState(STATE_SENT_OWN, it) }
            }
        }

        // 4. 清理
        prune(dir, self)

        val message = when {
            sentOps == 0 && !relayed && received == 0 && rejected == 0 -> "没有需要交换的内容"
            else -> buildString {
                if (sentOps > 0) append("已发送 $sentOps 条")
                if (relayed) append(if (isEmpty()) "已中继" else "，已中继")
                if (received > 0) append(if (isEmpty()) "收到 $received 条" else "，收到 $received 条")
                if (applied > 0) append("并应用 $applied 条")
                if (rejected > 0) append("（跳过 $rejected 个不兼容/损坏的同步包）")
            }
        }
        return Result(sentOps, relayed, received, applied, bundles, rejected, message)
    }

    private fun ownMaxHlc(self: String): String? {
        var max: String? = null
        backend.rawOps().forEach { op ->
            if (op.origin == self) max = Hlc.max(max, op.hlc)
        }
        return max
    }

    private fun writeBundle(dir: File, self: String, relay: Boolean): Int {
        val stamp = System.currentTimeMillis()
        val suffix = if (relay) "-r" else ""
        val target = File(dir, "bundle-$self-$stamp$suffix-${UUID.randomUUID().toString().take(4)}.zip")
        val tmp = File(dir, ".${target.name}.tmp")
        return try {
            val r = engine.exportBundle(tmp, scopes())
            if (r.ops == 0) {
                tmp.delete()
                0
            } else {
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                r.ops
            }
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    private fun prune(dir: File, self: String) {
        val zips = dir.listFiles { f -> f.isFile && f.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() } ?: return
        zips.drop(KEEP_BUNDLES).forEach { old ->
            val name = old.name
            if (old.delete()) {
                backend.setState("applied:$name", null)
            }
        }
        // 清掉遗留的临时文件（超过 1 小时）
        dir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }?.forEach { tmp ->
            if (System.currentTimeMillis() - tmp.lastModified() > 3_600_000L) {
                runCatching { tmp.delete() }
            }
        }
    }
}
