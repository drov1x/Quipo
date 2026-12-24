package app.quipo.sync.engine

import app.quipo.sync.Bundle
import app.quipo.sync.Hlc
import app.quipo.sync.Merger
import app.quipo.sync.SyncMerger
import app.quipo.sync.SyncOp
import java.io.File
import java.time.LocalDate
import java.util.UUID

/**
 * Windows 同步引擎：把协议/合并（:sync 的协议层）和具体存储（[SyncBackend]）接起来。
 *
 * 职责只有四件事：
 * 1. 本机写操作落地（[applyLocalOp]）；
 * 2. 应用收到的 bundle（严格校验 + 逐 op 容错 + 失败重试 + 时钟推进）；
 * 3. 导出全量 bundle（按同步范围过滤，原始 op 逐行输出）；
 * 4. 首次接入时给没有 op 历史的老数据补基线。
 *
 * 不碰数据库实现、不碰 HTTP/文件交换、不碰 UI——那些在 SyncBackend / SharedDir / Lan / SyncManager。
 */
class SyncEngine(private val backend: SyncBackend, private val workDir: File) {

    /**
     * 本机业务写入产生了新的本地 op 时回调（在释放共享锁之后调用）。
     * 用于 `SyncManager` 的即时同步：只通知「有新东西要推」，不要在回调里做重活。
     */
    @Volatile
    var onLocalChange: (() -> Unit)? = null

    companion object {
        const val APP_VERSION = "0.9.0.0"
        const val STATE_RETRY_CURSOR = "sync_retry_cursor"
        const val RETRY_PAGE_SIZE = 200
        const val RETRY_MAX_PAGES = 10
    }

    private val merger = SyncMerger(backend)

    data class ApplyResult(
        val ops: Int,
        val recorded: Int,
        val duplicate: Int,
        val applied: Int,
        val failed: Int,
        val retried: Int,
        val schemaVersion: Int,
        val checksumVerified: Boolean,
        val manifestDeviceId: String = "",
        /** 包内本机局部段（`local/...`）；普通跨端同步应忽略。 */
        val localSections: Map<String, String> = emptyMap()
    )

    data class ExportResult(val ops: Int, val origins: Int)

    /**
     * 本机业务写入产生的 op：先存原文，再走与远端完全相同的合并逻辑落库。
     * 只有本地业务写（Store 的 CRUD、撤销）调用；远端 op 走 [applyBundle]。
     */
    fun applyLocalOp(op: SyncOp): Boolean {
        var inserted = false
        val changed = synchronized(backend.lock) {
            inserted = backend.rememberRawOp(op, op.toJson(), applied = false)
            backend.transaction {
            // SyncMerger 自己会在真正落库 / 明确拒绝 / no-op 时标 applied；
            // saveRow 失败（引用暂缺等）必须保持未应用，交给后续重试，不能在这里兜底标成已应用。
            merger.ingest(op, force = false)
            }
        }
        // 同步锁释放后再通知。调用方 Store 的 @Synchronized monitor 可能仍被当前线程持有，
        // 所以回调必须只做「置脏 + 投递」这类非阻塞操作，不能同步跑网络或再取其它锁。
        if (inserted) runCatching { onLocalChange?.invoke() }
        return changed
    }

    /** 应用一个 Android 格式的 bundle 文件。解析/版本/校验错误整包拒绝（抛异常）。 */
    fun applyBundle(file: File): ApplyResult = synchronized(backend.lock) {
        val content = Bundle.read(file, Bundle.SCHEMA_VERSION)
        var recorded = 0
        var duplicate = 0
        var applied = 0
        var failed = 0
        content.ops.forEach { op ->
            if (backend.knowsOp(op)) duplicate++ else recorded++
            val result = runCatching { ingestTracked(op, force = false) }
            if (result.isSuccess) {
                if (result.getOrDefault(false)) applied++
            } else {
                failed++
                runCatching {
                    backend.rememberRawOp(op, op.toJson(), applied = false)
                    backend.noteOpFailure(op)
                }
            }
        }
        val retried = retryUnapplied()
        backend.touchDevice(
            deviceId = content.manifest.deviceId,
            name = content.manifest.deviceName,
            platform = content.manifest.platform,
            maxHlc = content.manifest.cursors[content.manifest.deviceId] ?: ""
        )
        ApplyResult(
            ops = content.ops.size,
            recorded = recorded,
            duplicate = duplicate,
            applied = applied + retried,
            failed = failed,
            retried = retried,
            schemaVersion = content.manifest.schemaVersion,
            checksumVerified = true,
            manifestDeviceId = content.manifest.deviceId,
            localSections = content.localSections
        )
    }

