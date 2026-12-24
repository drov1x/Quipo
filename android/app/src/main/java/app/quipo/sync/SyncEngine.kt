package app.quipo.sync

import android.content.Context
import android.util.Log
import app.quipo.BuildConfig
import app.quipo.data.AppDatabase
import app.quipo.data.SyncPrefs
import app.quipo.data.SyncSchema
import app.quipo.widget.WidgetUpdater
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File
import java.time.LocalDate

/**
 * 同步引擎：把数据库变更变成 op log，把对端的 op log 应用回数据库。
 *
 * 分工：
 * - [SyncSchema] 负责"哪些行变了"（触发器），本类负责"变成什么 op"
 * - [SyncMerger] 负责合并的语义，本类只管把合并结果写回 SQLite
 *
 * 线程模型：所有方法都在 [syncLock] 内串行执行，调用方放在 IO 线程。
 *
 * P1-1 加固（详见 docs/SYNC.md 与任务汇报）：
 * - 逐 op 容错：单条 op 异常只记录/计入失败次数，不整包回滚；连续失败达上限的坏 op 被隔离，不无限重试；
 * - 重试公平：`sync_op` 重试队列按 `(hlc, origin)` 分页 + 持久游标轮转，大队列不会饿死后排正常 op；
 * - HLC 持久化：`sync_state.hlc` 与数据同事务落盘；恢复时再取「保存的 last ∪ 各表/sync_op/墓碑里最大 HLC」兜底；
 * - 关闭范围：`drainOutbox` 只处理当前开启范围的 outbox 行，关闭期间的行原样保留、重开后补发；
 * - 协议校验：bundle 的 formatVersion/schemaVersion、op 的 version/操作类型/HLC 都在应用前校验；
 * - 未知字段保留：由 [SqliteSyncStore] 的 `sync_extra` 旁路表 + 本类 `loadRowSnapshot` 的整行读取共同实现；
 * - 共享目录中继与清理：应用了新远端 op 的节点也写一份全量中继包（避免 ping-pong 标志位控制），
 *   并清理旧 bundle 与失效的 `applied:*` 状态；
 * - `appVersion` 取 `BuildConfig.VERSION_NAME`；bundle 的 `cursors` 与 PC 对齐为 origin → 最大 HLC。
 *
 * 第二轮复审（ToA 2026-12-15 r2）：
 * - P0-1 写端字段时间戳：`buildUpsert` 的旧戳只取当前行内 `fieldHlc`；`sync_row_state` 仅用于判断值变化，
 *   并在每次远端 apply 后刷新（`onRowChanged` / `syncRowStateFromDb`）；`listUuid` 戳键归一为 `listId`；
 * - P0-2 删除复活窗口：`applyBundleFile` 先 drain 本地 outbox；`drainOutbox` 的 delete 分支无条件 `deleteRow`；
 * - P1-1 解析容错约定：解析/完整性/版本错误整包拒绝（见 [Bundle.read]），语义/应用层失败逐 op 容错。
 */
class SyncEngine(private val context: Context) {

    private val db: SupportSQLiteDatabase
        get() = AppDatabase.get(context).openHelper.writableDatabase

    private val deviceId: String get() = SyncPrefs.deviceId(context)

    /**
     * 本地 op「进入 op 日志」的代际计数，以及已经保证发给本轮每台对端的代际。
     *
     * 客户端一轮同步的顺序是：buildOutgoingBundle() → POST → applyBundleFile(reply)。
     * 若用户在等回包期间又改了数据（例如操作 1 后约 0.4s 再做操作 2），第二条 outbox 会被
     * reply 的兜底 drain 写进 op 日志并从 outbox 删除；`pendingCount()` 必须仍报告有本地待发，
     * 即时循环才会再推一轮。同样，`syncAllPaired` 一轮会依次同步多台对端：若操作 2 在同步
     * B、C 之间到达，C 的出站包会带上它，但已经同步过的 B 没有，不能仅凭后续构建就认为
     * 所有对端都已发过。
     *
     * 代际规则：
     * - `applyBundleFile` 入站前兜底 drain、`buildOutgoingBundle` 打包 drain 产出本地 op 时
     *   `localDrainGen++`（直接调用 `drainOutbox()` 不改变代际，诊断/共享目录路径不打扰计数）；
     * - `syncAllPaired` 每轮先 `beginOutgoingRound()`：本轮**第一次实际构建出站包**（包含它
     *   自己 drain 出的已有 outbox）认领当时代际；本轮后续对端的构建不认领（传
     *   `acknowledgeDrained=false`）。因此本轮进行中产生的 op（无论 reply drain 还是下一次
     *   build drain）都会留下 `localDrainGen > ackedLocalDrainGen`，轮末 `pendingCount() > 0`
     *   → 即时循环再跑一整轮，保证已经同步过的对端也收到；
     * - 单台同步/服务端「先 apply 再 build」的 `buildOutgoingBundle(默认 true)` 仍立即认领。
     * 只在内存中：进程被杀后 op 已在日志里，5min/后台全量同步会补发。
     */
    private var localDrainGen: Long = 0L
    private var ackedLocalDrainGen: Long = 0L
    /** `syncAllPaired` 一轮里尚未出现「第一次实际构建」时为 true，由该次构建消费并认领代际。 */
    private var roundFirstBuildPending: Boolean = false

    val logDir: File by lazy {
        File(context.filesDir, "sync").apply { mkdirs() }
    }

    private val logFile: File get() = File(logDir, "ops-$deviceId.jsonl")

    /**
     * 本机时钟。种子取「持久化的 last + 库里已有的最大 HLC」（见 [clockSeed]），
     * 因此即使上次进程在事务提交后、saveState 前被杀，恢复出的新 HLC 也一定大于已有数据。
     */
    private val clock: Hlc.Clock by lazy {
        Hlc.Clock(deviceId, clockSeed())
    }

    data class Result(
        val sent: Int = 0,
        val received: Int = 0,
        val applied: Int = 0,
        val bundles: Int = 0,
        /** 因版本不兼容/损坏被跳过的包数量。 */
        val rejected: Int = 0,
        val message: String = ""
    )

    /** 一轮共享目录交换的中间结果。 */
    private data class Inbound(
        val received: Int,
        val applied: Int,
        val handled: Int,
        val rejected: Int
    )

    // ---------------- 对外 ----------------

    /**
     * 完整跑一轮：本地变更落日志 → 写包到共享目录 → 读别人的包并应用 → 中继 → 清理。
     *
     * @param shareDir 共享目录；null 时只做本地整理，不交换
     */
    @Synchronized
    fun syncNow(shareDir: File?): Result {
        backfillOpsFromLog()
        val rebased = rebaselineIfNeeded()
        val drained = drainOutbox()
        if (shareDir == null) {
            return Result(sent = drained, message = "已整理本地变更 $drained 条（未设置共享目录）")
        }
        shareDir.mkdirs()
        // 有新 op（本地变更 / 补齐的基线历史）才写自己的包；中继包由 relayIfPending 单独处理
        val newOps = rebased + drained
        val sent = if (newOps > 0) writeBundle(shareDir) else 0
        val inbound = applyIncoming(shareDir)
        if (inbound.applied > 0) saveState(STATE_RELAY_PENDING, "1")
        relayIfPending(shareDir)
        pruneShareDir(shareDir)
        val message = when {
            sent == 0 && inbound.handled == 0 && inbound.rejected == 0 -> "没有需要交换的内容"
            else -> buildString {
                append("已发送 $sent 条，收到并应用 ${inbound.applied} 条")
                if (inbound.rejected > 0) append("（跳过 ${inbound.rejected} 个不兼容/损坏的同步包）")
            }
        }
        return Result(
            sent = sent,
            received = inbound.received,
            applied = inbound.applied,
            bundles = inbound.handled,
            rejected = inbound.rejected,
            message = message
        )
    }

    /** 应用一个外部 bundle 文件（局域网直连收到后用）。 */
    @Synchronized
    fun applyBundleFile(file: File): Int {
        /*
         * P0-2：先 drain 本地 outbox，再应用 LAN 入站。
         *
         * 否则「本地刚删除、还没 drain（墓碑未落库）」时收到一条旧 upsert：
         * SyncMerger 既看不到行也看不到墓碑，会把已删除的行插回来；虽然 drain 的 delete 分支
         * 现在也会无条件删掉它，但先在入站前把本地删除/修改落成 op+墓碑，可以从源头消除这个复活窗口。
         * 失败不阻塞入站（drain 的 delete 分支仍会兜底删行）。
         */
        /*
         * 这里 drain 出来的本地 op 不会自动进入「当前这一轮客户端请求」的包里：
         * 客户端是先 buildOutgoingBundle 发出、再 applyBundleFile(reply) 兜底入站。
         * 如果用户在等回包期间又改了数据（例如改完一条约 0.4s 再改第二条），
         * 第二条 outbox 会被这里 drain 进 op 日志并从 outbox 删除；若不标记，
         * 即时循环看到 pendingCount=0 就不会再推，对端只能等 5 分钟全量/后台同步。
         * 服务端路径随后会 buildOutgoingBundle，把标记清掉并随本次应答发给请求方。
         */
        val drainedLocal = runCatching { drainOutbox() }
            .onFailure { Log.w(TAG, "入站前 drain 本地 outbox 失败，继续应用入站包", it) }
            .getOrDefault(0)
        if (drainedLocal > 0) {
            localDrainGen++
            Log.i(TAG, "入站前 drain 本地 outbox $drainedLocal 条（localDrainGen=$localDrainGen，待本轮结束判断是否补推）")
        }
        val applied = applyBundleDirect(file)
        if (applied > 0) {
            // 局域网收到的变更也要能经共享目录中继给第三台设备（下轮 syncNow 时写出）
            runCatching { saveState(STATE_RELAY_PENDING, "1") }
            runCatching { AppDatabase.get(context).invalidationTracker.refreshVersionsAsync() }
            // 入站变更落库后刷新主屏幕小组件（后台同步/常驻服务路径也在同进程）
            WidgetUpdater.refreshAll(context)
        }
        return applied
    }

