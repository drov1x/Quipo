package app.quipo.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import app.quipo.core.Merger
import app.quipo.core.ReminderCatchUp
import app.quipo.core.ReminderPlanner
import app.quipo.core.ReminderPrefs
import app.quipo.core.ReminderPrefsStore
import app.quipo.core.ReminderSnooze
import app.quipo.core.ReminderSpec
import app.quipo.core.ReminderState
import app.quipo.core.ReminderStateStore
import app.quipo.core.ReminderStrength
import app.quipo.core.ReminderType
import app.quipo.core.Store
import app.quipo.core.TimetableSettings
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingUtilities

/**
 * 桌面端提醒引擎：把 `core` 里的提醒规划 / 状态 / 错过补齐串起来。
 *
 * - 单线程 daemon 调度器每 1 秒 tick 一次；tick 与 UI 动作共用 [lock] 串行化。
 * - 偏好 / 状态分别落在 `dataDir/reminder-prefs.json`、`dataDir/reminder-state.json`。
 * - 卡片列表与 UI 回调只在 EDT 上改；数据 / 状态先在锁内算好，再出锁投递。
 * - 休眠唤醒、时钟前跳、时区变化都会先跑 catch-up，再按新时间重排。
 */
class ReminderService(
    private val store: Store,
    private val dataDir: File,
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() },
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
    private val nanoProvider: () -> Long = { System.nanoTime() }
) {

    private companion object {
        const val TICK_SECONDS = 1L

        /** 墙钟比「墙钟 + 单调时钟」快出这么多，视为休眠唤醒 / 改时间。 */
        const val CLOCK_JUMP_MILLIS = 30_000L

        /** 跳变后超过这么久的提醒不再补投（与 catch-up 的 6 小时回看一致）。 */
        const val STALE_MILLIS = 6L * 60 * 60 * 1000

        const val MAX_CATCHUP_LINES = 3
        const val TEST_TYPE = "TEST"
    }

    private val prefsStore = ReminderPrefsStore(File(dataDir, "reminder-prefs.json"))
    private val stateStore = ReminderStateStore(File(dataDir, "reminder-state.json"))
    private val cardStore = ReminderCardStore(File(dataDir, "reminder-cards.json"))

    private val lock = Any()
    private var state: ReminderState = stateStore.load()

    /** 待投递计划：普通提醒用 spec.key，稍后提醒用 snoozeDedupKey。 */
    private val pending = LinkedHashMap<String, ReminderSpec>()

    private val cardIds = AtomicLong(0L)
    private var executor: ScheduledExecutorService? = null
    private var started = false
    @Volatile private var closed = false

    // 时基：墙钟 + 单调时钟 + 时区，用来区分「正常走时」和「跳变」。
    private var lastWall = 0L
    private var lastNano = 0L
    private var lastZone: ZoneId? = null
    /** 上一次 tick 的本地日期（epochDay）：日期推进时触发重复日程对账。 */
    private var lastToday: Long? = null

    /** Compose 可观察的提醒偏好；构造时从磁盘读取。 */
    var prefs: ReminderPrefs by mutableStateOf(prefsStore.load())
        private set

    /** 活动提醒卡（SILENT 不建卡）；只在 EDT 上修改。 */
    val cards: SnapshotStateList<ReminderCardUi> = mutableStateListOf()

    var onNotify: (title: String, body: String, warning: Boolean) -> Unit = { _, _, _ -> }
    var onOpenTarget: (type: ReminderType, refId: String) -> Unit = { _, _ -> }
    var onDataChanged: () -> Unit = {}
    /** 宿主是否有可用的系统托盘/气泡通道；默认 true（旧调用/测试不传时保持原行为）。 */
    var trayAvailable: () -> Boolean = { true }

    // ---------------- 生命周期 ----------------

    /** 启动：加载状态、跑一次 catch-up、建时基并开始每秒 tick。幂等。 */
    fun start() {
        var catchUpLines: List<String> = emptyList()
        val startupDeliveries = mutableListOf<Delivery>()
        synchronized(lock) {
            if (started || closed) return
            started = true
            val now = nowMillis()
            val zone = currentZone()
            // 启动对账：把今天及以前的 occurrence 补齐（跨天 / 关机期间错过的新期），
            // 再做 catch-up / 规划。对账写库不回调 onDataChanged，不会递归进提醒服务。
            runCatching { store.reconcileRecurring(now, zone) }
            val data = snapshotData()
            runCatching {
                val plan = ReminderCatchUp.plan(
                    now, zone,
                    data.tasks, data.habits, data.habitLogs, data.memos,
                    prefs, state, data.occurrences
                )
                ReminderCatchUp.recordCatchUp(plan, state)
                saveStateLocked()
                // 首轮只记账：catch-up 自己返回空 lines，这里再兜一层。
                if (!plan.firstRun) catchUpLines = plan.lines
            }
            // 恢复上次退出时还没处理的提醒卡（不再通知 / 响铃）。
            // 放在对账 / catch-up 之后：先让 occurrence 行与 fired 记账就绪，再用同一份
            // 最新 Store 快照复验卡片，避免拿旧数据误删或误留。
            runCatching { restoreCardsLocked(now, zone, data) }
            // 退出期间到期的「稍后」要在首次 tick 的对账删掉它们之前补投一次。
            runCatching { startupDeliveries += deliverExpiredSnoozesLocked(now, zone, data) }
            lastWall = now
            lastNano = nanoTime()
            lastZone = zone
            lastToday = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay()
            val service = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "reminder-service").apply { isDaemon = true }
            }
            executor = service
            service.scheduleWithFixedDelay({ tickSafely() }, 0L, TICK_SECONDS, TimeUnit.SECONDS)
        }
        if (catchUpLines.isNotEmpty()) notifyCatchUp(catchUpLines)
        startupDeliveries.forEach { presentDelivery(it) }
    }

    /** 退出：停调度、保存状态、停声、清卡。幂等。 */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            started = false
            runCatching { saveStateLocked() }
            executor?.shutdownNow()
            executor = null
            pending.clear()
        }
        runCatching { Chime.stopReminder() }
        runOnEdt { cards.clear() }
    }

    // ---------------- tick ----------------

    private fun tickSafely() {
        try {
            tick()
        } catch (_: Exception) {
            // 调度线程不能因为一次读库 / 规划失败就退出。
        }
    }

    private fun tick() {
        val now = nowMillis()
        val zone = currentZone()
        val nano = nanoTime()
        var deliveries: List<Delivery> = emptyList()
        var catchUpLines: List<String> = emptyList()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay()

        synchronized(lock) {
            if (!started || closed) return
            var data = snapshotData()
            val zoneChanged = lastZone != null && lastZone != zone
            val expectedWall = lastWall + (nano - lastNano) / 1_000_000L
            // 前跳（休眠唤醒 / 改时间）与后跳（手动改回）都算跳变。
            val clockJumped = lastWall != 0L &&
                kotlin.math.abs(now - expectedWall) > CLOCK_JUMP_MILLIS
            val dateChanged = lastToday != null && lastToday != today

            if (zoneChanged || clockJumped || dateChanged) {
                // 只在启动 / 跨天 / 时钟或时区跳变时对账，绝不每秒写库。
                // 对账后重新读一次数据：新生成/跳过的 occurrence 要参与本轮 catch-up 与规划。
                runCatching { store.reconcileRecurring(now, zone) }
                data = snapshotData()
                // 先补记错过的（首轮只记账），再按新时间重排并投递到点的。
                runCatching {
                    val plan = ReminderCatchUp.plan(
                        now, zone,
                        data.tasks, data.habits, data.habitLogs, data.memos,
                        prefs, state, data.occurrences
                    )
                    ReminderCatchUp.recordCatchUp(plan, state)
                    saveStateLocked()
                    if (!plan.firstRun) catchUpLines = plan.lines
                }
                val due = takeDueLocked(now)
                if (zoneChanged) {
                    // 时区变了：旧 pending 的绝对时刻全部作废，按新时区重排。
                    pending.clear()
                }
                reconcileLocked(now, zone, data)
                deliveries = deliverDueLocked(due, now, zone, data, dropStale = true)
            } else {
                // 每秒都按最新数据重排：新建 / 改期 / 同步来的提醒能在 ~1 秒内进入 pending。
                val due = takeDueLocked(now)
                reconcileLocked(now, zone, data)
                deliveries = deliverDueLocked(due, now, zone, data, dropStale = false)
            }

            lastWall = now
            lastNano = nano
            lastZone = zone
            lastToday = today
        }

        if (catchUpLines.isNotEmpty()) notifyCatchUp(catchUpLines)
        deliveries.forEach { presentDelivery(it) }
    }

    private fun takeDueLocked(now: Long): List<ReminderSpec> =
        pending.values.filter { it.triggerAt <= now }.sortedBy { it.triggerAt }

    /** 用最新数据重排未来 7 天，并合并还没到点的稍后项。 */
    private fun reconcileLocked(now: Long, zone: ZoneId, data: StoreData) {
        val snoozeCountBefore = state.snoozes.size
        state.pruneExpiredSnoozes(now)
        val planned = runCatching {
            ReminderPlanner.plan(
                now, zone,
                data.tasks, data.habits, data.habitLogs, data.memos,
                data.courses, data.timetable, prefs, data.occurrences
            )
        }.getOrElse { emptyList() }
        val next = LinkedHashMap<String, ReminderSpec>(planned.size * 2 + 4)
        planned.forEach { next[it.key] = it }
        state.snoozes.filter { it.triggerAt > now }.forEach { snooze ->
            val spec = snooze.toSpec()
            next[spec.snoozeDedupKey] = spec
        }
        pending.clear()
        pending.putAll(next)
        // 每秒都会重排；只有 prune 真的移除了过期稍后项时才写盘。
        if (state.snoozes.size != snoozeCountBefore) saveStateLocked()
    }

    private fun deliverDueLocked(
        due: List<ReminderSpec>,
        now: Long,
        zone: ZoneId,
        data: StoreData,
        dropStale: Boolean
    ): List<Delivery> {
        if (due.isEmpty()) return emptyList()
        val out = mutableListOf<Delivery>()
        var stateChanged = false
        for (spec in due) {
            pending.remove(pendingKeyOf(spec))

            // 休眠很久之后，太旧的提醒只丢弃，不补响。
            if (dropStale && now - spec.triggerAt > STALE_MILLIS) {
                if (spec.snooze) {
                    state.removeSnooze(spec.type, spec.refId, spec.occurrenceDay)
                    stateChanged = true
                }
                continue
            }

            val validated = runCatching {
                ReminderPlanner.validate(
                    spec, now, zone,
                    data.tasks, data.habits, data.habitLogs, data.memos,
                    prefs, courses = data.courses, occurrences = data.occurrences
                )
            }.getOrNull()
            if (validated == null) {
                // 数据已经变了（完成 / 删除 / 改期 / 打卡）→ 丢弃；稍后项同时清掉。
                if (spec.snooze) {
                    state.removeSnooze(spec.type, spec.refId, spec.occurrenceDay)
                    stateChanged = true
                }
                continue
            }

            // 分类开关在到点前被关掉：不再投递。
            if (!prefs.enabled(validated.type)) {
                if (spec.snooze) {
                    state.removeSnooze(spec.type, spec.refId, spec.occurrenceDay)
                    stateChanged = true
                }
                continue
            }

            val strength = runCatching {
                ReminderPlanner.effectiveStrength(validated.type, prefs, now, zone)
            }.getOrDefault(ReminderStrength.NOTIFICATION)

            val firedKey = if (spec.snooze) spec.snoozeDedupKey else spec.firedKey(false)
            val firedValue = if (spec.snooze) {
                spec.triggerAt.toString()
            } else {
                validated.canonicalFiredValue(zone, now)
            }
            if (state.firedValue(firedKey) == firedValue) {
                if (spec.snooze) {
                    state.removeSnooze(spec.type, spec.refId, spec.occurrenceDay)
                    stateChanged = true
                }
                continue
            }

            // 投递成功后才记账（present 由调用方在锁外做）。
            if (spec.snooze) {
                state.markFired(spec.snoozeDedupKey, spec.triggerAt.toString())
                state.removeSnooze(spec.type, spec.refId, spec.occurrenceDay)
                if (spec.type == ReminderType.TASK || spec.type == ReminderType.MEMO) {
                    state.markFired(
                        spec.firedKey(false),
                        validated.triggerAt.toString()
                    )
                }
            } else {
                state.markFired(firedKey, firedValue)
            }
            stateChanged = true
            out += Delivery(validated, strength, now)
        }
        if (stateChanged) saveStateLocked()
        return out
    }

    private fun pendingKeyOf(spec: ReminderSpec): String =
        if (spec.snooze) spec.snoozeDedupKey else spec.key

    // ---------------- 投递 ----------------

    private data class Delivery(
        val spec: ReminderSpec,
        val strength: ReminderStrength,
        val createdAt: Long
    )

    private fun presentDelivery(delivery: Delivery) {
        val spec = delivery.spec
        val title = spec.title.ifBlank { "提醒" }
        val body = spec.body
        val tray = runCatching { trayAvailable() }.getOrDefault(true)
        val silent = delivery.strength == ReminderStrength.SILENT

        if (tray) {
            runOnEdt { runCatching { onNotify(title, body, false) } }
        }
        // 有托盘时 SILENT 只走气泡；无托盘时回退为静默卡片，避免用户完全看不到。
        if (silent && tray) return

        val alarm = delivery.strength == ReminderStrength.ALARM
        val hasActions = spec.type != ReminderType.COURSE && spec.type != ReminderType.DIGEST
        val card = ReminderCardUi(
            id = cardIds.incrementAndGet(),
            type = spec.type.name,
            refId = spec.refId,
            slot = spec.slot,
            label = labelOf(spec.type),
            title = title,
            body = body,
            strength = delivery.strength.name,
            alwaysOnTop = !silent,
            urgent = alarm,
            canComplete = hasActions,
            canSnooze = hasActions,
            completeLabel = completeLabelOf(spec.type),
            snoozeMinutes = prefs.snoozeMinutes,
            createdAt = delivery.createdAt,
            occurrenceDay = spec.occurrenceDay,
            occurrenceTaskUuid = spec.occurrenceTaskUuid
        )
        runOnEdt { publishCard(card) }

        if (!silent) {
            val seconds = if (alarm) prefs.alarmRingSeconds else prefs.notifySoundSeconds
            runCatching { Chime.reminder(alarm, seconds) }
        }
    }

    private fun labelOf(type: ReminderType): String = when (type) {
        ReminderType.TASK -> "日程提醒"
        ReminderType.HABIT -> "习惯提醒"
        ReminderType.MEMO -> "备忘提醒"
        ReminderType.COURSE -> "上课提醒"
        ReminderType.DIGEST -> "汇总"
        ReminderType.POMODORO -> "番茄钟"
    }

    private fun completeLabelOf(type: ReminderType): String = when (type) {
        ReminderType.TASK -> "完成"
        ReminderType.HABIT -> "打卡"
        ReminderType.MEMO -> "知道了"
        else -> "知道了"
    }

    private fun notifyCatchUp(lines: List<String>) {
        val shown = lines.take(MAX_CATCHUP_LINES)
        val body = buildString {
            append(shown.joinToString("\n"))
            if (lines.size > shown.size) {
                if (isNotEmpty()) append('\n')
                append("…还有 ${lines.size - shown.size} 条")
            }
        }
        runOnEdt {
            runCatching { onNotify("你错过了 ${lines.size} 条提醒", body, false) }
        }
    }

    // ---------------- 公开动作 ----------------

    /** 保存新偏好；总开关关掉时清空卡片与计划并停声。 */
    fun updatePrefs(newPrefs: ReminderPrefs) {
        synchronized(lock) {
            prefs = newPrefs
            runCatching { prefsStore.save(newPrefs) }
            if (!newPrefs.enabled) pending.clear()
        }
        if (!newPrefs.enabled) {
            runOnEdt {
                cards.clear()
                runCatching { cardStore.clear() }
            }
            runCatching { Chime.stopReminder() }
        }
    }

    /** 完成 / 打卡 / 知道了：按类型改对应数据后移除卡片。 */
    fun complete(card: ReminderCardUi) {
        var dataChanged = false
        val now = nowMillis()
        val zone = currentZone()
        synchronized(lock) {
            runCatching {
                when (card.type) {
                    ReminderType.TASK.name -> {
                        val occurrenceDay = card.occurrenceDay
                        if (occurrenceDay != null) {
                            // 通知/托盘/提醒卡入口：只完成目标这一期（不弹窗、不跳过积压）。
                            // 未来预测期尚未落行时由 Store 按规则物化后标 DONE。
                            val result = runCatching {
                                store.completeOccurrence(
                                    card.refId, occurrenceDay,
                                    nowMillis = now, zone = zone
                                )
                            }.getOrNull()
                            if (result != null &&
                                (result.changed || result.completedOccurrence != null)
                            ) {
                                dataChanged = true
                            }
                        } else {
                            store.tasks().firstOrNull { it.id == card.refId }?.let { task ->
                                if ((task.data["done"] as? Number)?.toInt() != 1) {
                                    store.toggleDone(task, doneAt = now)
                                    dataChanged = true
                                }
                            }
                        }
                    }

                    ReminderType.HABIT.name ->
                        store.habits().firstOrNull { it.id == card.refId }?.let { habit ->
                            val todayDate = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
                            val today = todayDate.toEpochDay()
                            // 提醒动作与 UI/MCP 同一严格校验：不可写时静默跳过（卡片本身不再可操作）。
                            val allowed = app.quipo.core.habitCheckInError(habit, todayDate, todayDate) == null
                            if (allowed && !store.isHabitDone(habit.id, today)) {
                                store.setHabitDone(habit.id, today, true, todayDate)
                                dataChanged = true
                            }
                        }

                    ReminderType.MEMO.name ->
                        store.memos().firstOrNull { it.id == card.refId }?.let { memo ->
                            store.updateMemo(memo, memoText(memo), null)
                            dataChanged = true
                        }
                }
            }
        }
        runOnEdt {
            removeCard(card)
            if (dataChanged) runCatching { onDataChanged() }
        }
    }

    /** 关闭：备忘顺便清掉提醒时间；其它只是关卡片。 */
    fun dismiss(card: ReminderCardUi) {
        var dataChanged = false
        if (card.type == ReminderType.MEMO.name) {
            synchronized(lock) {
                runCatching {
                    store.memos().firstOrNull { it.id == card.refId }?.let { memo ->
                        store.updateMemo(memo, memoText(memo), null)
                        dataChanged = true
                    }
                }
            }
        }
        runOnEdt {
            removeCard(card)
            if (dataChanged) runCatching { onDataChanged() }
        }
    }

    /** 打开：关卡片并把目标交给宿主（任务详情 / 备忘页由主代理处理）。 */
    fun open(card: ReminderCardUi) {
        runOnEdt {
            removeCard(card)
            if (card.type != TEST_TYPE) {
                runCatching { ReminderType.valueOf(card.type) }.getOrNull()?.let { type ->
                    runCatching { onOpenTarget(type, card.refId) }
                }
            }
        }
    }

    /** 稍后：移除卡片，写一条持久化 snooze，并立即放进待投递表。 */
    fun snooze(card: ReminderCardUi) {
        if (!card.canSnooze || card.type == TEST_TYPE) return
        synchronized(lock) {
            val type = runCatching { ReminderType.valueOf(card.type) }.getOrNull()
            if (type != null) {
                runCatching {
                    val minutes = prefs.snoozeMinutes.coerceAtLeast(1)
                    val snooze = ReminderSnooze(
                        type = type,
                        refId = card.refId,
                        triggerAt = nowMillis() + minutes * 60_000L,
                        strength = prefs.strength(type),
                        title = card.title,
                        body = card.body,
                        slot = card.slot,
                        occurrenceDay = card.occurrenceDay,
                        occurrenceTaskUuid = card.occurrenceTaskUuid
                    )
                    state.addSnooze(snooze)
                    saveStateLocked()
                    val spec = snooze.toSpec()
                    pending[spec.snoozeDedupKey] = spec
                }
            }
        }
        runOnEdt { removeCard(card) }
    }

    /** 最后一张卡（没有返回 null）。 */
    fun latestCard(): ReminderCardUi? = cards.lastOrNull()

    fun completeLatest(): Boolean {
        val card = cards.lastOrNull() ?: return false
        complete(card)
        return true
    }

    fun snoozeLatest(): Boolean {
        val card = cards.lastOrNull() ?: return false
        snooze(card)
        return true
    }

    /** 测试提醒：不写 fired、不改数据，只弹一张卡 + 短提示音。 */
    fun testReminder() {
        val now = nowMillis()
        val card = ReminderCardUi(
            id = cardIds.incrementAndGet(),
            type = TEST_TYPE,
            refId = "",
            slot = 0L,
            label = "测试",
            title = "这是一条测试提醒",
            body = "提醒功能正常，点「知道了」关闭",
            strength = ReminderStrength.NOTIFICATION.name,
            alwaysOnTop = true,
            urgent = false,
            canComplete = true,
            canSnooze = false,
            completeLabel = "知道了",
            snoozeMinutes = prefs.snoozeMinutes,
            createdAt = now
        )
        runOnEdt {
            cards.add(card)
            runCatching { onNotify("测试提醒", "提醒功能正常，点提醒卡上的「知道了」关闭", false) }
        }
        runCatching { Chime.reminder(false, 2) }
    }

    /**
     * 番茄阶段结束：POMODORO 关闭时返回 false（宿主可回退 [Chime.phaseDone]）。
     * 番茄不在 planner 里，不会和定时投递重复。
     */
    fun notifyPomodoro(longBreakNext: Boolean): Boolean {
        if (!prefs.enabled(ReminderType.POMODORO)) return false
        val now = nowMillis()
        val zone = currentZone()
        val spec = ReminderSpec(
            type = ReminderType.POMODORO,
            refId = "pomodoro",
            triggerAt = now,
            strength = prefs.strength(ReminderType.POMODORO),
            title = if (longBreakNext) "专注结束" else "休息结束",
            body = if (longBreakNext) "这一轮专注完成了，休息一下" else "休息结束，准备下一轮专注"
        )
        val strength = runCatching {
            ReminderPlanner.effectiveStrength(ReminderType.POMODORO, prefs, now, zone)
        }.getOrDefault(spec.strength)

        presentDelivery(Delivery(spec, strength, now))
        synchronized(lock) {
            state.markFired(spec.firedKey(false), spec.canonicalFiredValue(zone, now))
            saveStateLocked()
        }
        return true
    }

    // ---------------- 内部工具 ----------------

    private data class StoreData(
        val tasks: List<Merger.Entity> = emptyList(),
        val habits: List<Merger.Entity> = emptyList(),
        val habitLogs: List<Merger.Entity> = emptyList(),
        val memos: List<Merger.Entity> = emptyList(),
        val courses: List<Merger.Entity> = emptyList(),
        val timetable: TimetableSettings = TimetableSettings(),
        val occurrences: List<Merger.Entity> = emptyList(),
        /** false = 这次读库失败，数据不可信；恢复卡片时必须保守处理，不能据此删卡。 */
        val readable: Boolean = true
    )

    private fun snapshotData(): StoreData = runCatching {
        StoreData(
            tasks = store.tasks(),
            habits = store.habits(),
            habitLogs = store.habitLogs(),
            memos = store.memos(),
            courses = store.courses(),
            timetable = parseSettings(store.timetableEntity()),
            occurrences = store.allOccurrences()
        )
    }.getOrElse { StoreData(readable = false) }

    private fun currentZone(): ZoneId =
        runCatching { zoneProvider() }.getOrDefault(ZoneId.systemDefault())

    private fun nowMillis(): Long =
        runCatching { nowProvider() }.getOrDefault(System.currentTimeMillis())

    private fun nanoTime(): Long =
        runCatching { nanoProvider() }.getOrDefault(System.nanoTime())

    private fun saveStateLocked() {
        runCatching { stateStore.save(state) }
    }

    /**
     * 发布一张新卡：先写盘再进内存（只在 EDT 调用）。
     *
     * 先写盘保证「能看到卡」就意味着「卡已持久化」：紧接着退出 / 崩溃也能恢复。
     * 已经退出时只留在磁盘上，下次启动恢复，不再改内存 / 弹窗。
     */
    private fun publishCard(card: ReminderCardUi) {
        if (!prefs.enabled) return
        val existing = cards.toList().filterNot { it.id == card.id }
        runCatching { cardStore.save(existing + card) }
        if (!closed) cards.add(card)
    }

    /**
     * 恢复 `reminder-cards.json` 里上次退出时还没处理的卡。
     *
     * - 总开关关着：不恢复，并清空持久化文件；
     * - 只恢复分类仍启用、类型已知的非 TEST 卡，保持原 id / 字段 / 顺序；
     * - 分类启用后还要用与到点投递同源的 [ReminderPlanner.validate] 复验实体：
     *   已删除 / 已完成 / 已停用 / 改期失效 / 已打卡 / 课程已删等陈旧卡不再恢复到可见状态，
     *   并随过滤结果一起从磁盘清掉；仍有效的卡原样恢复（含 canSnooze / 动作 / 打开等字段）；
     * - 读库暂时失败（[StoreData.readable] = false）或校验本身异常时保守保留，留给下次启动再验，
     *   绝不因一次 DB 异常删掉可能有效的卡；
     * - [cardIds] 抬到最大 id，避免新卡撞号；
     * - 不重新 onNotify / 播提示音：这些提醒退出前已经投递过。
     */
    private fun restoreCardsLocked(now: Long, zone: ZoneId, data: StoreData) {
        val persisted = cardStore.load()
        if (persisted.isEmpty()) return
        if (!prefs.enabled) {
            cardStore.clear()
            return
        }
        val restored = persisted.filter { card ->
            if (card.type == TEST_TYPE) return@filter false
            val type = ReminderType.entries.firstOrNull { it.name == card.type } ?: return@filter false
            if (!prefs.enabled(type)) return@filter false
            if (!data.readable) return@filter true
            restoredCardStillValid(card, type, now, zone, data)
        }
        if (restored.isEmpty()) {
            cardStore.clear()
            return
        }
        cardIds.updateAndGet { current -> maxOf(current, restored.maxOf { it.id }) }
        runOnEdt {
            // 先落盘过滤后的结果（被关闭 / 未知类型 / 已失效的卡随之移除），再发布到 UI。
            runCatching { cardStore.save(restored) }
            restored.forEach { card ->
                if (cards.none { it.id == card.id }) cards.add(card)
            }
        }
    }

    /**
     * 用当前 Store 快照复验一张待恢复的卡，语义与到点投递的 validate 同源。
     *
     * 卡片是投递成功后才落盘的；若系统时钟被往回调，`now` 可能早于卡片的投递时刻。
     * 此时放宽「必须已经到点」这一条（[ReminderPlanner.validate] 的 requireDue=false），
     * 避免把「已经响过、只是现在看起来还没到点」的有效卡误判为未来提醒而删掉；
     * 实体已删除 / 已完成 / 已停用 / 期次已失效等身份校验仍然照常执行。
     * 时钟正常（createdAt <= now）时保持原有严格语义，改期到未来的旧卡照样丢弃。
     */
    private fun restoredCardStillValid(
        card: ReminderCardUi,
        type: ReminderType,
        now: Long,
        zone: ZoneId,
        data: StoreData
    ): Boolean {
        val spec = ReminderSpec(
            type = type,
            refId = card.refId,
            triggerAt = card.createdAt,
            strength = prefs.strength(type),
            title = card.title,
            body = card.body,
            slot = card.slot,
            occurrenceDay = card.occurrenceDay,
            occurrenceTaskUuid = card.occurrenceTaskUuid
        )
        // 时钟被往回调过才放宽；旧卡没有 createdAt（0）时按正常时钟严格校验。
        val clockRolledBack = card.createdAt > now
        val result = runCatching {
            ReminderPlanner.validate(
                spec, now, zone,
                data.tasks, data.habits, data.habitLogs, data.memos,
                prefs, courses = data.courses, occurrences = data.occurrences,
                requireDue = !clockRolledBack
            )
        }
        // 明确返回 null = 数据已变，确定无效；抛异常 = 暂时无法验证，保守保留。
        return result.getOrNull() != null || result.isFailure
    }

    /**
     * 启动时补投「退出期间已经到期」的稍后提醒。
     *
     * 首次 tick 的 [reconcileLocked] 会直接删掉过期 snooze；所以在它之前先处理：
     * 6 小时内、没记过 fired 水位、且现场校验仍有效的补投一次；太久 / 重复 / 失效的只删除。
     */
    private fun deliverExpiredSnoozesLocked(
        now: Long,
        zone: ZoneId,
        data: StoreData
    ): List<Delivery> {
        val expired = state.snoozes.filter { it.triggerAt <= now }.sortedBy { it.triggerAt }
        if (expired.isEmpty()) return emptyList()
        val out = mutableListOf<Delivery>()
        var stateChanged = false
        for (snooze in expired) {
            val spec = snooze.toSpec()
            val dedupKey = spec.snoozeDedupKey
            // 和休眠唤醒一致：超过 6 小时的不再补投，只丢弃。
            if (now - snooze.triggerAt > ReminderCatchUp.LOOKBACK_MILLIS) {
                state.removeSnooze(snooze.type, snooze.refId, snooze.occurrenceDay)
                stateChanged = true
                continue
            }
            // 已经投递过（fired 水位相同）→ 不重复。
            if (state.firedValue(dedupKey) == snooze.triggerAt.toString()) {
                state.removeSnooze(snooze.type, snooze.refId, snooze.occurrenceDay)
                stateChanged = true
                continue
            }
            val validated = runCatching {
                ReminderPlanner.validate(
                    spec, now, zone,
                    data.tasks, data.habits, data.habitLogs, data.memos,
                    prefs, courses = data.courses, occurrences = data.occurrences
                )
            }.getOrNull()
            if (validated == null || !prefs.enabled(validated.type)) {
                state.removeSnooze(snooze.type, snooze.refId, snooze.occurrenceDay)
                stateChanged = true
                continue
            }
            val strength = runCatching {
                ReminderPlanner.effectiveStrength(validated.type, prefs, now, zone)
            }.getOrDefault(ReminderStrength.NOTIFICATION)
            // 成功投递前再确认一次水位（同一实体理论上只有一条稍后）。
            if (state.firedValue(dedupKey) == snooze.triggerAt.toString()) {
                state.removeSnooze(snooze.type, snooze.refId, snooze.occurrenceDay)
                stateChanged = true
                continue
            }
            state.markFired(dedupKey, snooze.triggerAt.toString())
            state.removeSnooze(snooze.type, snooze.refId, snooze.occurrenceDay)
            if (snooze.type == ReminderType.TASK || snooze.type == ReminderType.MEMO) {
                state.markFired(
                    spec.firedKey(false),
                    validated.triggerAt.toString()
                )
            }
            stateChanged = true
            out += Delivery(validated, strength, now)
        }
        if (stateChanged) saveStateLocked()
        return out
    }

    /** 已在 EDT 直接执行，否则投递过去；回调异常不外泄。 */
    private fun runOnEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) {
            runCatching(block)
        } else {
            SwingUtilities.invokeLater { runCatching(block) }
        }
    }

    /** 移除卡片；没有闹铃卡了就停声。只在 EDT 调用。 */
    private fun removeCard(card: ReminderCardUi) {
        // 先写盘再移除：看到卡片消失时，磁盘上也不会再残留它（崩溃重启不会复活已处理的卡）。
        val remaining = cards.toList().filterNot { it.id == card.id }
        runCatching {
            if (!prefs.enabled) cardStore.clear() else cardStore.save(remaining)
        }
        cards.removeAll { it.id == card.id }
        if (cards.none { it.strength == ReminderStrength.ALARM.name }) {
            runCatching { Chime.stopReminder() }
        }
    }
}