    /** 局域网/内存里的 zip 字节走同一个入口（写临时文件后复用 [applyBundle]）。 */
    fun applyBundleBytes(bytes: ByteArray): ApplyResult = synchronized(backend.lock) {
        workDir.mkdirs()
        val tmp = File(workDir, "in-${UUID.randomUUID()}.zip")
        return try {
            tmp.writeBytes(bytes)
            applyBundle(tmp)
        } finally {
            runCatching { tmp.delete() }
        }
    }

    /**
     * 每天首次检查把 `sync_op` 历史压成当前行 + 墓碑（Android 同规则；仅 Windows SQLite 实现重写）。
     * 默认只在全量同步轮次里调用；返回 null 表示当天已检查过。
     */
    fun snapshotIfNeeded(
        todayEpochDay: Long = LocalDate.now().toEpochDay(),
        force: Boolean = false
    ): SyncBackend.SnapshotResult? =
        synchronized(backend.lock) { backend.snapshotOpLogIfNeeded(todayEpochDay, force) }

    /**
     * 旧版升级迁移 + 重放（ToA §2.6）。必须在首次日快照/同步之前调用（Store 初始化）。
     *
     * 旧 PC 把不认识的 occurrence op 标成 applied 却不落行；迁移把这类 op 重置为待重放，
     * 这里立刻重放，避免它们被日快照吞掉。返回回收的 op 数（0 = 已迁移过或无需迁移）。
     */
    fun prepareForTaskOccurrenceUpgrade(): Int = synchronized(backend.lock) {
        val reset = backend.prepareForTaskOccurrenceUpgrade()
        if (reset > 0) {
            // 重放两轮：父 task 的 op 可能比 occurrence 的 hlc 更晚（多设备时钟交错），
            // 第一轮先应用父项，第二轮补建仍等待父项的 occurrence 行。
            retryUnapplied()
            retryUnapplied()
        }
        reset
    }

    /**
     * 导出全量 bundle。`scopes` 只过滤**本机**在关闭范围内产生的 op（它们留在 op 日志里，
     * 重新打开后下次导出自然补发）；收到的远端 op 与未知类型一律照常转发（toPC §11）。
     */
    fun exportBundle(
        target: File,
        scopes: Set<String> = SyncScopes.ALL,
        localSections: Map<String, String> = emptyMap()
    ): ExportResult = synchronized(backend.lock) {
        val self = backend.deviceId
        val ops = backend.rawOps().filter { op ->
            val scope = SyncScopes.scopeOf(op.type)
            scope == null || scope in scopes || op.origin != self
        }
        val byOrigin = LinkedHashMap<String, StringBuilder>()
        val cursors = LinkedHashMap<String, String>()
        ops.forEach { op ->
            byOrigin.getOrPut(op.origin) { StringBuilder() }.append(op.raw).append('\n')
            val prev = cursors[op.origin]
            cursors[op.origin] = if (prev == null) op.hlc else (Hlc.max(prev, op.hlc) ?: op.hlc)
        }
        val manifest = Bundle.Manifest(
            schemaVersion = Bundle.SCHEMA_VERSION,
            appVersion = APP_VERSION,
            deviceId = backend.deviceId,
            deviceName = backend.deviceName,
            platform = "windows",
            createdAt = System.currentTimeMillis(),
            cursors = cursors,
            opsCount = ops.size
        )
        Bundle.write(target, manifest, byOrigin.mapValues { it.value.toString() }, localSections)
        ExportResult(ops = ops.size, origins = byOrigin.size)
    }