    /** `syncAllPaired` 一轮开始：让本轮第一次实际构建的出站包认领它当时包含的本地 op。 */
    @Synchronized
    fun beginOutgoingRound() {
        roundFirstBuildPending = true
    }

    /** 生成一个"只含本机新增"的 bundle，返回文件；无内容返回 null。 */
    @Synchronized
    fun buildOutgoingBundle(acknowledgeDrained: Boolean = true): File? {
        backfillOpsFromLog()
        rebaselineIfNeeded()
        val drained = drainOutbox()
        if (drained > 0) localDrainGen++
        val root = File(context.cacheDir, "sync-out").apply { mkdirs() }
        // 每个包独占一个子目录：以前每次都清空 sync-out，
        // 并发的服务端线程/自动同步会互相删掉对方刚生成、还没读完的包（偶发断连/空包）。
        root.listFiles()?.forEach { old ->
            if (System.currentTimeMillis() - old.lastModified() > 60_000L) {
                runCatching { old.deleteRecursively() }
            }
        }
        val dir = File(root, java.util.UUID.randomUUID().toString()).apply { mkdirs() }
        val file = writeBundleFile(dir) ?: return null
        // 本轮第一次实际构建一定认领（含它自己刚 drain 出来的已有 outbox）；后续构建只有
        // 单台/服务端调用（acknowledgeDrained=true）才认领，syncAllPaired 的后续对端不认领。
        val ack = roundFirstBuildPending || acknowledgeDrained
        roundFirstBuildPending = false
        if (ack && ackedLocalDrainGen != localDrainGen) {
            ackedLocalDrainGen = localDrainGen
            Log.i(TAG, "本地 op 代际 $ackedLocalDrainGen 已纳入当前出站包（本轮对端全部覆盖）")
        }
        return file
    }

