package app.quipo.ai.tools

import app.quipo.ai.data.AiDataPort
import app.quipo.ai.data.AiEntity
import app.quipo.ai.data.boolField
import app.quipo.ai.data.dueAt
import app.quipo.ai.data.intField
import app.quipo.ai.data.stringField
import app.quipo.ai.tool.AiToolContext
import app.quipo.ai.tool.AiToolOrigin
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

// ---------------------------------------------------------------------------
// 统一删除队列：6 种实体共用同一个待删队列、同一个 delete_finish、同一次混合确认。
//
// 本文件不依赖 Store / HTTP / Compose：readPort 只读，deletePort 是唯一实际删除入口，
// confirm 由界面端实现（阻塞直到用户决定或超时）。这样队列/工具/协调器可独立测试。
// ---------------------------------------------------------------------------

/** 统一删除队列支持的实体类型（可扩展）。 */
enum class DeleteKind { TASK, LIST, MEMO, HABIT, COURSE, TIMETABLE_ARCHIVE }

internal fun entityTypeOf(kind: DeleteKind): String = when (kind) {
    DeleteKind.TASK -> "task"
    DeleteKind.LIST -> "list"
    DeleteKind.MEMO -> "memo"
    DeleteKind.HABIT -> "habit"
    DeleteKind.COURSE -> "course"
    DeleteKind.TIMETABLE_ARCHIVE -> "timetable_archive"
}

/** 确认框的用户决定；由界面端实现返回。 */
enum class DeleteDecision { APPROVED, DENIED, TIMEOUT, CANCELLED }

/**
 * 传给确认框的单个待删除项（展示用，已按当前数据刷新）。
 *
 * [kind]/[subtitle] 是统一队列新增字段，带默认值以兼容旧调用方；
 * TASK 仍用 listName/dueAt/subtaskCount，其它类型由核心层填 [subtitle]。
 */
data class DeleteConfirmItem(
    val id: String,
    val title: String,
    val listName: String?,
    val dueAt: Long?,
    val dueAtIso: String?,
    val subtaskCount: Int,
    val exists: Boolean,
    /** 不存在时的原因：`not_found` 或 `already_deleted`；存在时为 null。 */
    val missingReason: String? = null,
    val clientName: String? = null,
    val requestId: String? = null,
    val kind: DeleteKind = DeleteKind.TASK,
    val subtitle: String? = null
)

/** 一次 delete_finish 对应一个确认请求；界面端据此弹窗并把决定返回给 coordinator。 */
data class DeleteConfirmRequest(
    val batchId: String,
    val items: List<DeleteConfirmItem>,
    val requestedAt: Long,
    val expiresAt: Long,
    val mode: String? = null
)

/**
 * 「开始新课表」的独立确认请求（与删除确认互不覆盖）。
 *
 * 批准后归档当前课表并清空课程；拒绝/超时/取消零改动。
 */
data class TimetableStartConfirmRequest(
    val batchId: String,
    val courseCount: Int,
    val archiveName: String,
    val requestedAt: Long,
    val expiresAt: Long,
    val mode: String? = null
)

/** 确认结果（保留给界面控制器返回更丰富的结果；当前 coordinator 只消费 [decision]）。 */
data class DeleteConfirmOutcome(
    val decision: DeleteDecision,
    val message: String? = null
)

/**
 * 实际删除端口，由数据层实现（校验存在/墓碑后走现有删除路径）。
 * 这是 coordinator 唯一会触发删除的入口。
 */
interface AiDeletePort {
    suspend fun delete(kind: DeleteKind, id: String): DeleteItemOutcome
}

/** 删除端口的逐项结果；`result` 取 [DeleteItemOutcome.RESULT_DELETED] 等常量。 */
data class DeleteItemOutcome(
    val result: String,
    val errorCode: String? = null,
    val reason: String? = null
) {
    companion object {
        const val RESULT_DELETED = "deleted"
        const val RESULT_NOT_DELETED = "not_deleted"
        const val RESULT_NOT_FOUND = "not_found"
        const val RESULT_ALREADY_DELETED = "already_deleted"
        const val RESULT_FAILED = "failed"
    }
}