    /** 生成一份全量 bundle 的字节（局域网回包用）；没有 op 时返回 null。 */
    fun buildOutgoingBytes(scopes: Set<String> = SyncScopes.ALL): ByteArray? = synchronized(backend.lock) {
        workDir.mkdirs()
        val tmp = File(workDir, "out-${UUID.randomUUID()}.zip")
        return try {
            val r = exportBundle(tmp, scopes)
            if (r.ops == 0) null else tmp.readBytes()
        } finally {
            runCatching { tmp.delete() }
        }
    }

    /**
     * 重试「存下了但没应用成功」的 op（典型：task 先于 list 到达、subtask 先于 task 到达）。
     * 用持久游标 keyset 分页轮转，避免队头坏 op 饿死后排；连续失败 3 次由 store 隔离。
     */
    fun retryUnapplied(): Int = synchronized(backend.lock) {
        var applied = 0
        var pages = 0
        var (cursorHlc, cursorOrigin) = loadRetryCursor()
        while (pages < RETRY_MAX_PAGES) {
            var pending = backend.unappliedOpsAfter(cursorHlc, cursorOrigin, RETRY_PAGE_SIZE)
            if (pending.isEmpty() && cursorHlc != null) {
                cursorHlc = null
                cursorOrigin = null
                backend.setState(STATE_RETRY_CURSOR, "")
                if (pages > 0) break
                pending = backend.unappliedOpsAfter(null, null, RETRY_PAGE_SIZE)
            }
            if (pending.isEmpty()) break
            pending.forEach { op ->
                val r = runCatching { ingestTracked(op, force = true) }
                if (r.isSuccess) {
                    if (r.getOrDefault(false)) applied++
                } else {
                    runCatching { backend.noteOpFailure(op) }
                }
            }
            pages++
            val last = pending.last()
            cursorHlc = last.hlc
            cursorOrigin = last.origin
            backend.setState(STATE_RETRY_CURSOR, "$cursorHlc|$cursorOrigin")
            if (pending.size < RETRY_PAGE_SIZE) break
        }
        applied
    }

