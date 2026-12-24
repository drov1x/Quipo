package app.quipo.mcp.tools

import app.quipo.core.Merger
import app.quipo.core.RepeatRule
import app.quipo.core.occurrenceTaskUuid
import app.quipo.core.repeatMode
import app.quipo.mcp.data.McpDataPort
import app.quipo.mcp.protocol.ToolContext
import app.quipo.mcp.protocol.ToolOrigin
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

// ---------------------------------------------------------------------------
// 统一删除队列：任意类型先入队，delete_finish 才发起一次混合确认并逐项删除。
//
// 本文件不依赖 Store / HTTP / 桌面 UI：readPort 只读，deletePort 是唯一实际删除入口，
// confirm 由桌面端实现（阻塞直到用户决定或超时）。这样 :mcp 内的队列/工具/协调器可独立测试。
// ---------------------------------------------------------------------------

/** 统一删除队列支持的类型；[wire] 是对外输出/审计用的稳定值。 */
enum class DeleteKind(val wire: String, val entityType: String?, val label: String) {
    TASK("task", "task", "任务"),
    LIST("list", "list", "清单"),
    MEMO("memo", "memo", "备忘"),
    HABIT("habit", "habit", "习惯"),
    COURSE("course", "course", "课程"),
    TIMETABLE_ARCHIVE("timetable_archive", null, "历史课表");

    companion object {
        fun fromWire(value: String?): DeleteKind? = entries.firstOrNull { it.wire == value }
    }
}

/** 桌面确认框的用户决定；由桌面实现返回。 */
enum class DeleteDecision { APPROVED, DENIED, TIMEOUT, CANCELLED }

/** 传给桌面确认框的单个待删除项（展示用，已按当前数据刷新）。 */
data class DeleteConfirmItem(
    val kind: DeleteKind,
    val id: String,
    val title: String,
    /** 一行副标题：任务=清单/到期，清单=空清单或任务数，备忘=预览，课程=星期/节次，归档=课程数。 */
    val subtitle: String?,
    val exists: Boolean,
    /** 不存在时的原因：`not_found` 或 `already_deleted`；存在时为 null。 */
    val missingReason: String? = null,
    /** 清单当前引用任务数（其它类型为 null）；确认期间变非空时 >0，该项不会删除。 */
    val taskCount: Int? = null,
    /** 入队时的来源（AI 页 / 外部 MCP）；finish 按它复验当前权限。 */
    val origin: ToolOrigin,
    /** 入队时的客户端名快照（展示用）。 */
    val clientName: String? = null,
    val requestId: String? = null,
    /** 任务是重复系列或有 occurrence 历史：确认框要提示“全部重复记录一并删除”。 */
    val repeatHistory: Boolean = false,
    /** 任务含有的子任务数（其它类型/无子任务为 0）：确认框提示会一并处理。 */
    val subtaskCount: Int = 0
)

/** 一次 finish 对应一个确认请求；桌面端据此弹窗并把决定返回给 coordinator。 */
data class DeleteConfirmRequest(
    val batchId: String,
    val items: List<DeleteConfirmItem>,
    val requestedAt: Long,
    val expiresAt: Long,
    val mode: String? = null
)

/** 确认结果（保留给桌面控制器返回更丰富的结果；当前 coordinator 只消费 [decision]）。 */
data class DeleteConfirmOutcome(
    val decision: DeleteDecision,
    val message: String? = null
)

/** 实际删除端口，由桌面主进程实现；这是 coordinator 唯一会触发删除的入口。 */
interface McpDeletePort {
    fun delete(kind: DeleteKind, id: String): DeleteItemOutcome
}

/** 删除端口的逐项结果；[result] 取 [DeleteItemOutcome.RESULT_DELETED] 等常量。 */
data class DeleteItemOutcome(
    val result: String,
    val errorCode: String? = null
) {
    companion object {
        const val RESULT_DELETED = "deleted"
        const val RESULT_NOT_FOUND = "not_found"
        const val RESULT_ALREADY_DELETED = "already_deleted"
        const val RESULT_NOT_DELETED = "not_deleted"
        const val RESULT_FAILED = "failed"
    }
}

