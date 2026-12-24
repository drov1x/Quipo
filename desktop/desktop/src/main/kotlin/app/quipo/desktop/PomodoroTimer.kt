package app.quipo.desktop

import app.quipo.core.PomodoroContribution
import app.quipo.core.PomodoroIds
import app.quipo.core.Store
import app.quipo.sync.Json
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 一轮自然完成的工作轮（交给结算方写库；字段顺序见 F04 同步设计 §2.1）。 */
data class PomodoroCompletedWork(
    val taskUuid: String?,
    val minutes: Int,
    val startedAt: Long,
    val workUid: String,
    val origin: String,
    val epochDay: Long,
    val minuteOfDay: Int,
    val tzOffsetMinutes: Int
)

/**
 * 单调经过时间：倒计时以单调时钟为准，不受系统墙钟调整影响。
 *
 * 系统休眠/挂起时部分平台的单调时钟不前进，而墙钟前进；当墙钟比单调多出
 * 超过 [SUSPEND_THRESHOLD_MS] 时按“休眠”计入真实经过（普通 NTP 校时远小于该阈值）。
 * 两种时钟都可注入，测试不依赖真实时间。
 */
class ElapsedClock(
    private val wall: () -> Long = System::currentTimeMillis,
    private val mono: () -> Long = { System.nanoTime() / 1_000_000L },
    private val suspendThresholdMs: Long = 30_000L
) {
    private var lastWall = wall()
    private var lastMono = mono()
    private var total = 0L

    /** 自上一步以来（累计）的经过毫秒，永不倒退。 */
    fun elapsedMs(): Long {
        val w = wall()
        val m = mono()
        val dw = w - lastWall
        val dm = m - lastMono
        lastWall = w
        lastMono = m
        val delta = if (dw > dm + suspendThresholdMs) dw else dm
        total += delta.coerceAtLeast(0L)
        return total
    }

    /** 以“当前时刻”为新的零点重启测量（不重置累计值）。 */
    fun rebase() {
        lastWall = wall()
        lastMono = mono()
    }
}

/** 时长档位（Q1，与 Android 一致）。 */
object PomodoroDurations {
    val WORK = listOf(20, 25, 30, 35, 40, 45, 50)
    val BREAK = listOf(5, 10, 15)
    const val WORK_DEFAULT = 25
    const val BREAK_DEFAULT = 5

    fun normalizeWork(minutes: Int): Int = WORK.minByOrNull { kotlin.math.abs(it - minutes) } ?: WORK_DEFAULT
    fun normalizeBreak(minutes: Int): Int = BREAK.minByOrNull { kotlin.math.abs(it - minutes) } ?: BREAK_DEFAULT
    fun longBreak(breakMinutes: Int): Int = normalizeBreak(breakMinutes) * 3
}

/**
 * 可测试的番茄计时引擎（状态机 + 持久化 + 幂等结算）。
 *
 * 关键契约：
 * - 倒计时按单调经过时间；墙钟只用于 `startedAt` / 来源本地日归属。
 * - 每轮 WORK 真正开始时生成 `workUid` 并刷新 `startedAt`（修旧代码多轮不刷新）。
 * - 暂停/阶段/剩余持久化；进程重启后**保持暂停**在最后检查点，绝不把离开期间已过点补记为完成。
 * - 自然完成优先结算成功再推进状态；失败保留可重试状态，重复 tick/恢复/重试不双记。
 * - WORK 运行/暂停期间任务绑定冻结（Q4）。
 */