    /**
     * 首次接入同步时的历史数据基线：只处理「没有任何 op 历史」的行（老数据/外部写入）。
     *
     * 关键约束：**每一行的基线物理时间必须来自该行自己的 createdAt**（habit_log 用 epochDay 换算），
     * 不能让先处理的行把后面的旧行“抬高”；同物理时间按 counter 递增保证批内唯一。
     * 旧行若已带有效的、更晚的 `hlc`（旧版本最后一次本地修改），保留其物理时间并保证基线不倒退；
     * counter 从 0x8000 起，**不推进本机时钟**，避免把几周前的数据伪装成今天的新修改。
     */
    fun rebaselineMissing(scopes: Set<String> = SyncScopes.ALL): Int = synchronized(backend.lock) {
        val types = SyncScopes.typesFor(scopes)
        data class PendingRow(
            val row: SyncBackend.RowForBaseline,
            val physical: Long,
            val counterFloor: Int
        )
        val pending = ArrayList<PendingRow>()
        types.forEach { type ->
            backend.rowsWithoutOps(type).forEach rowLoop@{ row ->
                // 父项已经不在的孤儿行不生成基线（否则会变成永远 pending 的 op）
                val parentOk = when (type) {
                    "subtask" -> (row.data["taskUuid"] as? String)?.let { backend.readRow("task", it) != null } == true
                    "habit_log" -> (row.data["habitUuid"] as? String)?.let { backend.readRow("habit", it) != null } == true
                    "task_occurrence" -> (row.data["taskUuid"] as? String)?.takeIf { it.isNotBlank() }
                        ?.let { backend.readRow("task", it) != null && backend.tombstoneHlc("task", it) == null } == true
                    "task" -> (row.data["listUuid"] as? String)?.takeIf { it.isNotBlank() }
                        ?.let { backend.readRow("list", it) != null } ?: true
                    else -> true
                }
                if (!parentOk) return@rowLoop
                val basePhysical = baselinePhysical(type, row)
                val existing = Hlc.normalize(row.hlc)?.let { Hlc.parse(it) }
                // 旧行自带更晚的有效 hlc：保留（不倒退）；否则用该行 createdAt 对应的物理时间
                val physical = if (existing != null && existing.physical > basePhysical) existing.physical else basePhysical
                val floor = if (existing != null && existing.physical == physical) existing.counter + 1 else 0x8000
                pending += PendingRow(row, physical, maxOf(0x8000, floor))
            }
        }
        // 先按「每行自己的物理时间」排序，再为同一物理时间分配递增 counter
        pending.sortWith(compareBy<PendingRow>({ it.physical }, { it.counterFloor }, { it.row.type }, { it.row.id }))
        val device = backend.deviceId
        val deviceSuffix = device.take(4)
        var count = 0
        var index = 0
        while (index < pending.size) {
            val groupPhysical = pending[index].physical
            var end = index
            var nextCounter = 0x8000
            while (end < pending.size && pending[end].physical == groupPhysical) {
                nextCounter = maxOf(nextCounter, pending[end].counterFloor)
                end++
            }
            var physical = groupPhysical
            var counter = nextCounter
            for (k in index until end) {
                val row = pending[k].row
                val type = row.type
                while (true) {
                    if (counter > Hlc.MAX_COUNTER) {
                        physical += 1
                        counter = 0
                    }
                    val probe = Hlc.format(physical, counter, deviceSuffix)
                    val op = SyncOp(
                        op = SyncOp.OP_UPSERT,
                        type = type,
                        id = row.id,
                        hlc = probe,
                        origin = device,
                        data = emptyMap()
                    )
                    if (!backend.knowsOp(op)) break
                    counter++
                }
                val hlc = Hlc.format(physical, counter, deviceSuffix)
                counter++
                val data = LinkedHashMap<String, Any?>(row.data)
                val stamps = LinkedHashMap<String, String>()
                if (type in Merger.FIELD_LEVEL_TYPES) {
                    row.data.keys.forEach { field ->
                        val existing = row.fieldHlc[field]?.let { Hlc.normalize(it) }
                        stamps[field] = existing ?: hlc
                    }
                    // 清单归属的兼容别名
                    val listStamp = Hlc.max(stamps["listId"], stamps["listUuid"])
                    if (listStamp != null) {
                        stamps["listId"] = listStamp
                        stamps["listUuid"] = listStamp
                    }
                    data[Merger.FIELD_HLC] = stamps
                }
                val op = SyncOp(
                    op = SyncOp.OP_UPSERT,
                    type = type,
                    id = row.id,
                    hlc = hlc,
                    origin = device,
                    data = data
                )
                backend.commitBaseline(op, op.toJson(), if (type == "task") stamps else null)
                count++
            }
            index = end
        }
        // 即使没有缺基线的行，也标记「基线历史已对齐」；日快照等后续维护以此为准。
        backend.setState("rebased", "1")
        count
    }

    private fun baselinePhysical(type: String, row: SyncBackend.RowForBaseline): Long {
        // 贡献的物理时间是工作轮开始时刻（不是 epochDay，避免数量级错误）。
        if (type == "pomodoro_contribution") {
            (row.data["startedAt"] as? Number)?.toLong()?.let { if (it > 0) return it }
        }
        if (type == "habit_log") {
            val epochDay = (row.data["epochDay"] as? Number)?.toLong()
                ?: row.id.substringAfterLast('@', "").toLongOrNull()
            if (epochDay != null) return epochDay * 86_400_000L
        }
        val created = (row.data["createdAt"] as? Number)?.toLong()
        if (created != null && created > 0) return created
        Hlc.parse(row.hlc)?.let { return it.physical }
        return 0L
    }

    // ---------------- 内部 ----------------

    private fun ingestTracked(op: SyncOp, force: Boolean): Boolean {
        val changed = backend.transaction {
            val result = merger.ingest(op, force = force)
            if (op.hasValidHlc) backend.receiveHlc(op.hlc)
            result
        }
        return changed
    }

    private fun loadRetryCursor(): Pair<String?, String?> {
        val saved = backend.getState(STATE_RETRY_CURSOR) ?: return null to null
        if (saved.isBlank()) return null to null
        val sep = saved.lastIndexOf('|')
        if (sep <= 0) return null to null
        return saved.substring(0, sep) to saved.substring(sep + 1)
    }
}