    private fun applyBundleDirect(file: File): Int {
        val content = try {
            Bundle.read(file, Bundle.SCHEMA_VERSION)
        } catch (e: Exception) {
            // P1-1 约定：解析/完整性/版本错误 = 整包拒绝（不应用、不崩；LAN 路径无需记 applied 状态）
            Log.w(TAG, "整包拒绝局域网同步包 ${file.name}（不应用）：${e.message}")
            return 0
        }
        var applied = 0
        var touchedTimetable = false
        var touchedAppearance = false
        var touchedReminder = false
        db.beginTransaction()
        try {
            db.execSQL("INSERT OR REPLACE INTO `sync_state` (`k`,`v`) VALUES ('applying','1')")
            content.ops.forEach { op ->
                /*
                 * 这里不能按"这条 op 见过"就直接跳过：
                 * 合并层（SyncMerger）会区分"确实处理完了"和"本地行又回退了"，
                 * 后者要按 LWW 重新应用一次（同名清单冲突后就是这样自愈的）。
                 *
                 * 单条失败不能拖垮整包：记日志 + 记失败次数（达上限隔离），继续下一条。
                 */
                val ok = runCatching { applyOp(op) }
                    .onFailure { e ->
                        Log.e(TAG, "应用 op 失败 ${op.type}:${op.id}（${op.origin}@${op.hlc}）", e)
                        runCatching { store.noteOpFailure(op) }
                    }
                    .getOrDefault(false)
                if (ok) applied++
                if (ok && op.type in TIMETABLE_TYPES) touchedTimetable = true
                if (ok && op.type in APPEARANCE_TYPES) touchedAppearance = true
                if (ok && op.type in REMINDER_TYPES) touchedReminder = true
                // 畸形 HLC 不推进本地时钟，避免把时钟带偏
                if (op.hasValidHlc) runCatching { clock.receive(op.hlc) }
            }
            db.execSQL("INSERT OR REPLACE INTO `sync_state` (`k`,`v`) VALUES ('applying','0')")
            // 与数据同事务落盘时钟
            saveState(SyncSchema.STATE_HLC, clock.last)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        var retriedReminder = false
        val retried = retryUnapplied { if (it.type in REMINDER_TYPES) retriedReminder = true }
        if (touchedTimetable || retried > 0) {
            runCatching { app.quipo.data.TimetablePrefs.onExternalChanged(context) }
        }
        if (touchedAppearance || retried > 0) {
            runCatching { app.quipo.data.AppearancePrefs.onExternalChanged(context) }
        }
        // F09 A1：提醒相关实体（任务/重复期/习惯/打卡/备忘/课程/课表）入站后统一对账一次；
        // 不能只在课表变化时重排，否则远端新建/删除/完成的提醒要等回前台或 24h 兜底才生效。
        if (touchedReminder || retriedReminder) {
            runCatching { app.quipo.notify.ReminderScheduler.reconcileAsync(context) }
        }
        return applied + retried
    }

    /**
     * 还有多少条本地变更没打包发出去（用于"改完就同步"）。
     *
     * 只统计当前**开启**的同步范围内的 outbox：关闭范围里的修改会保留在 outbox 里等重新打开后补发，
     * 不应让"改完就同步"循环以为一直有待发数据。
     */
    @Synchronized
    fun pendingCount(): Int {
        val scoped = inScopeEntities()
        if (scoped.isEmpty()) return 0
        val placeholders = scoped.joinToString(",") { "?" }
        val outbox = db.query(
            "SELECT COUNT(*) FROM `sync_outbox` WHERE `entity` IN ($placeholders)",
            scoped.toTypedArray()
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        // 入站应用前 drain 出的本地 op 可能已写进 op 日志、但不在本轮已发出的包里。
        // 至少报 1，让即时同步循环再推一轮（见 localDrainGen 注释）。
        return outbox + if (localDrainGen > ackedLocalDrainGen) 1 else 0
    }

    /** 只导出、不导入（诊断用）。 */
    @Synchronized
    fun exportLatest(target: File): File? {
        drainOutbox()
        if (!target.mkdirs() && !target.isDirectory) return null
        return writeBundleFile(target)
    }

    // ---------------- 1. 变更 → op ----------------

    /**
     * 处理 outbox：每条变更生成一条 op 追加进日志。
     *
     * P1-1 关闭范围：只处理当前开启范围的 outbox 行；关闭范围的行保留在 outbox（并压缩成每行最新一条），
     * 重新打开范围后下一轮 `drainOutbox` 就能补发，不会丢关闭期间的本地修改。
     *
     * @return 生成的 op 条数
     */
    @Synchronized
    fun drainOutbox(limit: Int = 500): Int {
        // 升级兜底：给「行内有 fieldHlc 但没有 sync_row_state」的 task 补一份当前值基线（见函数注释）
        backfillRowStateForTasks()
        // 每个 (entity, rowKey) 只保留最新一条待处理变更：快照 + LWW 语义下旧行没有意义，
        // 也避免长期关闭某个范围时同一行被反复修改导致 outbox 无限增长。
        compactOutbox()
        val scoped = inScopeEntities()
        if (scoped.isEmpty()) return 0
        val placeholders = scoped.joinToString(",") { "?" }
        val outbox = ArrayList<Triple<Long, String, Pair<String, String>>>()
        db.query(
            "SELECT `seq`, `entity`, `rowKey`, `op` FROM `sync_outbox` " +
                "WHERE `entity` IN ($placeholders) ORDER BY `seq` LIMIT ?",
            (scoped + limit.toString()).toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                outbox += Triple(c.getLong(0), c.getString(1), c.getString(2) to c.getString(3))
            }
        }
        if (outbox.isEmpty()) return 0

        val sb = StringBuilder()
        val ops = ArrayList<SyncOp>()
        // 行在本地已经不存在的过期 upsert（例如远端删除先到）：丢弃 outbox 行并清残留状态
        val staleRows = ArrayList<Pair<String, String>>()
        /*
         * P0-2：drain 事务期间同样压住 outbox 触发器（applying=1）。
         * 删除分支现在会真正删行（可能删掉被旧 upsert 复活的清单/任务），而 delete 触发器在
         * applying=0 时会给刚删的行再排一条 delete outbox，导致 drain 完还残留待发删除；
         * 清单删除时顺带 UPDATE tasks.listId 也会触发 update outbox。drain 自己产生的写库
         * 都不应该再进 outbox。事务内设置，失败回滚会一并恢复。
         */
        val priorApplying = state("applying") ?: "0"
        db.beginTransaction()
        try {
            db.execSQL("INSERT OR REPLACE INTO `sync_state` (`k`,`v`) VALUES ('applying','1')")
            outbox.forEach { (_, entity, pair) ->
                val (rowKey, opKind) = pair
                if (opKind == SyncOp.OP_DELETE) {
                    val op = SyncOp(
                        op = SyncOp.OP_DELETE, type = entity, id = rowKey,
                        hlc = clock.next(), origin = deviceId
                    )
                    sb.append(op.toJson()).append('\n')
                    ops += op
                    /*
                     * P0-2：本地删除落墓碑（记录 delete op 的 HLC），并且**无条件确保最终行不存在**。
                     *
                     * 本地删除发生在业务层（行已物理删除），但「删除后、drain 前」若收到迟到的旧 upsert
                     * （典型：LAN 入站不先 drain），行会被重新插回；只写墓碑不删行会让已删除的日程复活。
                     * 因此：已有更新的墓碑不回退；行存在就删掉（清单 delete 会按 P0-4 摘任务/清 alias）；
                     * 行不存在也照样写墓碑，防更迟到的旧 upsert 复活。
                     */
                    val existingTombstone = store.tombstoneHlc(op.type, op.id)
                    if (existingTombstone == null || Hlc.compare(op.hlc, existingTombstone) > 0) {
                        store.putTombstone(op)
                    }
                    store.deleteRow(op.type, op.id)
                    clearRowState(op.key)
                    store.clearRowExtras(op.type, op.id)
                    return@forEach
                }
                // loadRowSnapshot 走 SyncStore.readRow：带回本地保留的未知字段与行内 fieldHlc（写端戳的唯一真相）
                val snapshot = loadRowSnapshot(entity, rowKey)
                if (snapshot == null) {
                    staleRows += entity to rowKey
                    return@forEach
                }
                val op = buildUpsert(entity, rowKey, snapshot)
                sb.append(op.toJson()).append('\n')
                ops += op
                stampRow(entity, rowKey, op.hlc, op.data)
            }
            // 本机刚生成的 op 已经反映在当前数据里：直接标成已应用，不占重试队列
            ops.forEach { store.rememberOp(it, applied = true) }
            // 选中的 outbox 行要么已产出 op，要么对应的行已不存在（过期变更）：都从 outbox 清掉
            val ids = outbox.joinToString(",") { it.first.toString() }
            db.execSQL("DELETE FROM `sync_outbox` WHERE `seq` IN ($ids)")
            staleRows.forEach { (entity, rowKey) ->
                clearRowState("$entity:$rowKey")
                store.clearRowExtras(entity, rowKey)
            }
            if (ops.isNotEmpty()) saveState(SyncSchema.STATE_HLC, clock.last)
            db.execSQL(
                "INSERT OR REPLACE INTO `sync_state` (`k`,`v`) VALUES ('applying', ?)",
                arrayOf(priorApplying)
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        if (sb.isNotEmpty()) logFile.appendText(sb.toString())
        return ops.size
    }

    /**
     * 只合并同一 `(entity, rowKey)` 的多条待处理变更，保留最新一条（seq 最大）。
     *
     * 安全性：op 是整行快照，LWW 只关心最终状态；同一行「改两次」「先改后删」保留最新即可；
     * 删除后重建会换新 uuid（新 rowKey），不会和旧行混在一起。
     */
    private fun compactOutbox() {
        db.execSQL(
            "DELETE FROM `sync_outbox` WHERE `seq` NOT IN " +
                "(SELECT MAX(`seq`) FROM `sync_outbox` GROUP BY `entity`, `rowKey`)"
        )
    }

    // ---------------- 写端字段级合并状态（P0-1） ----------------

    /** 当前行的写端快照：业务列（含未知字段；listId 为本地 id）+ 行内 fieldHlc（唯一真相，已归一）。 */
    private data class RowSnapshot(val data: Map<String, Any?>, val fieldHlc: Map<String, String>)

    /** `sync_row_state` 里的旧快照（旧值 + 旧戳 + 旧清单引用格式）。 */
    private data class PrevState(
        val values: Map<String, Any?>,
        val stamps: Map<String, String>,
        /** 新格式 payload 带 `listId`；升级前遗留的旧格式 payload 带 `listUuid`。 */
        val hasPrevListId: Boolean,
        val prevListId: Long?,
        val prevListUuid: String?
    )

    /**
     * 读当前行：业务列（含未知字段）+ 行内 fieldHlc。
     *
     * P0-1：旧字段时间戳以**行内 fieldHlc**为唯一真相；`sync_row_state` 只用来判断「哪些字段的值被本地改了」，
     * 不再作为旧戳来源（它可能过期）。
     */
    private fun loadRowSnapshot(entity: String, rowKey: String): RowSnapshot? {
        val row = store.readRow(entity, rowKey) ?: return null
        val data = LinkedHashMap(row)
        data.remove(Merger.FIELD_HLC)
        val rawStamps = LinkedHashMap<String, String>()
        (row[Merger.FIELD_HLC] as? Map<*, *>)?.forEach { (k, v) ->
            val key = k as? String
            val value = v as? String
            if (key != null && value != null) rawStamps[key] = value
        }
        val stamps =
            if (entity == SyncSchema.FIELD_LEVEL_ENTITY) normalizeFieldStamps(rawStamps, data.keys)
            else emptyMap()
        return RowSnapshot(data, stamps)
    }

    /** 行快照 → `sync_row_state` 载荷（task 带上归一后的 fieldHlc，用于下次写端校验「旧快照是否过期」）。 */
    private fun rowStatePayload(entity: String, snap: RowSnapshot): Map<String, Any?> {
        val payload = LinkedHashMap(snap.data)
        if (entity == SyncSchema.FIELD_LEVEL_ENTITY && snap.fieldHlc.isNotEmpty()) {
            payload[Merger.FIELD_HLC] = snap.fieldHlc
        }
        return payload
    }

    /**
     * 远端 apply 成功后刷新 `sync_row_state`（行被删除则清掉）。
     *
     * P0-1：以前只有本地 `stampRow` 会写 `sync_row_state`；远端 op 应用后不刷新，
     * 本地下一次编辑就会把远端字段当成「本地改动」重盖当前 HLC。
     */
    private fun syncRowStateFromDb(entity: String, id: String) {
        val snap = loadRowSnapshot(entity, id)
        if (snap == null) clearRowState("$entity:$id")
        else saveRowState("$entity:$id", rowStatePayload(entity, snap))
    }

    /**
     * 升级边界入口：在用户首次编辑前，尽早补齐旧库缺少的 task 基线（幂等，可重复调用）。
     *
     * 旧库（写端字段级合并之前）的 tasks 行自带 `fieldHlc`，却没有 `sync_row_state`。
     * [buildUpsert] 需要 `sync_row_state` 里的「编辑前旧值 + 旧戳」才能识别本地真正改了哪些字段：
     * - 编辑前先补基线 → 旧值是编辑前的；随后改 title，title 对不上旧值 → 盖新戳；
     * - 拖到 [drainOutbox] 里才补 → 补到的是编辑**之后**的值，title 看起来「没变」→ op 仍带旧戳，
     *   对端按旧 HLC 会把它当旧值忽略（本轮复审的升级边界问题）。
     *
     * 因此由 `SyncCoordinator.start` 在进程启动、用户可编辑之前同步调用一次；
     * 只补缺行、不覆盖已有 `sync_row_state`、不改同步协议/基线语义。
     * [drainOutbox] 里仍保留同一兜底，覆盖运行期才出现的旧格式行。
     */
    @Synchronized
    internal fun ensureUpgradeBaseline() {
        val count = backfillRowStateForTasks()
        if (count > 0) Log.i(TAG, "升级基线补齐 $count 条 task 行（首次编辑前）")
    }

    /**
     * 升级兜底：给「行内有 fieldHlc 但没有 sync_row_state」的 task 补一份当前值基线。
     *
     * 这样升级后第一次本地编辑还能靠「旧快照戳 == 行内戳 + 值比较」识别出改动字段；
     * 不补的话只能保守保留旧戳（不重盖远端字段，但本地改动可能拿不到新戳）。
     * 只在缺少基线时写，不覆盖已有（可能记录了待发本地改动前旧值的）快照。
     *
     * @return 本次补写的基线行数（0 表示没有缺基线的行）
     */
    private fun backfillRowStateForTasks(): Int {
        val missing = ArrayList<String>()
        db.query(
            "SELECT t.`uuid` FROM `tasks` t WHERE t.`uuid` <> '' AND t.`fieldHlc` <> '' " +
                "AND NOT EXISTS (SELECT 1 FROM `sync_row_state` s WHERE s.`k` = 'task:' || t.`uuid`)"
        ).use { c ->
            while (c.moveToNext()) missing += c.getString(0)
        }
        var backfilled = 0
        missing.forEach { uuid ->
            val snap = loadRowSnapshot("task", uuid) ?: return@forEach
            saveRowState("task:$uuid", rowStatePayload("task", snap))
            backfilled++
        }
        return backfilled
    }

    /**
     * 归一化字段时间戳表：
     * - 旧版本 / PC 的 `listUuid` 戳键统一映射到 `listId`（两者都有时取较新）；
     * - 只保留 `validFields` 内的真实字段（丢掉历史遗留的 `fieldHlc`/`listUuid` 泄漏键）；
     * - 只保留合法 HLC（畸形值不参与比较，也不能压住重盖）。
     */
    private fun normalizeFieldStamps(raw: Map<String, String>, validFields: Set<String>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        raw.forEach { (rawKey, rawValue) ->
            val key = if (rawKey == "listUuid") "listId" else rawKey
            if (key !in validFields) return@forEach
            val stamp = Hlc.normalize(rawValue) ?: return@forEach
            val current = out[key]
            if (current == null || Hlc.compare(stamp, current) > 0) out[key] = stamp
        }
        return out
    }

    /**
     * 读 `sync_row_state` 的旧快照（旧值 + 旧戳）。
     * 兼容升级前遗留格式：旧 payload 的清单引用键是 `listUuid`（没有 `listId`）；
     * 新格式是 `listId`。两者都在时以 `listId` 为准（`loadPrevState` 的 values 不含 listUuid）。
     */
    private fun loadPrevState(key: String, validFields: Set<String>): PrevState? {
        val payload = rowState(key) ?: return null
        val rawStamps = LinkedHashMap<String, String>()
        (payload[Merger.FIELD_HLC] as? Map<*, *>)?.forEach { (k, v) ->
            val kk = k as? String
            val vv = v as? String
            if (kk != null && vv != null) rawStamps[kk] = vv
        }
        val values = LinkedHashMap<String, Any?>()
        payload.forEach { (k, v) ->
            when (k) {
                Merger.FIELD_HLC, "listUuid" -> {}
                else -> values[k] = v
            }
        }
        return PrevState(
            values = values,
            stamps = normalizeFieldStamps(rawStamps, validFields),
            hasPrevListId = payload.containsKey("listId"),
            prevListId = (payload["listId"] as? Number)?.toLong(),
            prevListUuid = payload["listUuid"] as? String
        )
    }

    private fun listUuidById(listId: Long?): String? {
        if (listId == null) return null
        return db.query("SELECT `uuid` FROM `lists` WHERE `id` = ?", arrayOf(listId)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }

    /** 清单别名 canonical（与 SqliteSyncStore 同规则：最多 8 跳，防环）。 */
    private fun canonicalListUuid(uuid: String?): String? {
        if (uuid == null) return null
        var cur = uuid
        repeat(8) {
            val next = db.query(
                "SELECT `target` FROM `sync_alias` WHERE `type` = 'list' AND `uuid` = ?",
                arrayOf(cur)
            ).use { if (it.moveToFirst()) it.getString(0) else null } ?: return cur
            if (next == cur) return cur
            cur = next
        }
        return cur
    }

    /** 当前行清单归属的 canonical 身份（null = 收件箱）。 */
    private fun currentListIdentity(data: Map<String, Any?>): String? =
        canonicalListUuid(listUuidById((data["listId"] as? Number)?.toLong()))

    /** 旧快照清单归属的 canonical 身份；旧格式（listUuid）与别名都归一到同一身份再比较。 */
    private fun prevListIdentity(prev: PrevState): String? {
        val prevUuid = if (prev.hasPrevListId) listUuidById(prev.prevListId) else prev.prevListUuid
        return canonicalListUuid(prevUuid)
    }

    /**
     * 生成 upsert：日程（task）按字段比较旧快照，算出真正变化的字段。
     *
     * P0-1 写端规则：
     * 1. 旧字段时间戳只取**当前行 `fieldHlc`**（[RowSnapshot.fieldHlc]）；`sync_row_state` 仅用于判断值是否变化；
     * 2. 行内没有戳的字段（新列/未知字段/旧数据）本次写入给新戳 `hlc`；
     * 3. 只有当「旧快照中该字段的戳 == 行内戳」时才信任旧值比较：值变了才盖 `hlc`；
     *    旧快照过期/缺失该字段/戳对不上时保守保留行内戳，绝不把远端字段重盖成当前 HLC；
     * 4. 清单归属戳键统一为 `listId`（`listUuid` 在读取时归一为 `listId`），值比较按 canonical 清单身份，
     *    本地改 notes 不会重盖清单归属戳；payload 仍按原约定生成 `listUuid` 引用；
     *    另外在 fieldHlc 里附带同值的 `listUuid` 键，兼容 PC Merger 按 data 键名查戳（旧 Android 仍优先读 listId）。
     */
    private fun buildUpsert(
        entity: String,
        rowKey: String,
        snapshot: RowSnapshot,
        hlcOverride: String? = null
    ): SyncOp {
        val key = "$entity:$rowKey"
        val data = snapshot.data
        val hlc = hlcOverride ?: clock.next()

        if (entity == SyncSchema.FIELD_LEVEL_ENTITY) {
            val validFields = data.keys
            val oldStamps = snapshot.fieldHlc
            val prev = loadPrevState(key, validFields)
            val newFieldHlc = LinkedHashMap(oldStamps)

            // 1) 行里还没有戳的字段：本次必须给一个戳
            for (field in data.keys) {
                if (field !in newFieldHlc) newFieldHlc[field] = hlc
            }
            // 2) 用可信的旧值快照识别本地真正改动的字段
            if (prev != null) {
                for (field in data.keys) {
                    val currentStamp = oldStamps[field] ?: continue
                    if (prev.stamps[field] != currentStamp) continue // 旧快照对该字段已过期 → 不信任旧值
                    if (field == "listId") {
                        if (prevListIdentity(prev) != currentListIdentity(data)) newFieldHlc["listId"] = hlc
                        continue
                    }
                    if (!prev.values.containsKey(field)) continue
                    if (prev.values[field] != data[field]) newFieldHlc[field] = hlc
                }
            }

            val payload = LinkedHashMap(data)
            val payloadFieldHlc = LinkedHashMap<String, String>(newFieldHlc)
            // 清单归属：Android 规范戳键是 listId；同时写同值的 listUuid 戳键，让未改动的 PC Merger
            //（按 data 键名查 fieldHlc）也能按字段时间戳比较 listUuid，而不是退回 op.hlc。
            payloadFieldHlc["listId"]?.let { payloadFieldHlc["listUuid"] = it }
            payload[Merger.FIELD_HLC] = payloadFieldHlc
            // 引用改成 uuid 随包走，对端用它换本地 id（payload 的 listUuid 生成逻辑保持不变）
            (data["listId"] as? Number)?.toLong()?.let { id ->
                listUuidById(id)?.let { payload["listUuid"] = it }
            }
            payload.remove("listId")
            return SyncOp(op = SyncOp.OP_UPSERT, type = entity, id = rowKey, hlc = hlc, origin = deviceId, data = payload)
        }
        return SyncOp(
            op = SyncOp.OP_UPSERT,
            type = entity,
            id = rowKey,
            hlc = hlc,
            origin = deviceId,
            data = outgoingRowData(entity, data)
        )
    }

    /**
     * 出站行数据（ToA §2.2）：`task_occurrence` 的跨端 payload **恰好 6 个业务字段**，
     * 绝不带本地 `taskId`/自增 `id` 或其它列。入站仍用 `taskUuid` 解析回本地 id。
     */
    private fun outgoingRowData(entity: String, data: Map<String, Any?>): LinkedHashMap<String, Any?> {
        if (entity != "task_occurrence") return LinkedHashMap(data)
        val out = LinkedHashMap<String, Any?>()
        OCCURRENCE_WIRE_FIELDS.forEach { field -> out[field] = data[field] }
        return out
    }

    /** 把新快照与 hlc 写回行（不触发 outbox：更新触发器只在 hlc 不变时记录），并刷新 `sync_row_state`。 */
    private fun stampRow(entity: String, rowKey: String, hlc: String, data: Map<String, Any?>) {
        val table = tableOf(entity) ?: return
        val key = keyWhere(entity, rowKey) ?: return
        val values = android.content.ContentValues().apply {
            put("hlc", hlc)
            put("origin", deviceId)
            if (entity == SyncSchema.FIELD_LEVEL_ENTITY) {
                @Suppress("UNCHECKED_CAST")
                val fieldHlc = data[Merger.FIELD_HLC] as? Map<String, Any?>
                if (fieldHlc != null) {
                    // 行内只落规范键 listId；wire payload 里为 PC 兼容多带的同值 listUuid 别名不落库
                    val stored = if (fieldHlc.containsKey("listId")) fieldHlc.filterKeys { it != "listUuid" } else fieldHlc
                    put("fieldHlc", Json.write(stored))
                }
            }
        }
        db.update(
            table,
            android.database.sqlite.SQLiteDatabase.CONFLICT_ABORT,
            values,
            key.first,
            key.second
        )
        // 写回后从行重读快照：payload 用规范格式（listId + 归一 fieldHlc），与远端 apply 刷新保持同一形态
        syncRowStateFromDb(entity, rowKey)
    }

    // ---------------- 2. 写 bundle ----------------

    @Synchronized
    private fun writeBundle(dir: File): Int {
        val file = writeBundleFile(dir) ?: return 0
        return countOps(file)
    }

    private fun writeBundleFile(dir: File): File? {
        val byOrigin = opsByOrigin()
        if (byOrigin.isEmpty()) return null
        // 每次发全量：个人数据量很小（几十 KB），换来的是新设备/relay 一定能拿到历史。
        // 对端按 (origin, hlc) 去重，重复发送无副作用。
        val total = byOrigin.values.sumOf { text -> text.lines().count { it.isNotBlank() } }

        val stamp = System.currentTimeMillis()
        // 同一毫秒内可能先写自己的包、再写中继包：避免重名互相覆盖（保留两份全量包更直观）
        var file = File(dir, "bundle-$deviceId-$stamp.zip")
        var suffix = 1
        while (file.exists()) file = File(dir, "bundle-$deviceId-$stamp-${suffix++}.zip")
        val manifest = Bundle.Manifest(
            // P1-1：schemaVersion 与 Room DB 版本解耦（与 PC 端 LOCAL_SCHEMA_VERSION 同为 11），
            // 只有同步实体结构不兼容变化才升；DB 当前 v14 但同步结构自 v11 起兼容。
            schemaVersion = Bundle.SCHEMA_VERSION,
            // 与 build.gradle.kts 的 versionName 对齐，不再写死
            appVersion = BuildConfig.VERSION_NAME,
            deviceId = deviceId,
            deviceName = SyncPrefs.deviceName(context),
            platform = "android",
            createdAt = stamp,
            // 与 PC 对齐：origin -> 该来源日志里最大的 HLC（老版本写的是条数）
            cursors = maxHlcByOrigin(),
            opsCount = total
        )
        // 先写临时文件再改名：共享目录里的节点只认 *.zip，不会读到写了一半的包
        val tmp = File(dir, ".${file.name}.tmp")
        try {
            Bundle.write(tmp, manifest, byOrigin)
            if (!tmp.renameTo(file)) {
                runCatching { tmp.delete() }
                Bundle.write(file, manifest, byOrigin)
            }
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            throw e
        }
        return file
    }

    private fun countOps(file: File): Int = try {
        Bundle.read(file, Bundle.SCHEMA_VERSION).ops.size
    } catch (e: Exception) {
        0
    }

    // ---------------- 3. 读 bundle 并应用 ----------------

    /**
     * 读取共享目录里其它设备的包并应用。
     *
     * P1-1 容错边界（与 [Bundle.read] 的约定一致）：
     * - **解析 / 完整性 / 版本错误 → 整包拒绝**：`Bundle.read` 抛异常时不应用该包任何 op，
     *   记 `rejected:` 原因（含「同步包整包拒绝」）到 `applied:<name>`，计入 `rejected`，
     *   下一轮不再重复读取/计数，不崩；`message` 会带「跳过 N 个不兼容/损坏的同步包」；
     * - **语义 / 应用层失败 → 逐 op 容错**：包解析通过后，单条 op 抛异常只记日志 + 记失败次数
     *   （达上限隔离）并继续处理同包其余 op，不再整包回滚；
     * - HLC 与数据同事务落盘。
     */
    @Synchronized
    private fun applyIncoming(dir: File): Inbound {
        val bundles = dir.listFiles { f -> f.isFile && f.name.endsWith(".zip") && !f.name.contains("bundle-$deviceId-") }
            ?.sortedBy { it.name } ?: emptyList()

        var received = 0
        var applied = 0
        var handled = 0
        var rejected = 0
        var touchedTimetable = false
        var touchedAppearance = false
        var touchedReminder = false

        db.beginTransaction()
        try {
            db.execSQL("INSERT OR REPLACE INTO `sync_state` (`k`,`v`) VALUES ('applying','1')")
            bundles.forEach { file ->
                if (state("applied:${file.name}") != null) return@forEach
                val content = try {
                    Bundle.read(file, Bundle.SCHEMA_VERSION)
                } catch (e: Exception) {
                    // 整包拒绝：解析/校验/版本不兼容（见 Bundle.read 约定）——不应用、不崩、不重试
                    rejected++
                    Log.w(TAG, "整包拒绝同步包 ${file.name}（不应用）：${e.message}")
                    saveState("applied:${file.name}", "rejected:${e.message ?: e.javaClass.simpleName}")
                    return@forEach
                }
                received += content.ops.size
                content.ops.forEach { op ->
                    // 语义/应用层失败：逐 op 容错（记失败次数、达上限隔离），不整包回滚
                    val ok = runCatching { applyOp(op) }
                        .onFailure { e ->
                            Log.e(TAG, "应用 op 失败 ${op.type}:${op.id}（${op.origin}@${op.hlc}）", e)
                            runCatching { store.noteOpFailure(op) }
                        }
                        .getOrDefault(false)
                    if (ok) applied++
                    if (ok && op.type in TIMETABLE_TYPES) touchedTimetable = true
                    if (ok && op.type in APPEARANCE_TYPES) touchedAppearance = true
                    if (ok && op.type in REMINDER_TYPES) touchedReminder = true
                    if (op.hasValidHlc) runCatching { clock.receive(op.hlc) }
                }
                saveState("applied:${file.name}", "1")
                handled++
            }
            db.execSQL("INSERT OR REPLACE INTO `sync_state` (`k`,`v`) VALUES ('applying','0')")
            // 与数据同事务持久化时钟：崩溃后不会出现「行已落库、HLC 却回退」
            saveState(SyncSchema.STATE_HLC, clock.last)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        // 上一轮因为父项没到而没应用成功的 op，这里再试一次
        var retriedReminder = false
        val retried = retryUnapplied { if (it.type in REMINDER_TYPES) retriedReminder = true }
        applied += retried
        if (touchedTimetable || retried > 0) {
            // F06：课表设置是同步实体，入站应用后必须刷新门面缓存并重排提醒/小组件，
            // 否则页面/提醒仍读旧值（双源）。
            runCatching { app.quipo.data.TimetablePrefs.onExternalChanged(context) }
        }
        if (touchedAppearance || retried > 0) {
            // F08：主题色门面刷新，页面 StateFlow / 小组件随后读到新值。
            runCatching { app.quipo.data.AppearancePrefs.onExternalChanged(context) }
        }
        // F09 A1：与 applyBundleDirect 同一口径，一次批次只对账一次（不在 op 循环/事务内）。
        if (touchedReminder || retriedReminder) {
            runCatching { app.quipo.notify.ReminderScheduler.reconcileAsync(context) }
        }
        // 走的是原生 SQL，Room 的观察者不会自动收到通知，这里主动催一次刷新
        if (applied > 0) {
            runCatching { AppDatabase.get(context).invalidationTracker.refreshVersionsAsync() }
            // 主屏幕小组件不订阅 Room Flow，入站应用完成后统一刷新一次
            WidgetUpdater.refreshAll(context)
        }
        return Inbound(received, applied, handled, rejected)
    }

    /**
     * 重试那些"存下了但没应用成功"的 op。
     *
     * P1-1 重试公平：按 `(hlc, origin)` keyset 分页 + 持久游标 `retry_cursor` 轮转。
     * 以前固定取 `unappliedOps(200)`：一旦队列前面堆了 200+ 条挂起 op（等父项/坏 op），
     * 后面的正常 op 永远轮不到。现在每轮最多重试 [RETRY_MAX_PAGES] 页、游标持久化，
     * 下一次同步从上次停下的位置继续（到队尾自然回到队头），任何 op 都不会饿死。
     * 抛异常的坏 op 由 [SqliteSyncStore.noteOpFailure] 计数，达到上限后被隔离出队列。
     */
    private fun retryUnapplied(onApplied: (SyncOp) -> Unit = {}): Int {
        var applied = 0
        var pages = 0
        var (cursorHlc, cursorOrigin) = loadRetryCursor()
        db.beginTransaction()
        try {
            db.execSQL("INSERT OR REPLACE INTO `sync_state` (`k`,`v`) VALUES ('applying','1')")
            while (pages < RETRY_MAX_PAGES) {
                var pending = store.unappliedOpsAfter(cursorHlc, cursorOrigin, RETRY_PAGE_SIZE)
                if (pending.isEmpty() && cursorHlc != null) {
                    // 到队尾：重置游标，下一轮从队头开始。本次调用已经处理过页面时先结束，
                    // 避免同一批挂起 op 在一次同步里被连续重试两遍。
                    cursorHlc = null
                    cursorOrigin = null
                    saveState(STATE_RETRY_CURSOR, "")
                    if (pages > 0) break
                    pending = store.unappliedOpsAfter(null, null, RETRY_PAGE_SIZE)
                }
                if (pending.isEmpty()) break
                pending.forEach { op ->
                    val ok = runCatching { ingestTracked(op, force = true) }
                        .onFailure { e ->
                            Log.e(TAG, "重试 op 失败 ${op.type}:${op.id}（${op.origin}@${op.hlc}）", e)
                            runCatching { store.noteOpFailure(op) }
                        }
                        .getOrDefault(false)
                    if (ok) {
                        applied++
                        runCatching { onApplied(op) }
                    }
                }
                pages++
                val last = pending.last()
                cursorHlc = last.hlc
                cursorOrigin = last.origin
                saveState(STATE_RETRY_CURSOR, encodeRetryCursor(last.hlc, last.origin))
                // 不满一页说明已经到队尾，下一轮从队头开始
                if (pending.size < RETRY_PAGE_SIZE) break
            }
            db.execSQL("INSERT OR REPLACE INTO `sync_state` (`k`,`v`) VALUES ('applying','0')")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return applied
    }

    private fun loadRetryCursor(): Pair<String?, String?> {
        val saved = state(STATE_RETRY_CURSOR) ?: return null to null
        if (saved.isBlank()) return null to null
        val sep = saved.lastIndexOf('|')
        if (sep <= 0) return null to null
        return saved.substring(0, sep) to saved.substring(sep + 1)
    }

    private fun encodeRetryCursor(hlc: String, origin: String): String = "$hlc|$origin"

    /**
     * 应用一条 op：决策交给 core 的 [SyncMerger]，落库交给 [SqliteSyncStore]。
     *
     * P0-1：应用成功后刷新 `sync_row_state`（task 的写端字段 diff 依赖它；删除则清掉）。
     * 注意这里只包「语义/应用层」失败——解析/完整性/版本错误的整包拒绝发生在 [Bundle.read]，
     * 由 [applyIncoming]/[applyBundleDirect] 在调用本函数之前处理。
     */
    private fun applyOp(op: SyncOp): Boolean = ingestTracked(op, force = false)

    private fun ingestTracked(op: SyncOp, force: Boolean): Boolean {
        val changed = merger.ingest(op, force = force)
        if (changed) onRowChanged(op)
        return changed
    }

    /** 行被某条 op 真正改动后同步写端快照：task 刷新行快照；删除清掉旧快照。 */
    private fun onRowChanged(op: SyncOp) {
        if (op.isDelete) {
            clearRowState(op.key)
        } else if (op.type in Merger.FIELD_LEVEL_TYPES) {
            syncRowStateFromDb(op.type, op.id)
        }
    }

    private val merger by lazy { SyncMerger(store) }

    // ---------------- 中继与清理（共享目录） ----------------

    /**
     * 收到并应用了新的远端 op 后，也往共享目录写一份全量中继包。
     *
     * 为什么需要：以前只有本机有新 op 时才写包，只收不发的节点（或只改过数据的节点）不会把
     * 收到的数据转给第三台设备，A→B→C 传不过去。全量包让任何节点都能中继。
     *
     * 为什么不会 ping-pong：`relay_pending` 只在真的应用了「新的」op（`applied > 0`）时置位；
     * 其他节点读到的中继包里的 op 都已应用过，`applied == 0`，不会再写中继包；写完即清标志。
     */
    private fun relayIfPending(dir: File) {
        if (state(STATE_RELAY_PENDING) != "1") return
        val relay = runCatching { writeBundleFile(dir) }.onFailure {
            Log.w(TAG, "写中继包失败，下轮重试", it)
        }.getOrNull()
        if (relay != null) {
            saveState(STATE_RELAY_PENDING, "0")
            Log.i(TAG, "已写中继包 ${relay.name}")
        } else if (opsByOrigin().isEmpty()) {
            saveState(STATE_RELAY_PENDING, "0")
        }
    }

    /**
     * 清理共享目录：只保留最近 [MAX_SHARE_BUNDLES] 个 `.zip` 包；同时清掉已不存在包的
     * `applied:*` 状态（否则 `sync_state` 会随历史包无限增长），以及写了一半的临时文件。
     *
     * 删旧包不会丢数据：每个包都是全量 op 日志，且任何节点收到新 op 都会写新的中继包；
     * PC 端每次同步都会重新导出全量包，也兼容目录里只保留最近若干包。
     */
    private fun pruneShareDir(dir: File) {
        val now = System.currentTimeMillis()
        dir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") && now - f.lastModified() > TMP_STALE_MS }
            ?.forEach { runCatching { it.delete() } }

        val bundles = dir.listFiles { f -> f.isFile && f.name.endsWith(".zip") } ?: return
        val sorted = bundles.sortedWith(
            compareByDescending<File> { it.lastModified() }.thenByDescending { it.name }
        )
        val keepNames = sorted.take(MAX_SHARE_BUNDLES).map { it.name }.toSet()
        sorted.drop(MAX_SHARE_BUNDLES).forEach { old ->
            runCatching { old.delete() }.onFailure { Log.w(TAG, "清理旧同步包失败 ${old.name}", it) }
        }

        val stale = ArrayList<String>()
        db.query("SELECT `k` FROM `sync_state` WHERE `k` LIKE 'applied:%'").use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0)
                if (key.removePrefix("applied:") !in keepNames) stale += key
            }
        }
        stale.forEach { db.execSQL("DELETE FROM `sync_state` WHERE `k` = ?", arrayOf(it)) }
    }

    // ---------------- 基线重发 ----------------

    /**
     * 第一次接同步时，把本机**所有现有数据**登记成 op。
     *
     * 为什么需要：v11 之前收到的 op 没有落进 `sync_op`，
     * 数据虽然在库里，但没法转发给别人。这里按当前状态重新生成一遍，
     * 保证"老数据也能同步出去"。只做一次。
     *
     * @return 本轮补发的 op 条数（> 0 时即使 outbox 为空也应写出 bundle）
     */
    private fun rebaselineIfNeeded(): Int {
        if (state("rebased") == "1") return 0
        var produced = 0
        var stampCounter = 0
        SyncSchema.TABLES.forEach { (table, entity) ->
            val rows = ArrayList<String>()
            val sql = when (entity) {
                "habit_log" -> "SELECT `habitUuid` || '@' || `epochDay` FROM `$table`"
                "task_occurrence" -> "SELECT `taskUuid` || '@' || `epochDay` FROM `$table`"
                else -> "SELECT `uuid` FROM `$table` WHERE `uuid` <> ''"
            }
            db.query(sql).use { c ->
                while (c.moveToNext()) rows += c.getString(0)
            }
            rows.forEach { key ->
                val snapshot = loadRowSnapshot(entity, key) ?: return@forEach
                /*
                 * 基线重发用**行自己的创建时间**当 HLC，而不是"现在"。
                 *
                 * 以前用 clock.next()：老设备第一次接同步时，几周前的「默认」清单颜色
                 * 会被重新盖上今天的时间戳，把另一台设备上用户刚改过的颜色顶掉。
                 * 用旧时间戳：对方有更新改动时按 HLC 正常胜出，本机独有的老数据照样能传过去。
                 */
                val createdAt = if (entity in BASELINE_ROW_HLC_TYPES) {
                    // F06：课表设置行没有 createdAt，基线物理时间用它自己的合法 hlc 物理时间
                    // （与 Desktop baselinePhysical 一致），不能落到 0 被当成"很久以前"。
                    store.rowHlc(entity, key)?.let { Hlc.parse(it)?.physical } ?: 0L
                } else {
                    (snapshot.data["createdAt"] as? Number)?.toLong()
                        // 贡献没有 createdAt：物理时间必须用 startedAt（epochDay 是「天」，数量级差很远）
                        ?: (snapshot.data["startedAt"] as? Number)?.toLong()
                        ?: (snapshot.data["epochDay"] as? Number)?.toLong()
                        ?: 0L
                }
                // 计数从 0x8000 起，超过 0xFFFF 时进位到物理毫秒，避免掩成 0000 让同批基线 HLC 倒退
                val seq = 0x8000L + stampCounter++
                val hlc = Hlc.format(
                    createdAt.coerceAtLeast(0L) + (seq ushr 16),
                    (seq and 0xFFFFL).toInt(),
                    deviceId
                )
                val op = buildUpsert(entity, key, snapshot, hlc)
                store.rememberOp(op, applied = true)
                logFile.appendText(op.toJson() + "\n")
                produced++
            }
        }
        saveState("rebased", "1")
        saveState(SyncSchema.STATE_HLC, clock.last)
        Log.i(TAG, "基线重发 $produced 条")
        return produced
    }

    // ---------------- 日快照：把历史 op 压实成当前状态 + 墓碑 ----------------

    /**
     * 每天首次启动检查历史 op：若历史明显多于「当前行 + 墓碑」，把 `sync_op` 重写为
     * 当前状态的快照（每行一条 upsert + 每墓碑一条 delete），协议/表结构不变。
     *
     * - 只改现有 `sync_op` 内容，`last_snapshot_day` 存在已有 `sync_state` 键值表；无 schema 变更。
     * - task（字段级合并）快照保留每个字段的 `fieldHlc`，外层 HLC 用新值避免与旧 op 去重键冲突；
     *   非字段级实体保留行当前 `hlc`/`origin`（整行 LWW 的获胜版本）；墓碑保留原 `hlc`/`origin`。
     * - `applied != 1` 的未应用/失败 op 原样保留（不能丢），`sync_pending` 挂起队列也不动；
     *   只有仍有 outbox 待发时跳过（避免删掉尚未落墓碑的本地删除）；
     * - 任何异常/冲突都不落盘（事务回滚），下个启动日再试。
     *
     * @return null 表示今天已经检查过；否则返回压缩前后的 op 数与跳过原因（测试/日志用）。
     */
    @Synchronized
    fun snapshotIfNeeded(todayEpochDay: Long = LocalDate.now().toEpochDay()): SnapshotResult? {
        val dayKey = todayEpochDay.toString()
        if (state(STATE_LAST_SNAPSHOT_DAY) == dayKey) return null
        backfillOpsFromLog()
        if (state("rebased") != "1") {
            Log.i(TAG, "日快照跳过：首次基线还没建立")
            return SnapshotResult(0, 0, "首次基线未建立")
        }
        runCatching { drainOutbox() }
            .onFailure { Log.w(TAG, "日快照前 drain outbox 失败，按原样检查", it) }

        var result: SnapshotResult = SnapshotResult(0, 0, "未执行")
        var commit = false
        var logLines: List<String>? = null
        db.beginTransaction()
        try {
            val before = countRows("sync_op")
            val blocker = when {
                countRows("sync_outbox") > 0 -> "仍有待发 outbox"
                else -> null
            }
            if (blocker != null) {
                result = SnapshotResult(before, before, blocker)
                commit = true // 只记录结果，不写任何数据
            } else if (before == 0) {
                saveState(STATE_LAST_SNAPSHOT_DAY, dayKey)
                result = SnapshotResult(0, 0)
                commit = true
            } else {
                val built = buildSnapshotOps()
                val preserved = loadUnappliedOpRows()
                val builtKeys = built?.map { it.origin + "|" + it.hlc }?.toSet().orEmpty()
                val collision = preserved.any { (it.origin + "|" + it.hlc) in builtKeys }
                if (built == null) {
                    // 畸形数据/键冲突：今天不再反复重试，保留原日志不动
                    saveState(STATE_LAST_SNAPSHOT_DAY, dayKey)
                    result = SnapshotResult(before, before, "快照数据异常，跳过")
                    commit = true
                } else if (collision) {
                    saveState(STATE_LAST_SNAPSHOT_DAY, dayKey)
                    result = SnapshotResult(before, before, "快照与未应用 op 身份冲突，跳过")
                    commit = true
                } else if (built.size + preserved.size >= before) {
                    // 历史本来就少，没有压缩收益
                    saveState(STATE_LAST_SNAPSHOT_DAY, dayKey)
                    result = SnapshotResult(before, before, "无压缩收益")
                    commit = true
                } else {
                    db.execSQL("DELETE FROM `sync_op`")
                    built.forEach { store.rememberOp(it, applied = true) }
                    preserved.forEach { row ->
                        db.execSQL(
                            "INSERT OR REPLACE INTO `sync_op` (`origin`,`hlc`,`json`,`receivedAt`,`applied`) " +
                                "VALUES (?,?,?,?,?)",
                            arrayOf(row.origin, row.hlc, row.json, row.receivedAt, row.applied)
                        )
                    }
                    saveState(STATE_LAST_SNAPSHOT_DAY, dayKey)
                    saveState(SyncSchema.STATE_HLC, clock.last)
                    logLines = built.map { it.toJson() } + preserved.map { it.json }
                    result = SnapshotResult(before, built.size + preserved.size)
                    commit = true
                }
            }
            if (commit) db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        logLines?.let { lines ->
            // 旧 JSONL 日志文件也压到同一份快照，避免磁盘里的历史继续无限增长；
            // 失败不影响已提交的 sync_op 快照（下个启动日会再对齐）。
            runCatching {
                logDir.mkdirs()
                val tmp = File(logDir, ".ops-$deviceId.jsonl.tmp")
                tmp.writeText(lines.joinToString("\n") + "\n")
                if (!tmp.renameTo(logFile)) {
                    logFile.writeText(tmp.readText())
                    tmp.delete()
                }
            }.onFailure { Log.w(TAG, "重写 op 日志文件失败（sync_op 快照已生效）", it) }
            Log.i(TAG, "日快照完成：${result.before} → ${result.after} 条 op")
        }
        return result
    }

    data class SnapshotResult(val before: Int, val after: Int, val skipped: String? = null)

    private data class PreservedOpRow(
        val origin: String,
        val hlc: String,
        val json: String,
        val receivedAt: Long,
        val applied: Long
    )

    /**
     * 未应用/失败隔离的 op，以及**已应用但我们不认识**的 op：快照不能丢，原样放回新 `sync_op`。
     *
     * 后者对齐 Desktop 的 `shouldPreserveOpRow`：旧端收到新实体（如 `pomodoro_contribution`）
     * 会「保存并转发、标 applied=1」；如果日快照只保留 `applied != 1`，这些行会被压缩掉，
     * 新端升级后就再也收不到（`tmp/F04-stats-sync-design.md` §4）。
     * 已知类型的 applied 行不需要保留：`buildSnapshotOps` 会按当前状态重建它们。
     */
    private fun loadUnappliedOpRows(): List<PreservedOpRow> {
        val rows = ArrayList<PreservedOpRow>()
        val knownTypes = SyncSchema.TABLES.values.toSet()
        db.query(
            "SELECT `origin`,`hlc`,`json`,`receivedAt`,`applied` FROM `sync_op`"
        ).use { c ->
            while (c.moveToNext()) {
                val applied = c.getLong(4)
                val json = c.getString(2)
                if (applied == 1L && !isUnknownOpType(json, knownTypes)) continue
                rows += PreservedOpRow(
                    origin = c.getString(0),
                    hlc = c.getString(1),
                    json = json,
                    receivedAt = c.getLong(3),
                    applied = applied
                )
            }
        }
        return rows
    }

    /**
     * op 的实体类型/协议版本/kind 是否超出本端认识的范围。
     * 解析失败按「不认识」处理（宁可保留也不丢）。
     */
    private fun isUnknownOpType(json: String, knownTypes: Set<String>): Boolean {
        val obj = runCatching { Json.parseObject(json) }.getOrNull() ?: return true
        val type = obj["type"] as? String ?: return true
        if (type !in knownTypes) return true
        val version = (obj["v"] as? Number)?.toInt()
        if (version != null && version > SyncOp.SUPPORTED_VERSION) return true
        val op = obj["op"] as? String ?: return true
        return op != SyncOp.OP_UPSERT && op != SyncOp.OP_DELETE
    }

    private fun countRows(table: String): Int = queryCount("SELECT COUNT(*) FROM `$table`")

    private fun queryCount(sql: String): Int =
        db.query(sql).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /**
     * 生成快照 op 列表；返回 null 表示数据异常（畸形 HLC/墓碑或快照键冲突），调用方不压缩。
     *
     * 同一设备每行一条 upsert + 每墓碑一条 delete；op 身份（origin, hlc）必须唯一，
     * 否则 `sync_op` 主键去重会悄悄丢一行。
     */
    private fun buildSnapshotOps(): List<SyncOp>? {
        val byIdentity = LinkedHashMap<String, SyncOp>()
        fun add(op: SyncOp): Boolean {
            val identity = op.origin + "|" + op.hlc
            if (byIdentity.containsKey(identity)) return false
            byIdentity[identity] = op
            return true
        }
        var baselineSeq = 0x8000L
        fun baselineHlc(snap: RowSnapshot): String {
            val createdAt = (snap.data["createdAt"] as? Number)?.toLong()
                // 同 rebaselineIfNeeded：贡献的物理时间是 startedAt，不能落到 epochDay
                ?: (snap.data["startedAt"] as? Number)?.toLong()
                ?: (snap.data["epochDay"] as? Number)?.toLong()
                ?: 0L
            val seq = baselineSeq++
            return Hlc.format(
                createdAt.coerceAtLeast(0L) + (seq ushr 16),
                (seq and 0xFFFFL).toInt(),
                deviceId
            )
        }

        for ((table, entity) in SyncSchema.TABLES) {
            val keys = ArrayList<String>()
            val sql = when (entity) {
                "habit_log" -> "SELECT `habitUuid` || '@' || `epochDay` FROM `$table`"
                "task_occurrence" -> "SELECT `taskUuid` || '@' || `epochDay` FROM `$table`"
                else -> "SELECT `uuid` FROM `$table` WHERE `uuid` <> ''"
            }
            db.query(sql).use { c ->
                while (c.moveToNext()) {
                    val key = c.getString(0)
                    if (!key.isNullOrEmpty()) keys += key
                }
            }
            keys.forEach { key ->
                val snap = loadRowSnapshot(entity, key) ?: return@forEach
                val op = if (entity == SyncSchema.FIELD_LEVEL_ENTITY) {
                    buildTaskSnapshotOp(key, snap, ::baselineHlc)
                } else {
                    val stamp = rowHlcAndOrigin(entity, key)
                    val hlc = stamp?.first?.takeIf { Hlc.isValid(it) } ?: baselineHlc(snap)
                    val origin = stamp?.second?.takeIf { it.isNotBlank() }
                        ?: hlc.substringAfterLast('-')
                    SyncOp(
                        op = SyncOp.OP_UPSERT,
                        type = entity,
                        id = key,
                        hlc = hlc,
                        origin = origin,
                        data = outgoingRowData(entity, snap.data)
                    )
                }
                if (!add(op)) return null
            }
        }

        // 墓碑：保留每行一条 delete（不能丢，否则离线设备会用旧 upsert 把已删行复活）
        db.query("SELECT `type`, `id`, `hlc`, `origin` FROM `sync_tombstone`").use { c ->
            while (c.moveToNext()) {
                val type = c.getString(0)
                val id = c.getString(1)
                val hlc = c.getString(2)
                val origin = c.getString(3)
                if (type.isNullOrBlank() || id.isNullOrBlank() || !Hlc.isValid(hlc)) return null
                val safeOrigin = origin?.takeIf { it.isNotBlank() } ?: hlc.substringAfterLast('-')
                val op = SyncOp(
                    op = SyncOp.OP_DELETE,
                    type = type,
                    id = id,
                    hlc = Hlc.normalize(hlc) ?: hlc,
                    origin = safeOrigin
                )
                if (!add(op)) return null
            }
        }
        return byIdentity.values.toList()
    }

    /**
     * task 快照：所有字段保留各自 `fieldHlc`（缺失戳的字段保守沿用行当前 HLC/基线 HLC，
     * 不用新 HLC 抢占对端的新修改）；外层 HLC 用当前时钟新值，避免与旧 op 的 (origin,hlc) 去重冲突。
     */
    private fun buildTaskSnapshotOp(
        key: String,
        snap: RowSnapshot,
        baselineHlc: (RowSnapshot) -> String
    ): SyncOp {
        val outerHlc = clock.next()
        val rowHlc = rowHlcAndOrigin("task", key)?.first?.takeIf { Hlc.isValid(it) }
        val fallback = rowHlc ?: baselineHlc(snap)
        val stamps = LinkedHashMap(snap.fieldHlc)
        snap.data.keys.forEach { field ->
            if (field !in stamps) stamps[field] = fallback
        }
        val payloadStamps = LinkedHashMap(stamps)
        payloadStamps["listId"]?.let { payloadStamps["listUuid"] = it }
        val payload = LinkedHashMap(snap.data)
        payload[Merger.FIELD_HLC] = payloadStamps
        (snap.data["listId"] as? Number)?.toLong()?.let { id ->
            listUuidById(id)?.let { payload["listUuid"] = it }
        }
        payload.remove("listId")
        return SyncOp(
            op = SyncOp.OP_UPSERT,
            type = SyncSchema.FIELD_LEVEL_ENTITY,
            id = key,
            hlc = outerHlc,
            origin = deviceId,
            data = payload
        )
    }

    /** 行自己的整行版本（hlc + origin）：非字段级实体快照保留它，LWW 语义不变。 */
    private fun rowHlcAndOrigin(entity: String, rowKey: String): Pair<String, String>? {
        val table = tableOf(entity) ?: return null
        val where = keyWhere(entity, rowKey) ?: return null
        db.query(
            "SELECT `hlc`, `origin` FROM `$table` WHERE ${where.first} LIMIT 1",
            where.second
        ).use { c ->
            if (!c.moveToFirst()) return null
            return c.getString(0) to c.getString(1)
        }
    }

    // ---------------- op 仓库（转发 + 去重） ----------------

    /**
     * v11 之前只有文件日志，没有 `sync_op` 表。
     * 升级后第一次同步时把历史补进仓库，否则老数据永远传不出去。
     */
    private fun backfillOpsFromLog() {
        if (state("log_backfilled") == "1") return
        if (!logFile.exists()) {
            saveState("log_backfilled", "1")
            return
        }
        var count = 0
        logFile.readLines().forEach { line ->
            if (line.isBlank()) return@forEach
            runCatching {
                // 历史 op 的结果已经在库里，标成已应用，避免重复处理
                store.rememberOp(SyncOp.fromJson(line), applied = true)
                count++
            }
        }
        saveState("log_backfilled", "1")
        Log.i(TAG, "从日志回填 $count 条历史 op")
    }

    private val store by lazy { SqliteSyncStore(db, SyncSchema.ENTITY_TO_TABLE) }

    /** 把仓库里所有来源的 op 按来源设备分组，用于打包给对端。 */
    private fun opsByOrigin(): Map<String, String> {
        val grouped = LinkedHashMap<String, MutableList<String>>()
        db.query("SELECT `origin`, `json` FROM `sync_op` ORDER BY `hlc`").use { c ->
            while (c.moveToNext()) {
                grouped.getOrPut(c.getString(0)) { ArrayList() } += c.getString(1)
            }
        }
        return grouped.mapValues { (_, lines) -> lines.joinToString("\n") + "\n" }
    }

    /** 每个来源设备的最大 HLC（写进 manifest.baseCursor；与 PC 的语义一致）。 */
    private fun maxHlcByOrigin(): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        db.query("SELECT `origin`, `hlc` FROM `sync_op`").use { c ->
            while (c.moveToNext()) {
                val origin = c.getString(0)
                val hlc = c.getString(1)
                if (!Hlc.isValid(hlc)) continue // 畸形 HLC 不作为水位
                map[origin] = Hlc.max(map[origin], hlc) ?: hlc
            }
        }
        return map
    }

    // ---------------- 线索工具 ----------------

    /** 实体 → 同步范围键（对应设置页的五个开关）。 */
    internal fun scopeKeyOf(entity: String): String = when (entity) {
        "task", "list", "subtask", "task_occurrence", "pomodoro_contribution" -> "tasks"
        "habit", "habit_log" -> "habits"
        "memo" -> "memos"
        "course", "timetable" -> "courses"
        "appearance" -> "settings"
        else -> "tasks"
    }

    /**
     * 该实体是否参与「本机产出」。
     *
     * 只影响 drain（要不要把本机的改动发出去），不影响 apply ——
     * 否则用户关掉"备忘录"期间收到的 memo 会被直接丢弃，再打开也补不回来。
     */
    private fun inScope(entity: String): Boolean =
        SyncPrefs.scope(context, scopeKeyOf(entity))

    /** 当前开启的同步范围覆盖哪些实体（`drainOutbox` / `pendingCount` 用）。 */
    private fun inScopeEntities(): List<String> =
        SyncSchema.TABLES.values.filter { inScope(it) }

    private fun tableOf(entity: String): String? =
        SyncSchema.TABLES.entries.firstOrNull { it.value == entity }?.key

    /** 每条 op 的定位条件。 */
    private fun keyWhere(entity: String, rowKey: String): Pair<String, Array<String>>? = when (entity) {
        "habit_log" -> {
            val parts = rowKey.split("@")
            if (parts.size != 2) null
            else "`habitUuid` = ? AND `epochDay` = ?" to arrayOf(parts[0], parts[1])
        }
        "task_occurrence" -> {
            val parts = rowKey.split("@")
            if (parts.size != 2) null
            else "`taskUuid` = ? AND `epochDay` = ?" to arrayOf(parts[0], parts[1])
        }
        else -> "`uuid` = ?" to arrayOf(rowKey)
    }

    // ---------------- 状态存取 ----------------

    private fun state(key: String): String? =
        db.query("SELECT `v` FROM `sync_state` WHERE `k` = ?", arrayOf(key)).use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    private fun saveState(key: String, value: String) {
        db.execSQL("INSERT OR REPLACE INTO `sync_state` (`k`,`v`) VALUES (?,?)", arrayOf(key, value))
    }

    private fun rowState(key: String): Map<String, Any?>? =
        db.query("SELECT `payload` FROM `sync_row_state` WHERE `k` = ?", arrayOf(key)).use {
            if (it.moveToFirst()) Json.parseObject(it.getString(0)) else null
        }

    private fun saveRowState(key: String, payload: Map<String, Any?>) {
        db.execSQL(
            "INSERT OR REPLACE INTO `sync_row_state` (`k`,`payload`) VALUES (?,?)",
            arrayOf(key, Json.write(payload))
        )
    }

    private fun clearRowState(key: String) {
        db.execSQL("DELETE FROM `sync_row_state` WHERE `k` = ?", arrayOf(key))
    }

    /**
     * 计算时钟种子：取「持久化的 last」与「各同步表 / sync_op / sync_tombstone 里最大 HLC」的最大值。
     *
     * 崩溃窗口兜底：事务提交后、saveState 前被杀，持久化的 last 会落后于库里已有 HLC；
     * 只用 persisted last 会让重启后的新 HLC 比已有数据小 → LWW 回退。这里取全库最大值兜底。
     */
    private fun clockSeed(): String? {
        var seed: String? = state(SyncSchema.STATE_HLC)?.takeIf { Hlc.isValid(it) }
        fun consider(candidate: String?) {
            if (candidate == null) return
            if (seed == null || Hlc.compare(candidate, seed!!) > 0) seed = candidate
        }
        SyncSchema.TABLES.keys.forEach { consider(maxValidHlc(it)) }
        listOf("sync_op", "sync_tombstone").forEach { consider(maxValidHlc(it)) }
        return seed
    }

    /** 某张同步表里合法的最大 HLC（跳过畸形值，避免字符串 MAX 被 "zzz" 之类带偏）。 */
    private fun maxValidHlc(table: String): String? {
        var best: String? = null
        db.query("SELECT `hlc` FROM `$table` WHERE `hlc` <> ''").use { c ->
            while (c.moveToNext()) {
                val hlc = c.getString(0)
                if (!Hlc.isValid(hlc)) continue
                if (best == null || Hlc.compare(hlc, best!!) > 0) best = hlc
            }
        }
        return best
    }

    companion object {
        private const val TAG = "SyncEngine"

        /** 日快照：上次压缩检查的本地 epoch day（存在已有 sync_state 表，不新增列/表）。 */
        const val STATE_LAST_SNAPSHOT_DAY = "last_snapshot_day"

        /** 共享目录里最多保留的 bundle 数（按修改时间保留最新）。 */
        const val MAX_SHARE_BUNDLES = 20

        /** 重试队列每页大小。 */
        const val RETRY_PAGE_SIZE = 100

        /** 入站应用后需要刷新课表门面/提醒的实体类型（F06）。 */
        val TIMETABLE_TYPES = setOf("timetable", "course")

        /** 入站应用后需要刷新主题色门面的实体类型（F08）。 */
        val APPEARANCE_TYPES = setOf("appearance")

        /**
         * 入站应用后需要重排提醒的实体类型（F09 A1）。
         *
         * 子任务不单独提醒、清单不改提醒字段；番茄统计贡献只是统计，不产生提醒，故不在此列。
         */
        val REMINDER_TYPES = setOf(
            "task", "task_occurrence", "habit", "habit_log", "memo", "course", "timetable"
        )

        /** 没有 createdAt、基线物理时间取行自身 HLC 的单例类型。 */
        private val BASELINE_ROW_HLC_TYPES = setOf("timetable", "appearance")

        /** `task_occurrence` 允许上线的 6 个业务字段（ToA §2.2）；本地 `id/taskId` 永不出站。 */
        val OCCURRENCE_WIRE_FIELDS = listOf(
            "taskUuid", "epochDay", "scheduledAt", "status", "doneAt", "skippedAt"
        )

        /** 每轮同步最多重试几页（持久游标保证下一轮接着往后走）。 */
        const val RETRY_MAX_PAGES = 2

        /** 写了一半的临时包超过这个时间就清理。 */
        private const val TMP_STALE_MS = 10 * 60 * 1000L

        /** `sync_state` 键：重试游标（`hlc|origin`）。 */
        const val STATE_RETRY_CURSOR = "retry_cursor"

        /** `sync_state` 键：有已应用但还没写出中继包的新远端 op。 */
        const val STATE_RELAY_PENDING = "relay_pending"

        @Volatile
        private var shared: SyncEngine? = null

        /** 进程内单例：@Synchronized 只锁实例，多实例会并发 drain 写乱日志。 */
        fun of(context: Context): SyncEngine =
            shared ?: synchronized(this) {
                shared ?: SyncEngine(context.applicationContext).also { shared = it }
            }

        fun shareDir(context: Context): File {
            val custom = SyncPrefs.sharePath(context)
            return if (custom.isBlank()) {
                File(context.getExternalFilesDir(null) ?: context.filesDir, "syncshare")
            } else {
                File(custom)
            }
        }
    }
}