/** 入队的逐项结果。 */
data class StageDeleteItem(
    val kind: DeleteKind,
    val id: String,
    val title: String?,
    /** queued | already_staged | already_deleted | not_found | list_not_empty | queue_full */
    val status: String,
    val errorCode: String? = null,
    val reason: String? = null,
    /** 可读说明；与 reason 互补，二者可能其一为 null。 */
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

/** delete_finish 的逐项结果。 */
data class FinishDeleteItem(
    val kind: DeleteKind,
    val id: String,
    val title: String,
    /** deleted | not_deleted | not_found | already_deleted | failed */
    val result: String,
    val errorCode: String? = null,
    val reason: String? = null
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
    val items: List<FinishDeleteItem>,
    val message: String,
    /** 统计：total/deleted/not_deleted/not_found/already_deleted/failed + 各 kind 的条目数。 */
    val counts: Map<String, Int> = emptyMap()
)

/**
 * 统一删除队列与确认协调器。
 *
 * - [stage]：只入队，不删除、不写库、不写墓碑。
 * - [finish]：取快照 → 刷新展示信息 → 权限检查 → 调 [confirm]（不持锁）→ 逐项删除/拒绝。
 * - [cancelAll]：清空队列并递增 generation，使在途 finish 在确认返回后不再删除。
 *
 * [confirm] 由界面端实现：阻塞直到用户决定；90 s 超时返回 [DeleteDecision.TIMEOUT]，
 * 窗口关闭/禁用/权限变化返回 [DeleteDecision.CANCELLED]。
 *
 * [isAllowed] 由界面端注入，按 [AiToolContext] 判断（外部 MCP 与 AI 页权限互相独立；
 * ctx.origin 区分来源）。入队时记录每项的来源与权限快照，finish 开始与每一项删除前
 * 都按该项自己的来源 + 当前设置复验，而不是按本次调用一刀切。
 * [permissionMode] 只用于填充确认请求里的权限模式快照，不参与授权判断。
 */
class DeleteCoordinator(
    private val readPort: AiDataPort,
    private val deletePort: AiDeletePort,
    private val confirm: suspend (DeleteConfirmRequest) -> DeleteDecision,
    private val isAllowed: (AiToolContext) -> Boolean = { true },
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val maxPending: Int = MAX_PENDING_DEFAULT,
    private val ttlMs: Long = TTL_MS_DEFAULT,
    private val confirmTimeoutMs: Long = CONFIRM_TIMEOUT_MS_DEFAULT,
    private val permissionMode: (AiToolContext) -> String? = { null }
) {

    init {
        require(maxPending > 0) { "maxPending must be positive" }
        require(ttlMs > 0) { "ttlMs must be positive" }
        require(confirmTimeoutMs > 0) { "confirmTimeoutMs must be positive" }
    }

    private data class PendingDelete(
        val kind: DeleteKind,
        val id: String,
        val title: String,
        val stagedAt: Long,
        val requestId: String?,
        val clientName: String?,
        val origin: AiToolOrigin,
        val permissionMode: String?
    ) {
        val key: String get() = keyOf(kind, id)
    }

    private data class Claim(
        val batchId: String,
        val batch: List<PendingDelete>,
        val generation: Long,
        val expiredCount: Int
    )

    /** 保护队列/批次/generation；临界区内只做短查询，绝不调用 confirm。 */
    private val lock = Any()

    /** 串行化 finish（同一时间只有一个确认在途；后到者等前一个完成再处理剩余队列）。 */
    private val finishMutex = Mutex()

    private val queue = LinkedHashMap<String, PendingDelete>()
    private val inFlightKeys = LinkedHashSet<String>()
    private var generation: Long = 0L
    private var lastCancelReason: String? = null

    // -----------------------------------------------------------------------
    // 公共 API
    // -----------------------------------------------------------------------

    /** 入队（不删除）。ids 由工具校验过；这里再按顺序去重并忽略空白。 */
    fun stage(kind: DeleteKind, ids: List<String>, ctx: AiToolContext): StageDeleteResult {
        val now = nowProvider()
        val normalized = LinkedHashSet<String>()
        ids.forEach { raw -> raw.trim().takeIf { it.isNotEmpty() }?.let { normalized += it } }

        synchronized(lock) {
            val expired = purgeExpiredLocked(now)
            val items = ArrayList<StageDeleteItem>(normalized.size)
            var queued = 0

            for (rawId in normalized) {
                val id = canonicalId(kind, rawId)
                val key = keyOf(kind, id)
                if (queue.containsKey(key) || key in inFlightKeys) {
                    items += StageDeleteItem(
                        kind = kind,
                        id = id,
                        title = queue[key]?.title,
                        status = "already_staged"
                    )
                    continue
                }

                val snapshot = snapshotOf(kind, id)
                when {
                    snapshot.exists -> {
                        if (queue.size >= maxPending) {
                            items += StageDeleteItem(
                                kind = kind,
                                id = id,
                                title = snapshot.title ?: id,
                                status = "queue_full",
                                errorCode = "CONFIRM_QUEUE_FULL",
                                message = "待删队列已满（上限 $maxPending）；请先 delete_finish 处理"
                            )
                        } else if (kind == DeleteKind.LIST && taskCountOfList(id) > 0) {
                            val count = taskCountOfList(id)
                            items += StageDeleteItem(
                                kind = kind,
                                id = id,
                                title = snapshot.title,
                                status = "list_not_empty",
                                errorCode = "LIST_NOT_EMPTY",
                                reason = "清单内还有 $count 个任务（含已完成）；" +
                                    "请先 tasks_move_to_list 移走（目标可为收件箱）或删除任务后再删清单"
                            )
                        } else {
                            queue[key] = PendingDelete(
                                kind = kind,
                                id = id,
                                title = snapshot.title ?: id,
                                stagedAt = now,
                                requestId = ctx.requestId,
                                clientName = ctx.clientName,
                                origin = ctx.origin,
                                permissionMode = permissionMode(ctx)
                            )
                            queued++
                            items += StageDeleteItem(
                                kind = kind,
                                id = id,
                                title = snapshot.title,
                                status = "queued"
                            )
                        }
                    }

                    snapshot.alreadyDeleted -> items += StageDeleteItem(
                        kind = kind,
                        id = id,
                        title = null,
                        status = "already_deleted",
                        errorCode = "ALREADY_DELETED",
                        message = "目标已有删除墓碑，无需再次删除"
                    )

                    else -> items += StageDeleteItem(
                        kind = kind,
                        id = id,
                        title = null,
                        status = "not_found",
                        errorCode = "NOT_FOUND",
                        message = "目标不存在或已不可见"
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
     * 等待确认期间不持 [lock]；新 stage 的项进入下一批。
     * 拒绝/超时/取消/权限失效都不删除。
     */
    suspend fun finish(ctx: AiToolContext): FinishDeleteResult = finishMutex.withLock {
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
                items = emptyList(),
                message = FINISH_NOOP_MESSAGE,
                counts = countsOf(emptyList())
            )
        }

        try {
            runBatch(claim, ctx)
        } finally {
            synchronized(lock) { inFlightKeys.removeAll(claim.batch.map { it.key }.toSet()) }
        }
    }

    /** 最近一次 finish 的结构化结果（供门面/UI 展示确认结果；不参与授权）。 */
    @Volatile
    private var lastFinish: FinishDeleteResult? = null

    fun lastFinishResult(): FinishDeleteResult? = lastFinish

    /** 记录最近一次 finish 结果（由 delete_finish 工具在返回前调用）。 */
    fun recordLastFinish(result: FinishDeleteResult) {
        lastFinish = result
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

    private suspend fun runBatch(claim: Claim, ctx: AiToolContext): FinishDeleteResult {
        val requestedAt = nowProvider()
        val confirmItems = claim.batch.map { refreshItem(it, ctx) }
        val request = DeleteConfirmRequest(
            batchId = claim.batchId,
            items = confirmItems,
            requestedAt = requestedAt,
            expiresAt = requestedAt + confirmTimeoutMs,
            mode = permissionMode(ctx)
        )

        if (!isAllowed(ctx)) {
            return FinishDeleteResult(
                status = "cancelled",
                confirmed = false,
                batchId = claim.batchId,
                deletedCount = 0,
                pendingCount = pendingCount(),
                expiredCount = claim.expiredCount,
                items = confirmItems.map { notDeletedItem(it, "PERMISSION_DENIED") },
                message = FINISH_CANCELLED_MESSAGE,
                counts = countsOf(confirmItems.map { notDeletedItem(it, "PERMISSION_DENIED") })
            )
        }

        val decision = try {
            confirm(request)
        } catch (_: Exception) {
            // 界面确认回调异常时 fail closed：当作取消，绝不删除。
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
                items = items,
                message = when (decision) {
                    DeleteDecision.DENIED -> FINISH_DENIED_MESSAGE
                    DeleteDecision.TIMEOUT -> FINISH_TIMEOUT_MESSAGE
                    else -> FINISH_CANCELLED_MESSAGE
                },
                counts = countsOf(items)
            )
        }

        val items = ArrayList<FinishDeleteItem>(confirmItems.size)
        var deletedCount = 0
        var abortedCode: String? = null

        for ((pending, item) in claim.batch.zip(confirmItems)) {
            val itemCtx = contextFor(pending, item, ctx)
            val cancelCode = when {
                generationChanged(claim.generation) -> "CANCELLED"
                !isAllowed(itemCtx) -> "PERMISSION_DENIED"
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
                    errorCode = code
                )
                continue
            }

            // 清单在执行前再查一次（真正的原子校验在删除端口的事务里）。
            if (item.kind == DeleteKind.LIST) {
                val count = taskCountOfList(item.id)
                if (count > 0) {
                    items += FinishDeleteItem(
                        kind = item.kind,
                        id = item.id,
                        title = item.title,
                        result = "not_deleted",
                        errorCode = "LIST_NOT_EMPTY",
                        reason = "清单内还有 $count 个任务（含已完成），未删除"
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
                DeleteItemOutcome.RESULT_DELETED -> {
                    deletedCount++
                    items += FinishDeleteItem(item.kind, item.id, item.title, "deleted")
                }

                DeleteItemOutcome.RESULT_NOT_DELETED -> items += FinishDeleteItem(
                    kind = item.kind,
                    id = item.id,
                    title = item.title,
                    result = "not_deleted",
                    errorCode = outcome.errorCode ?: "NOT_DELETED",
                    reason = outcome.reason
                )

                DeleteItemOutcome.RESULT_NOT_FOUND -> items += FinishDeleteItem(
                    item.kind, item.id, item.title, "not_found", "NOT_FOUND"
                )

                DeleteItemOutcome.RESULT_ALREADY_DELETED -> items += FinishDeleteItem(
                    item.kind, item.id, item.title, "already_deleted", "ALREADY_DELETED"
                )

                else -> items += FinishDeleteItem(
                    kind = item.kind,
                    id = item.id,
                    title = item.title,
                    result = "failed",
                    errorCode = outcome?.errorCode ?: "INTERNAL",
                    reason = outcome?.reason
                )
            }
        }

        // 批准后若权限撤销/队列被清空且一项都没删成，结果必须如实是 cancelled，
        // 不能一边全未删除一边报 approved+confirmed=true。
        val abortedWithoutDeletion = abortedCode != null && deletedCount == 0
        return FinishDeleteResult(
            status = if (abortedWithoutDeletion) "cancelled" else "approved",
            confirmed = !abortedWithoutDeletion,
            batchId = claim.batchId,
            deletedCount = deletedCount,
            pendingCount = pendingCount(),
            expiredCount = claim.expiredCount,
            items = items,
            message = when {
                abortedWithoutDeletion -> FINISH_CANCELLED_MESSAGE
                abortedCode != null -> abortMessage(abortedCode)
                else -> FINISH_APPROVED_MESSAGE
            },
            counts = countsOf(items)
        )
    }

    /** 用当前 readPort 刷新展示信息；缺失项保留入队时的标题快照并标记原因。 */
    private fun refreshItem(pending: PendingDelete, ctx: AiToolContext): DeleteConfirmItem {
        val snapshot = snapshotOf(pending.kind, pending.id)
        val subtitle = when (pending.kind) {
            DeleteKind.LIST -> if (snapshot.exists) {
                val count = taskCountOfList(pending.id)
                if (count == 0) "空清单" else "清单内还有 $count 个任务"
            } else null
            DeleteKind.MEMO -> null
            DeleteKind.HABIT -> snapshot.entity?.let { habitRepeatSummary(it) }
            DeleteKind.COURSE -> snapshot.courseSubtitle()
            DeleteKind.TIMETABLE_ARCHIVE -> snapshot.entity?.let { "含 ${it.intField("courseCount", 0)} 门课程" }
            DeleteKind.TASK -> snapshot.entity?.let { task ->
                val occurrenceCount =
                    readPort.taskOccurrences().count { occurrenceTaskId(it) == task.id }
                if (task.repeatMode() != REPEAT_MODE_NONE || occurrenceCount > 0) {
                    "重复任务：全部重复历史（$occurrenceCount 期）将一并移入本机回收站，30 天内可恢复"
                } else {
                    null
                }
            }
        }
        return DeleteConfirmItem(
            id = pending.id,
            title = snapshot.title ?: pending.title,
            listName = snapshot.entity?.takeIf { pending.kind == DeleteKind.TASK }
                ?.stringField("listName", "收件箱")?.ifBlank { "收件箱" },
            dueAt = snapshot.entity?.takeIf { pending.kind == DeleteKind.TASK }?.dueAt(),
            dueAtIso = isoOf(snapshot.entity?.takeIf { pending.kind == DeleteKind.TASK }?.dueAt(), ctx),
            subtaskCount = if (pending.kind == DeleteKind.TASK && snapshot.entity != null) {
                readPort.subtasksOf(snapshot.entity.id).size
            } else 0,
            exists = snapshot.exists,
            missingReason = snapshot.missingReason,
            clientName = pending.clientName,
            requestId = pending.requestId,
            kind = pending.kind,
            subtitle = subtitle
        )
    }

    private fun notDeletedItem(item: DeleteConfirmItem, errorCode: String): FinishDeleteItem =
        FinishDeleteItem(
            kind = item.kind,
            id = item.id,
            title = item.title,
            result = "not_deleted",
            errorCode = errorCode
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

    // -----------------------------------------------------------------------
    // 数据快照 / 校验辅助
    // -----------------------------------------------------------------------

    private data class Snapshot(
        val entity: AiEntity?,
        val tombstone: AiEntity?,
        val title: String?
    ) {
        val exists: Boolean get() = entity != null && tombstone == null
        val alreadyDeleted: Boolean get() = !exists && (tombstone != null || entity != null)
        val missingReason: String? get() = when {
            exists -> null
            alreadyDeleted -> "already_deleted"
            else -> "not_found"
        }
    }

    private fun snapshotOf(kind: DeleteKind, id: String): Snapshot {
        val type = entityTypeOf(kind)
        val entity = readPort.entity(type, id)
        val tombstone = readPort.tombstone(type, id)
        val title = when (kind) {
            DeleteKind.TASK -> entity?.stringField("title")
            DeleteKind.LIST -> entity?.stringField("name")
            DeleteKind.MEMO -> entity?.stringField("text")?.let { previewText(it, 60).first }
            DeleteKind.HABIT -> entity?.stringField("name")
            DeleteKind.COURSE -> entity?.stringField("name")
            DeleteKind.TIMETABLE_ARCHIVE -> entity?.stringField("name")
        }?.takeIf { it.isNotBlank() }
        return Snapshot(entity, tombstone, title)
    }

    /** 某清单下全部未删除任务数（含已完成）。 */
    private fun taskCountOfList(listId: String): Int {
        val canonical = readPort.entity("list", listId)?.id ?: listId
        return readPort.tasks().count { task -> task.data["listUuid"]?.toString() == canonical }
    }

    private fun canonicalId(kind: DeleteKind, id: String): String = when (kind) {
        DeleteKind.LIST -> readPort.entity("list", id)?.id ?: id
        else -> id
    }

    /** 用入队项自己的来源/权限快照重建上下文，供逐项复验。 */
    private fun contextFor(
        pending: PendingDelete,
        item: DeleteConfirmItem,
        fallback: AiToolContext
    ): AiToolContext =
        AiToolContext(
            requestId = pending.requestId ?: fallback.requestId,
            nowMillis = fallback.nowMillis,
            zone = fallback.zone,
            clientName = pending.clientName,
            origin = pending.origin
        )

    private fun isoOf(millis: Long?, ctx: AiToolContext): String? =
        millis?.let { java.time.Instant.ofEpochMilli(it).atZone(ctx.zone).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME) }

    private fun countsOf(items: List<FinishDeleteItem>): LinkedHashMap<String, Int> {
        val counts = linkedMapOf<String, Int>(
            "total" to items.size,
            "deleted" to items.count { it.result == "deleted" },
            "notDeleted" to items.count { it.result == "not_deleted" },
            "notFound" to items.count { it.result == "not_found" },
            "alreadyDeleted" to items.count { it.result == "already_deleted" },
            "failed" to items.count { it.result == "failed" }
        )
        DeleteKind.entries.forEach { kind ->
            val key = when (kind) {
                DeleteKind.TIMETABLE_ARCHIVE -> "timetableArchive"
                else -> kind.name.lowercase()
            }
            counts[key] = items.count { it.kind == kind }
        }
        return counts
    }

    private fun Snapshot.courseSubtitle(): String? {
        val course = entity ?: return null
        val weekday = course.intField("weekday", 1)
        val start = course.intField("startPeriod", 1)
        val end = course.intField("endPeriod", start)
        val weekdays = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
        val day = weekdays.getOrElse(weekday - 1) { "周$weekday" }
        val periods = if (start == end) "第${start}节" else "第${start}-${end}节"
        val weeks = course.stringField("weeks")
        return if (weeks.isBlank()) "$day $periods · 每周" else "$day $periods · 第${weeks}周"
    }

    // 供测试/界面日志读取（不参与授权）。
    internal fun lastCancelReason(): String? = synchronized(lock) { lastCancelReason }

    companion object {
        const val MAX_PENDING_DEFAULT = 60
        const val TTL_MS_DEFAULT = 10 * 60_000L
        const val CONFIRM_TIMEOUT_MS_DEFAULT = 90_000L
        const val MAX_BATCH = 60

        const val STAGE_MESSAGE = "尚未删除，请调用 delete_finish 等待用户确认。"
        const val FINISH_NOOP_MESSAGE = "没有待删除项，无需确认。"
        const val FINISH_APPROVED_MESSAGE = "用户已确认；已逐项执行删除（每项结果见 items）。"
        const val FINISH_DENIED_MESSAGE = "用户拒绝了删除确认，本批一项都未删除。"
        const val FINISH_TIMEOUT_MESSAGE = "等待用户确认超时，本批一项都未删除。"
        const val FINISH_CANCELLED_MESSAGE = "确认已取消或权限失效，本批一项都未删除。"

        private fun abortMessage(code: String): String = when (code) {
            "CANCELLED" -> "用户已取消或队列已被清空；未处理的项未删除，已删除的项保留结果。"
            else -> "权限在确认后失效；未处理的项未删除，已删除的项保留结果。"
        }

        internal fun keyOf(kind: DeleteKind, id: String): String = "${kind.name}:$id"
    }
}