/** stage 的逐项结果。 */
data class StageDeleteItem(
    val kind: DeleteKind,
    val id: String,
    val title: String?,
    /** queued | already_staged | already_deleted | not_found | list_not_empty | queue_full */
    val status: String,
    val errorCode: String? = null,
    /** 可读的失败原因（与 [message] 互补，二者可能其一为 null）。 */
    val reason: String? = null,
    val message: String? = null
)

/** 入队工具的完整返回。 */
data class StageDeleteResult(
    val queuedCount: Int,
    val pendingCount: Int,
    val requiresFinish: Boolean,
    val expiredCount: Int,
    val items: List<StageDeleteItem>,
    val message: String
)

/** finish 的逐项结果。 */
data class FinishDeleteItem(
    val kind: DeleteKind,
    val id: String,
    val title: String,
    /** deleted | not_deleted | not_found | already_deleted | failed */
    val result: String,
    val errorCode: String? = null,
    val reason: String? = null
)

/** finish 的计数汇总（与 items.result 一一对应）。 */
data class FinishDeleteCounts(
    val total: Int = 0,
    val deleted: Int = 0,
    val notDeleted: Int = 0,
    val notFound: Int = 0,
    val alreadyDeleted: Int = 0,
    val failed: Int = 0,
    val task: Int = 0,
    val list: Int = 0,
    val memo: Int = 0,
    val habit: Int = 0,
    val course: Int = 0,
    val timetableArchive: Int = 0
)

/** delete_finish 的完整返回。 */
data class FinishDeleteResult(
    /** noop | approved | denied | timeout | cancelled */
    val status: String,
    val confirmed: Boolean,
    val batchId: String?,
    val deletedCount: Int,
    val pendingCount: Int,
    val expiredCount: Int,
    val counts: FinishDeleteCounts,
    val items: List<FinishDeleteItem>,
    val message: String
)

/**
 * 统一删除队列与确认协调器。
 *
 * - [stage]：只入队，不删除、不写库、不写墓碑；空清单在这里第一次校验。
 * - [finish]：取快照 → 刷新展示信息 → 调 [confirm]（不持锁）→ 逐项复验权限/空清单 → 删除。
 * - [cancelAll]：清空队列并递增 generation，使在途 finish 在确认返回后不再删除。
 *
 * [confirm] 由桌面端实现：阻塞直到用户决定；90 s 超时返回 [DeleteDecision.TIMEOUT]，
 * 窗口关闭/禁用/权限变化返回 [DeleteDecision.CANCELLED]。coordinator 相信该返回值。
 *
 * [isAllowed] 按**每个队列项的入队来源**判断当前权限（外部 MCP 与 AI 页权限互相独立）；
 * finish 开始与每一项删除前都会复验。[permissionMode] 只用于确认请求里的权限快照。
 */