class PomodoroEngine(
    private val store: Store,
    private val onCompleted: (PomodoroCompletedWork) -> Boolean,
    private val onPhaseDone: ((longBreakNext: Boolean) -> Boolean)? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    private val elapsed: ElapsedClock = ElapsedClock(),
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val origin: () -> String = { store.deviceId() },
    private val persistEnabled: Boolean = true
) {
    /** 兼容旧的尾随 lambda 调用。 */
    constructor(
        store: Store,
        onCompleted: (taskUuid: String?, minutes: Int, startedAt: Long) -> Unit
    ) : this(store, { work ->
        onCompleted(work.taskUuid, work.minutes, work.startedAt)
        true
    }, null)

    var phase by mutableStateOf(PomoPhase.IDLE); private set
    var running by mutableStateOf(false); private set
    var rounds by mutableStateOf(0); private set
    var taskUuid by mutableStateOf<String?>(null); private set
    var workMinutes by mutableStateOf(PomodoroDurations.WORK_DEFAULT); private set
    var breakMinutes by mutableStateOf(PomodoroDurations.BREAK_DEFAULT); private set
    var nowMs by mutableStateOf(clock()); private set

    /** 本轮 WORK 的稳定幂等键（只在自然完成/重置/跳过时清除）。 */
    var workUid by mutableStateOf<String?>(null); private set

    /** 最近一次阶段转换的应用内可见状态（提醒关闭时也有明确反馈，不冒充响铃）。 */
    var lastTransition by mutableStateOf<String?>(null); private set

    var longBreakMinutes = PomodoroDurations.longBreak(PomodoroDurations.BREAK_DEFAULT); private set
    var startedAt = 0L; private set
    var startEpochDay: Long? = null; private set
    var startMinuteOfDay: Int? = null; private set
    var startTzOffsetMinutes: Int? = null; private set

    /** 已到点但结算失败：保留 workUid/归属，下一 tick 重试。 */
    private var pendingSettlement = false
    private var settleBackoffMs = 0L
    private var lastSettleAttempt = Long.MIN_VALUE
    /** 本轮 WORK 开始时的设定时长：运行中改时长只影响下一轮，结算仍记本轮真实设定。 */
    private var activeWorkMinutes = 0
    private var pausedMs by mutableStateOf(PomodoroDurations.WORK_DEFAULT * 60_000L)
    private var lastPersistedSecond = -1L
    private var lastElapsed = 0L

    init {
        restore()
    }

    val totalSeconds: Int
        get() = when (phase) {
            PomoPhase.IDLE -> workMinutes * 60
            PomoPhase.WORK -> (if (activeWorkMinutes > 0) activeWorkMinutes else workMinutes) * 60
            PomoPhase.SHORT -> breakMinutes * 60
            PomoPhase.LONG -> longBreakMinutes * 60
        }

    val remainingMs: Long
        get() = if (running) {
            (pausedMs - (elapsed.elapsedMs() - lastElapsed)).coerceAtLeast(0L)
        } else pausedMs

    val remainingSeconds: Int
        get() = ((remainingMs + 999) / 1000).toInt()

    val progress: Float
        get() = (1f - remainingMs.toFloat() / (totalSeconds * 1000f)).coerceIn(0f, 1f)

    val primaryLabel: String
        get() = PomodoroUi.primaryActionLabel(phase, running)

    /** 任务选择器是否可用：WORK 运行/暂停期间冻结（Q4）。 */
    val canChangeTask: Boolean
        get() = phase != PomoPhase.WORK

    /** 有到点未结算的工作轮时不允许跳过/重置把它丢掉（V7）。 */
    val canDiscard: Boolean
        get() = !pendingSettlement

    /** 跳过与重置的可用性：非 IDLE 且没有待结算轮次。 */
    val canSkip: Boolean
        get() = PomodoroUi.canSkip(phase, canDiscard)

    fun tick() {
        nowMs = clock()
        if (pendingSettlement) {
            // 退避重试：避免持久性 DB 错误时每 200ms 空转（V8）。
            if (lastSettleAttempt == Long.MIN_VALUE || clock() - lastSettleAttempt >= settleBackoffMs) trySettle()
            return
        }
        if (running) {
            val remaining = remainingMs
            if (remaining <= 0) {
                complete()
            } else {
                // 秒级检查点：只按整秒变化落盘，避免每 200ms 写一次。
                val sec = (remaining + 999) / 1000
                if (sec != lastPersistedSecond) {
                    lastPersistedSecond = sec
                    // 把“当前剩余”写成新的检查点基准，重启后停在最后保存的剩余。
                    pausedMs = remaining
                    lastElapsed = elapsed.elapsedMs()
                    elapsed.rebase()
                    persist()
                }
            }
        }
    }

    fun start() {
        if (running) return
        if (pendingSettlement) {
            trySettle()
            return
        }
        if (phase == PomoPhase.IDLE) beginWork()
        if (phase == PomoPhase.WORK && workUid == null) beginWork()
        running = true
        lastElapsed = elapsed.elapsedMs()
        elapsed.rebase()
        lastPersistedSecond = -1
        nowMs = clock()
        persist()
    }

    fun pause() {
        if (!running) return
        pausedMs = remainingMs
        running = false
        nowMs = clock()
        persist()
    }

    fun toggle() = if (running) pause() else start()

    fun reset() {
        if (!canDiscard) {
            lastTransition = "上一轮尚未结算，请稍候重试"
            persist()
            return
        }
        running = false
        phase = PomoPhase.IDLE
        rounds = 0
        pausedMs = workMinutes * 60_000L
        activeWorkMinutes = 0
        workUid = null
        pendingSettlement = false
        clearWorkOrigin()
        lastTransition = "已重置"
        nowMs = clock()
        elapsed.rebase()
        persist()
    }

    /** 跳过：进入下一阶段但不计入完成数、不结算（与 Android 同语义）。 */
    fun skip() {
        if (!canDiscard) {
            lastTransition = "上一轮尚未结算，请稍候重试"
            persist()
            return
        }
        running = false
        if (phase == PomoPhase.WORK) {
            workUid = null
            activeWorkMinutes = 0
        }
        pendingSettlement = false
        clearWorkOrigin()
        phase = when (phase) {
            PomoPhase.WORK -> PomoPhase.SHORT
            PomoPhase.SHORT, PomoPhase.LONG -> PomoPhase.WORK
            PomoPhase.IDLE -> PomoPhase.IDLE
        }
        pausedMs = when (phase) {
            PomoPhase.SHORT -> breakMinutes * 60_000L
            PomoPhase.LONG -> longBreakMinutes * 60_000L
            else -> workMinutes * 60_000L
        }
        lastTransition = if (phase == PomoPhase.WORK) "已跳过休息" else "已跳过专注"
        nowMs = clock()
        elapsed.rebase()
        persist()
    }

    /**
     * 选择/解绑任务。WORK 期间冻结，返回 false 且不改绑定（UI 应禁用选择器）。
     */
    fun selectTask(id: String?): Boolean {
        if (!canChangeTask) return false
        taskUuid = id
        persist()
        return true
    }

    fun changeWorkMinutes(minutes: Int) {
        workMinutes = PomodoroDurations.normalizeWork(minutes)
        if (phase == PomoPhase.IDLE && !running) pausedMs = workMinutes * 60_000L
        persist()
    }

    fun changeBreakMinutes(minutes: Int) {
        breakMinutes = PomodoroDurations.normalizeBreak(minutes)
        longBreakMinutes = PomodoroDurations.longBreak(breakMinutes)
        if (phase == PomoPhase.SHORT && !running) pausedMs = breakMinutes * 60_000L
        if (phase == PomoPhase.LONG && !running) pausedMs = longBreakMinutes * 60_000L
        persist()
    }

    /** 真正退出前调用：把当前剩余落成检查点；下次启动按暂停恢复，不补记。 */
    fun saveBeforeExit() {
        if (running) {
            pausedMs = remainingMs
            running = false
        }
        persist()
    }

    // ---------------- 内部状态机 ----------------

    private fun beginWork() {
        phase = PomoPhase.WORK
        activeWorkMinutes = workMinutes
        val now = clock()
        startedAt = now
        val zoned = Instant.ofEpochMilli(now).atZone(zone())
        startEpochDay = zoned.toLocalDate().toEpochDay()
        startMinuteOfDay = zoned.hour * 60 + zoned.minute
        startTzOffsetMinutes = zoned.offset.totalSeconds / 60
        val origin8 = PomodoroIds.normalizeOrigin(origin()) ?: "00000000"
        workUid = PomodoroIds.newWorkUid()
        pendingSettlement = false
        pausedMs = workMinutes * 60_000L
        lastPersistedSecond = -1
        lastTransition = "专注开始"
        // 记录本轮来源，结算时用同一 origin（配对变化不影响）。
        workOrigin = origin8
    }

    private var workOrigin: String? = null

    private fun clearWorkOrigin() {
        startEpochDay = null
        startMinuteOfDay = null
        startTzOffsetMinutes = null
        workOrigin = null
    }

    private fun complete() {
        when (phase) {
            PomoPhase.WORK -> {
                pendingSettlement = true
                running = false
                pausedMs = 0
                trySettle()
            }

            PomoPhase.SHORT, PomoPhase.LONG -> {
                val longBreakNext = false
                val handled = onPhaseDone?.invoke(longBreakNext) ?: run {
                    Chime.phaseDone(longBreakNext); true
                }
                lastTransition = if (handled) "休息结束" else "休息结束（提醒未送达）"
                phase = PomoPhase.WORK
                running = false
                pausedMs = workMinutes * 60_000L
                clearWorkOrigin()
                elapsed.rebase()
                persist()
            }

            PomoPhase.IDLE -> Unit
        }
    }

    /** 结算当前待处理工作轮；成功才推进到休息并清 workUid。 */
    private fun trySettle() {
        lastSettleAttempt = clock()
        val uid = workUid
        val day = startEpochDay
        val minute = startMinuteOfDay
        val offset = startTzOffsetMinutes
        if (uid == null || day == null || minute == null || offset == null) {
            // 快照不完整：不猜测归属，保持待重试，避免错误记完成。
            running = false
            persist()
            return
        }
        val completed = PomodoroCompletedWork(
            taskUuid = taskUuid,
            minutes = activeWorkMinutes.takeIf { it > 0 } ?: workMinutes,
            startedAt = startedAt,
            workUid = uid,
            origin = workOrigin ?: PomodoroIds.normalizeOrigin(origin()) ?: "00000000",
            epochDay = day,
            minuteOfDay = minute,
            tzOffsetMinutes = offset
        )
        val settled = runCatching { onCompleted(completed) }.getOrDefault(false)
        if (!settled) {
            // 保留 workUid 与归属，下个 tick 重试；不推进轮次/阶段。
            pendingSettlement = true
            running = false
            settleBackoffMs = if (settleBackoffMs <= 0) 1_000L else (settleBackoffMs * 2).coerceAtMost(30_000L)
            persist()
            return
        }
        settleBackoffMs = 0L
        lastSettleAttempt = Long.MIN_VALUE
        pendingSettlement = false
        workUid = null
        activeWorkMinutes = 0
        clearWorkOrigin()
        rounds += 1
        val long = rounds % ROUNDS_BEFORE_LONG == 0
        val notified = onPhaseDone?.invoke(long) ?: run {
            Chime.phaseDone(long)
            true
        }
        lastTransition = when {
            notified && long -> "专注完成，进入长休息"
            notified -> "专注完成，进入短休息"
            long -> "专注完成，进入长休息（番茄提醒已关闭）"
            else -> "专注完成，进入短休息（番茄提醒已关闭）"
        }
        phase = if (long) PomoPhase.LONG else PomoPhase.SHORT
        pausedMs = (if (long) longBreakMinutes else breakMinutes) * 60_000L
        running = true
        lastElapsed = elapsed.elapsedMs()
        elapsed.rebase()
        lastPersistedSecond = -1
        nowMs = clock()
        persist()
    }

    // ---------------- 持久化 ----------------

    private fun persist() {
        if (!persistEnabled) return
        val data = linkedMapOf<String, Any?>(
            "version" to 2L,
            "phase" to phase.name,
            "running" to running,
            "pausedMs" to pausedMs,
            "rounds" to rounds,
            "task" to taskUuid,
            "work" to workMinutes,
            "break" to breakMinutes,
            "long" to longBreakMinutes,
            "startedAt" to startedAt,
            "activeWork" to activeWorkMinutes,
            "workUid" to workUid,
            "startEpochDay" to startEpochDay,
            "startMinuteOfDay" to startMinuteOfDay?.toLong(),
            "startTzOffsetMinutes" to startTzOffsetMinutes?.toLong(),
            "workOrigin" to workOrigin,
            "pendingSettlement" to pendingSettlement,
            "lastTransition" to lastTransition
        )
        runCatching { store.setMeta(POMO_STATE_KEY, Json.write(data)) }
    }

    private fun restore() {
        val raw = runCatching { store.getMeta(POMO_STATE_KEY) }.getOrNull() ?: return
        val map = runCatching { Json.parseObject(raw) }.getOrNull() ?: return

        (map["work"] as? Number)?.let { workMinutes = PomodoroDurations.normalizeWork(it.toInt()) }
        (map["break"] as? Number)?.let { breakMinutes = PomodoroDurations.normalizeBreak(it.toInt()) }
        // Q1：长休恒等于短休×3（旧快照里固定的 15 也按此修正）。
        longBreakMinutes = PomodoroDurations.longBreak(breakMinutes)
        (map["rounds"] as? Number)?.let { rounds = it.toInt().coerceAtLeast(0) }
        taskUuid = map["task"] as? String
        startedAt = (map["startedAt"] as? Number)?.toLong() ?: 0L
        activeWorkMinutes = (map["activeWork"] as? Number)?.toInt() ?: 0
        workUid = (map["workUid"] as? String)?.takeIf { PomodoroIds.isValidUid(it) }
        startEpochDay = (map["startEpochDay"] as? Number)?.toLong()
        startMinuteOfDay = (map["startMinuteOfDay"] as? Number)?.toInt()
        startTzOffsetMinutes = (map["startTzOffsetMinutes"] as? Number)?.toInt()
        workOrigin = (map["workOrigin"] as? String)?.let { PomodoroIds.normalizeOrigin(it) }
        pendingSettlement = map["pendingSettlement"] as? Boolean ?: false
        lastTransition = map["lastTransition"] as? String

        val savedPhase = runCatching {
            PomoPhase.valueOf(map["phase"] as? String ?: "IDLE")
        }.getOrDefault(PomoPhase.IDLE)
        val savedEnds = (map["endsAt"] as? Number)?.toLong() ?: 0L
        val savedPaused = (map["pausedMs"] as? Number)?.toLong() ?: -1L
        val wasRunning = map["running"] as? Boolean ?: false

        phase = savedPhase
        elapsed.rebase()
        if (savedPhase == PomoPhase.IDLE) {
            pausedMs = workMinutes * 60_000L
            running = false
            return
        }
        val now = clock()
        // Q2/Q3：重启后一律恢复为暂停，停在最后保存的剩余。绝不因为离开期间已过点而补记完成。
        val conservative = if (wasRunning && savedEnds > 0) {
            (savedEnds - now).coerceAtLeast(0L)
        } else Long.MAX_VALUE
        val savedRemaining = if (savedPaused >= 0) minOf(savedPaused, conservative) else conservative.coerceAtMost(
            when (savedPhase) {
                PomoPhase.WORK -> workMinutes * 60_000L
                PomoPhase.SHORT -> breakMinutes * 60_000L
                else -> longBreakMinutes * 60_000L
            }
        )
        pausedMs = if (savedRemaining == Long.MAX_VALUE) {
            when (savedPhase) {
                PomoPhase.WORK -> workMinutes * 60_000L
                PomoPhase.SHORT -> breakMinutes * 60_000L
                else -> longBreakMinutes * 60_000L
            }
        } else savedRemaining
        running = false
        if (wasRunning) lastTransition = "已从上次退出恢复（暂停）"
        if (savedPhase == PomoPhase.WORK) {
            // V5：旧 v1 快照没有 workUid 时生成确定性兜底 ID，保留剩余继续；
            // 并尽量用 startedAt 补齐来源归属（不是用“现在”重算）。
            if (workUid == null) {
                workUid = PomodoroIds.fallbackWorkUid(startedAt, (pausedMs + 999) / 1000, taskUuid)
            }
            if (startEpochDay == null && startedAt > 0) {
                val zoned = Instant.ofEpochMilli(startedAt).atZone(zone())
                startEpochDay = zoned.toLocalDate().toEpochDay()
                startMinuteOfDay = zoned.hour * 60 + zoned.minute
                startTzOffsetMinutes = zoned.offset.totalSeconds / 60
            }
            if (workOrigin == null) workOrigin = PomodoroIds.normalizeOrigin(origin())
            persist()
        }
        nowMs = now
    }

    companion object {
        const val POMO_STATE_KEY = "pomo_state"
    }
}