class McpDeleteCoordinator(
    private val readPort: McpDataPort,
    private val deletePort: McpDeletePort,
    private val confirm: (DeleteConfirmRequest) -> DeleteDecision,
    private val isAllowed: (ToolOrigin) -> Boolean = { true },
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val maxPending: Int = MAX_PENDING_DEFAULT,
    private val maxBatch: Int = MAX_BATCH_DEFAULT,
    private val ttlMs: Long = TTL_MS_DEFAULT,
    private val confirmTimeoutMs: Long = CONFIRM_TIMEOUT_MS_DEFAULT,
    private val permissionMode: (ToolContext) -> String? = { null }
) {

    init {
        require(maxPending > 0) { "maxPending must be positive" }
        require(maxBatch > 0) { "maxBatch must be positive" }
        require(ttlMs > 0) { "ttlMs must be positive" }
        require(confirmTimeoutMs > 0) { "confirmTimeoutMs must be positive" }
    }

    private data class QueueKey(val kind: DeleteKind, val id: String)

    private data class PendingDelete(
        val kind: DeleteKind,
        val id: String,
        val title: String,
        val subtitle: String?,
        val stagedAt: Long,
        val requestId: String?,
        val clientName: String?,
        val origin: ToolOrigin,
        val permission: String?
    ) {
        val key: QueueKey get() = QueueKey(kind, id)
    }

    private data class Claim(
        val batchId: String,
        val batch: List<PendingDelete>,
        val generation: Long,
        val expiredCount: Int
    )

    private data class Target(
        val id: String,
        val exists: Boolean,
        val title: String? = null,
        val subtitle: String? = null,
        val missingReason: String? = null,
        val listTaskCount: Int? = null,
        /** 存在但当前不能删的原因（目前只有清单非空）。 */
        val blockedReason: String? = null,
        /** 任务是否为重复系列/有 occurrence 历史（删除确认文案用）。 */
        val repeatHistory: Boolean = false,
        /** 任务含有的子任务数（无则 0）。 */
        val subtaskCount: Int = 0
    )

    /** 保护队列/批次/generation；临界区内只做短查询，绝不调用 confirm。 */
    private val lock = Any()

    /** 串行化 finish（同一时间只有一个确认在途；后到者等前一个完成再处理剩余队列）。 */
    private val finishMonitor = Any()

    private val queue = LinkedHashMap<QueueKey, PendingDelete>()
    private val inFlightKeys = LinkedHashSet<QueueKey>()
    private var generation: Long = 0L
    private var lastCancelReason: String? = null

    // -----------------------------------------------------------------------
    // 公共 API
    // -----------------------------------------------------------------------

    /**
     * 入队（不删除）。ids 由工具校验过（≤ [maxBatch]）；这里再按顺序去重并忽略空白。
     *
     * @throws IllegalArgumentException 去重后仍超过 [maxBatch]。
     */
    fun stage(kind: DeleteKind, ids: List<String>, ctx: ToolContext): StageDeleteResult {
        val normalized = LinkedHashSet<String>()
        ids.forEach { raw -> raw.trim().takeIf { it.isNotEmpty() }?.let { normalized += it } }
        require(normalized.size <= maxBatch) { "单次最多入队 $maxBatch 项" }

        val now = nowProvider()
        synchronized(lock) {
            val expired = purgeExpiredLocked(now)
            val items = ArrayList<StageDeleteItem>(normalized.size)
            var queued = 0

            for (rawId in normalized) {
                val target = resolveTarget(kind, rawId, ctx.zone)
                val key = QueueKey(kind, target.id)
                if (queue.containsKey(key) || key in inFlightKeys) {
                    items += StageDeleteItem(
                        kind = kind,
                        id = target.id,
                        title = queue[key]?.title ?: target.title,
                        status = "already_staged",
                        message = "已在待删队列或正在确认"
                    )
                    continue
                }
                when {
                    target.blockedReason != null -> items += StageDeleteItem(
                        kind = kind,
                        id = target.id,
                        title = target.title,
                        status = "list_not_empty",
                        errorCode = target.blockedReason,
                        reason = "清单下仍有 ${target.listTaskCount ?: 0} 个任务（含已完成）",
                        message = "清单下仍有 ${target.listTaskCount ?: 0} 个任务（含已完成）；" +
                            "请先用 tasks_move_to_list 移走或删除任务，再删除清单"
                    )

                    target.exists -> {
                        if (queue.size >= maxPending) {
                            items += StageDeleteItem(
                                kind = kind,
                                id = target.id,
                                title = target.title,
                                status = "queue_full",
                                errorCode = "CONFIRM_QUEUE_FULL",
                                reason = "待删队列已满（$maxPending 项）",
                                message = "待删队列已满（$maxPending 项），请先 delete_finish 或稍后再试"
                            )
                        } else {
                            queue[key] = PendingDelete(
                                kind = kind,
                                id = target.id,
                                title = target.title ?: kind.label,
                                subtitle = target.subtitle,
                                stagedAt = now,
                                requestId = ctx.requestId,
                                clientName = ctx.clientName,
                                origin = ctx.origin,
                                permission = permissionMode(ctx)
                            )
                            queued++
                            items += StageDeleteItem(
                                kind = kind,
                                id = target.id,
                                title = target.title,
                                status = "queued"
                            )
                        }
                    }

                    target.missingReason == "already_deleted" -> items += StageDeleteItem(
                        kind = kind,
                        id = target.id,
                        title = null,
                        status = "already_deleted",
                        errorCode = "ALREADY_DELETED",
                        reason = "已删除"
                    )

                    else -> items += StageDeleteItem(
                        kind = kind,
                        id = target.id,
                        title = null,
                        status = "not_found",
                        errorCode = "NOT_FOUND",
                        reason = "不存在"
                    )
                }
            }

            return StageDeleteResult(
                queuedCount = queued,
                pendingCount = queue.size,
                requiresFinish = true,
                expiredCount = expired,
                items = items,
                message = STAGE_MESSAGE
            )
        }
    }

    /**
     * 对当前队列发起一次确认并执行。
     *
     * 等待确认期间不持 [lock]；新 stage 的项进入下一批。拒绝/超时/取消/权限失效都不删除。
     */
    fun finish(ctx: ToolContext): FinishDeleteResult {
        synchronized(finishMonitor) {
            val now = nowProvider()
            var expired = 0
            val claim: Claim? = synchronized(lock) {
                expired = purgeExpiredLocked(now)
                if (queue.isEmpty()) {
                    null
                } else {
                    val batch = queue.values.toList()
                    queue.clear()
                    inFlightKeys.clear()
                    inFlightKeys.addAll(batch.map { it.key })
                    Claim(
                        batchId = UUID.randomUUID().toString(),
                        batch = batch,
                        generation = generation,
                        expiredCount = expired
                    )
                }
            }

            if (claim == null) {
                return FinishDeleteResult(
                    status = "noop",
                    confirmed = false,
                    batchId = null,
                    deletedCount = 0,
                    pendingCount = 0,
                    expiredCount = expired,
                    counts = FinishDeleteCounts(),
                    items = emptyList(),
                    message = FINISH_NOOP_MESSAGE
                )
            }

            val claimedKeys = claim.batch.map { it.key }.toSet()
            return try {
                runBatch(claim, ctx)
            } finally {
                synchronized(lock) { inFlightKeys.removeAll(claimedKeys) }
            }
        }
    }

    fun pendingCount(): Int = synchronized(lock) { queue.size }

    /** 清空待删队列并让在途 finish 作废（不删除）。返回从队列中清理的数量。 */
    fun cancelAll(reason: String = "cancelled"): Int = synchronized(lock) {
        val cleared = queue.size
        queue.clear()
        lastCancelReason = reason
        generation++
        cleared
    }

    // -----------------------------------------------------------------------
    // finish 内部
    // -----------------------------------------------------------------------

    private fun runBatch(claim: Claim, ctx: ToolContext): FinishDeleteResult {
        val requestedAt = nowProvider()
        val confirmItems = claim.batch.map { refreshItem(it, ctx) }
        val request = DeleteConfirmRequest(
            batchId = claim.batchId,
            items = confirmItems,
            requestedAt = requestedAt,
            expiresAt = requestedAt + confirmTimeoutMs,
            mode = permissionMode(ctx)
        )

        val decision = try {
            confirm(request)
        } catch (_: Exception) {
            // 桌面确认回调异常时 fail closed：当作取消，绝不删除。
            DeleteDecision.CANCELLED
        }

        if (decision != DeleteDecision.APPROVED) {
            val (status, code) = when (decision) {
                DeleteDecision.DENIED -> "denied" to "CONFIRM_DENIED"
                DeleteDecision.TIMEOUT -> "timeout" to "CONFIRM_TIMEOUT"
                else -> "cancelled" to "CANCELLED"
            }
            val items = confirmItems.map { notDeletedItem(it, code) }
            return FinishDeleteResult(
                status = status,
                confirmed = false,
                batchId = claim.batchId,
                deletedCount = 0,
                pendingCount = pendingCount(),
                expiredCount = claim.expiredCount,
                counts = countsOf(items),
                items = items,
                message = when (decision) {
                    DeleteDecision.DENIED -> FINISH_DENIED_MESSAGE
                    DeleteDecision.TIMEOUT -> FINISH_TIMEOUT_MESSAGE
                    else -> FINISH_CANCELLED_MESSAGE
                }
            )
        }

        val items = ArrayList<FinishDeleteItem>(confirmItems.size)
        var abortedCode: String? = null

        for (item in confirmItems) {
            val cancelCode = when {
                generationChanged(claim.generation) -> "CANCELLED"
                !isAllowed(item.origin) -> "PERMISSION_DENIED"
                else -> null
            }
            if (cancelCode != null) {
                abortedCode = cancelCode
                items += notDeletedItem(item, cancelCode)
                continue
            }

            if (!item.exists) {
                val code = if (item.missingReason == "already_deleted") "ALREADY_DELETED" else "NOT_FOUND"
                items += FinishDeleteItem(
                    kind = item.kind,
                    id = item.id,
                    title = item.title,
                    result = item.missingReason ?: "not_found",
                    errorCode = code,
                    reason = if (code == "ALREADY_DELETED") "已删除" else "不存在"
                )
                continue
            }

            // 清单：确认期间可能又出现任务。第二次校验；非空只影响该项。
            if (item.kind == DeleteKind.LIST) {
                val taskCount = listTaskCount(item.id)
                if (taskCount > 0) {
                    items += FinishDeleteItem(
                        kind = item.kind,
                        id = item.id,
                        title = item.title,
                        result = "not_deleted",
                        errorCode = "LIST_NOT_EMPTY",
                        reason = "清单下仍有 $taskCount 个任务（含已完成）"
                    )
                    continue
                }
            }

            val outcome = try {
                deletePort.delete(item.kind, item.id)
            } catch (_: Exception) {
                null
            }

            when (outcome?.result) {
                DeleteItemOutcome.RESULT_DELETED -> items += FinishDeleteItem(
                    kind = item.kind,
                    id = item.id,
                    title = item.title,
                    result = "deleted"
                )

                DeleteItemOutcome.RESULT_NOT_FOUND -> items += FinishDeleteItem(
                    kind = item.kind,
                    id = item.id,
                    title = item.title,
                    result = "not_found",
                    errorCode = "NOT_FOUND",
                    reason = "不存在"
                )

                DeleteItemOutcome.RESULT_ALREADY_DELETED -> items += FinishDeleteItem(
                    kind = item.kind,
                    id = item.id,
                    title = item.title,
                    result = "already_deleted",
                    errorCode = "ALREADY_DELETED",
                    reason = "已删除"
                )

                DeleteItemOutcome.RESULT_NOT_DELETED -> items += FinishDeleteItem(
                    kind = item.kind,
                    id = item.id,
                    title = item.title,
                    result = "not_deleted",
                    errorCode = outcome.errorCode ?: "NOT_DELETED",
                    reason = "未能删除"
                )

                else -> items += FinishDeleteItem(
                    kind = item.kind,
                    id = item.id,
                    title = item.title,
                    result = "failed",
                    errorCode = outcome?.errorCode ?: "INTERNAL",
                    reason = "执行失败"
                )
            }
        }

        val counts = countsOf(items)
        return FinishDeleteResult(
            status = "approved",
            // 批准后若因权限失效/队列清空而中止，canonical 要求 confirmed=false。
            confirmed = abortedCode == null,
            batchId = claim.batchId,
            deletedCount = counts.deleted,
            pendingCount = pendingCount(),
            expiredCount = claim.expiredCount,
            counts = counts,
            items = items,
            message = if (abortedCode == null) FINISH_APPROVED_MESSAGE else abortMessage(abortedCode)
        )
    }

    /** 用当前 readPort 刷新展示信息；缺失项保留入队时的标题快照并标记原因。 */
    private fun refreshItem(pending: PendingDelete, ctx: ToolContext): DeleteConfirmItem {
        val target = resolveTarget(pending.kind, pending.id, ctx.zone)
        return DeleteConfirmItem(
            kind = pending.kind,
            id = target.id,
            title = target.title ?: pending.title,
            subtitle = target.subtitle ?: pending.subtitle,
            exists = target.exists,
            missingReason = target.missingReason,
            taskCount = target.listTaskCount,
            origin = pending.origin,
            clientName = pending.clientName,
            requestId = pending.requestId,
            repeatHistory = target.repeatHistory,
            subtaskCount = target.subtaskCount
        )
    }

    /**
     * 解析删除目标：canonical id、存在/墓碑、展示信息；清单额外统计引用任务数。
     * 历史课表是本地表，没有墓碑，找不到就是 not_found。
     */
    private fun resolveTarget(kind: DeleteKind, rawId: String, zone: ZoneId): Target {
        if (kind == DeleteKind.TIMETABLE_ARCHIVE) {
            val id = rawId.trim()
            val record = readPort.timetableArchives().firstOrNull { it.id.toString() == id }
                ?: return Target(id = id, exists = false, missingReason = "not_found")
            return Target(
                id = record.id.toString(),
                exists = true,
                title = record.name.ifBlank { "历史课表" },
                subtitle = "${record.courseCount} 门课"
            )
        }

        val type = kind.entityType ?: return Target(id = rawId, exists = false, missingReason = "not_found")
        val entity = readPort.entity(type, rawId)
        if (entity == null) {
            val tombstone = readPort.tombstone(type, rawId)
            return Target(
                id = tombstone?.id ?: rawId,
                exists = false,
                missingReason = if (tombstone != null) "already_deleted" else "not_found"
            )
        }
        val id = entity.id
        if (kind == DeleteKind.LIST) {
            val taskCount = listTaskCount(id)
            return Target(
                id = id,
                exists = true,
                title = entity.stringField("name", "清单").ifBlank { "清单" },
                subtitle = if (taskCount == 0) "空清单" else "仍有 $taskCount 个任务",
                listTaskCount = taskCount,
                blockedReason = if (taskCount > 0) "LIST_NOT_EMPTY" else null
            )
        }
        return Target(
            id = id,
            exists = true,
            title = titleOf(kind, entity),
            subtitle = subtitleOf(kind, entity, zone),
            repeatHistory = kind == DeleteKind.TASK && (
                entity.repeatMode() != RepeatRule.MODE_NONE ||
                    readPort.allOccurrences().any { it.occurrenceTaskUuid() == entity.id }
                ),
            subtaskCount = if (kind == DeleteKind.TASK) readPort.subtasksOf(entity.id).size else 0
        )
    }

    private fun titleOf(kind: DeleteKind, entity: Merger.Entity): String = when (kind) {
        DeleteKind.TASK -> entity.stringField("title", "任务").ifBlank { "任务" }
        DeleteKind.LIST -> entity.stringField("name", "清单").ifBlank { "清单" }
        DeleteKind.MEMO -> {
            val (preview, _) = previewText(entity.stringField("text"), 40)
            preview.ifBlank { "备忘" }
        }

        DeleteKind.HABIT -> entity.stringField("name", "习惯").ifBlank { "习惯" }
        DeleteKind.COURSE -> entity.stringField("name", "课程").ifBlank { "课程" }
        DeleteKind.TIMETABLE_ARCHIVE -> "历史课表"
    }

    private fun subtitleOf(kind: DeleteKind, entity: Merger.Entity, zone: ZoneId): String? = when (kind) {
        DeleteKind.TASK -> {
            val listName = entity.stringField("listName", "收件箱").ifBlank { "收件箱" }
            val dueAt = (entity.data["dueAt"] as? Number)?.toLong()
            val due = dueAt?.let {
                Instant.ofEpochMilli(it).atZone(zone).toLocalDate().toString()
            }
            if (due == null) listName else "$listName · 到期 $due"
        }

        DeleteKind.LIST -> "空清单"
        DeleteKind.MEMO -> {
            val (preview, _) = previewText(entity.stringField("text"), 60)
            preview.ifBlank { null }
        }

        DeleteKind.HABIT -> if (entity.boolField("archived")) "已归档" else null
        DeleteKind.COURSE -> {
            val weekday = WEEKDAY_NAMES[((entity.intField("weekday", 1)) - 1).coerceIn(0, 6)]
            val start = entity.intField("startPeriod", 1)
            val end = entity.intField("endPeriod", start)
            val periods = if (start == end) "第${start}节" else "第${start}-${end}节"
            "$weekday $periods"
        }

        DeleteKind.TIMETABLE_ARCHIVE -> null
    }

    /** 清单下所有未删除任务数（含已完成）；listUuid/listId 两种别名都算。 */
    private fun listTaskCount(listId: String): Int =
        readPort.tasks().count { task ->
            task.data["listUuid"]?.toString() == listId || task.data["listId"]?.toString() == listId
        }

    private fun notDeletedItem(item: DeleteConfirmItem, errorCode: String): FinishDeleteItem =
        FinishDeleteItem(
            kind = item.kind,
            id = item.id,
            title = item.title,
            result = "not_deleted",
            errorCode = errorCode,
            reason = when (errorCode) {
                "LIST_NOT_EMPTY" -> "清单非空"
                "PERMISSION_DENIED" -> "权限已失效"
                "CANCELLED" -> "已取消"
                "CONFIRM_DENIED" -> "用户拒绝确认"
                "CONFIRM_TIMEOUT" -> "等待确认超时"
                else -> null
            }
        )

    private fun countsOf(items: List<FinishDeleteItem>): FinishDeleteCounts = FinishDeleteCounts(
        total = items.size,
        deleted = items.count { it.result == "deleted" },
        notDeleted = items.count { it.result == "not_deleted" },
        notFound = items.count { it.result == "not_found" },
        alreadyDeleted = items.count { it.result == "already_deleted" },
        failed = items.count { it.result == "failed" },
        task = items.count { it.kind == DeleteKind.TASK },
        list = items.count { it.kind == DeleteKind.LIST },
        memo = items.count { it.kind == DeleteKind.MEMO },
        habit = items.count { it.kind == DeleteKind.HABIT },
        course = items.count { it.kind == DeleteKind.COURSE },
        timetableArchive = items.count { it.kind == DeleteKind.TIMETABLE_ARCHIVE }
    )

    private fun generationChanged(claimed: Long): Boolean = synchronized(lock) { generation != claimed }

    /** 清理 TTL 过期的待删项；返回清理数量。调用方必须持有 [lock]。 */
    private fun purgeExpiredLocked(now: Long): Int {
        if (queue.isEmpty()) return 0
        val iterator = queue.entries.iterator()
        var removed = 0
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.stagedAt > ttlMs) {
                iterator.remove()
                removed++
            }
        }
        return removed
    }

    // 供测试/桌面日志读取（不参与授权）。
    internal fun lastCancelReason(): String? = synchronized(lock) { lastCancelReason }

    companion object {
        const val DELETE_FINISH_TOOL_NAME = "delete_finish"
        const val MAX_PENDING_DEFAULT = 60
        const val MAX_BATCH_DEFAULT = 60
        const val TTL_MS_DEFAULT = 10 * 60_000L
        const val CONFIRM_TIMEOUT_MS_DEFAULT = 90_000L

        const val STAGE_MESSAGE = "尚未删除，请调用 delete_finish 等待用户确认。"
        const val FINISH_NOOP_MESSAGE = "没有待删除项，无需确认。"
        const val FINISH_APPROVED_MESSAGE = "用户已确认；已逐项执行删除（每项结果见 items）。"
        const val FINISH_DENIED_MESSAGE = "用户拒绝了删除确认，本批一项都未删除。"
        const val FINISH_TIMEOUT_MESSAGE = "等待用户确认超时，本批一项都未删除。"
        const val FINISH_CANCELLED_MESSAGE = "确认已取消或权限失效，本批一项都未删除。"

        private val WEEKDAY_NAMES = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

        private fun abortMessage(code: String): String = when (code) {
            "CANCELLED" -> "用户已取消或队列已被清空；未处理的项未删除，已删除的项保留结果。"
            else -> "权限在确认后失效；未处理的项未删除，已删除的项保留结果。"
        }
    }
}
