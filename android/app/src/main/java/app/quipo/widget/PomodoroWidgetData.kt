package app.quipo.widget

import app.quipo.domain.DateLabels
import app.quipo.domain.PomodoroPhase

/**
 * 番茄钟小组件的内容模型与纯映射。
 *
 * 数据来源（两类，都是只读）：
 * - [PomodoroRunSnapshot]：`PomodoroRunStore.load(context)` 的持久化运行快照（phase / endAt / taskId / 轮数）。
 *   进程被杀后它还在，所以运行中的倒计时以它为准；
 * - [PomodoroLiveSnapshot]：`PomodoroWidgetState` 里进程内的实时状态。运行快照本身已带
 *   paused/remainingSeconds（暂停时保留，见 `ScheduleViewModel.syncPomodoroRun`），进程内状态用于
 *   快照尚未落盘/已清空的瞬时显示。
 */
data class PomodoroRunSnapshot(
    val isWork: Boolean,
    val endAt: Long,
    val taskId: Long?,
    val completedWorkRounds: Int,
    /** 暂停态：显示静态剩余时间，不启动 Chronometer。 */
    val paused: Boolean = false,
    /** 暂停时的剩余秒数（运行中为 0，以 endAt 为准）。 */
    val remainingSeconds: Int = 0
)

data class PomodoroLiveSnapshot(
    val phase: PomodoroPhase,
    val running: Boolean,
    val remainingSeconds: Int,
    val taskId: Long?
)

enum class PomodoroWidgetPhase {
    IDLE,
    WORK,
    SHORT_BREAK,
    LONG_BREAK,
    PAUSED,
    FINISHED
}

data class PomodoroWidgetUi(
    val phase: PomodoroWidgetPhase,
    /** 运行中：Chronometer 的 base（elapsedRealtime 基准），由系统自己走秒；否则 null。 */
    val chronometerBase: Long?,
    /** 非运行中：静态剩余时间 mm:ss；运行中为 null。 */
    val remainingText: String?,
    val taskTitle: String?,
    val completedWorkRounds: Int,
    /**
     * 当前阶段已经过去的比例（0..1），给进度环用：
     * 未开始 = 0，运行/暂停按「已过 / 阶段总时长」，已结束 = 1。
     */
    val progress: Float
) {
    /** 环上进度对应的扫过角度（0..360），从 12 点方向顺时针。 */
    val progressSweepDegrees: Float get() = 360f * progress.coerceIn(0f, 1f)
}

object PomodoroWidget {

    /**
     * @param nowMillis 当前墙钟时间，用来判断 run 是否到点。
     * @param elapsedRealtime `SystemClock.elapsedRealtime()`：Chronometer 的 base 必须用它做基准。
     * @param taskTitles taskId → 标题（Provider 从库里查好传进来，纯函数不碰 Room）。
     */
    fun resolve(
        run: PomodoroRunSnapshot?,
        live: PomodoroLiveSnapshot?,
        nowMillis: Long,
        elapsedRealtime: Long,
        workMinutes: Int,
        breakMinutes: Int,
        taskTitles: Map<Long, String> = emptyMap()
    ): PomodoroWidgetUi {
        val workSeconds = workMinutes * 60
        val breakSeconds = breakMinutes * 60
        val longBreakSeconds = breakSeconds * 3

        // 1) 持久化快照优先：进程被杀/重启后仍能显示正确的倒计时
        if (run != null) {
            val title = run.taskId?.let { taskTitles[it] }
            if (run.paused) {
                val phase = when {
                    run.isWork -> PomodoroWidgetPhase.WORK
                    run.completedWorkRounds > 0 &&
                        run.completedWorkRounds % ROUNDS_BEFORE_LONG_BREAK == 0 -> PomodoroWidgetPhase.LONG_BREAK
                    else -> PomodoroWidgetPhase.SHORT_BREAK
                }
                val total = phaseSeconds(phase, workSeconds, breakSeconds, longBreakSeconds)
                val remaining = run.remainingSeconds.coerceAtLeast(0)
                return PomodoroWidgetUi(
                    phase = PomodoroWidgetPhase.PAUSED,
                    chronometerBase = null,
                    remainingText = DateLabels.timerText(remaining),
                    taskTitle = title,
                    completedWorkRounds = run.completedWorkRounds,
                    progress = elapsedRatio(total, remaining)
                )
            }
            if (run.endAt > nowMillis) {
                val phase = when {
                    run.isWork -> PomodoroWidgetPhase.WORK
                    run.completedWorkRounds > 0 &&
                        run.completedWorkRounds % ROUNDS_BEFORE_LONG_BREAK == 0 -> PomodoroWidgetPhase.LONG_BREAK
                    else -> PomodoroWidgetPhase.SHORT_BREAK
                }
                val total = phaseSeconds(phase, workSeconds, breakSeconds, longBreakSeconds)
                val remaining = ((run.endAt - nowMillis) / 1000L).toInt().coerceAtLeast(0)
                return PomodoroWidgetUi(
                    phase = phase,
                    chronometerBase = elapsedRealtime + (run.endAt - nowMillis),
                    remainingText = null,
                    taskTitle = title,
                    completedWorkRounds = run.completedWorkRounds,
                    progress = elapsedRatio(total, remaining)
                )
            }
            // 已到点但还没被结算：先显示 00:00，下一次刷新（结算路径会触发）切到下一阶段
            return PomodoroWidgetUi(
                phase = PomodoroWidgetPhase.FINISHED,
                chronometerBase = null,
                remainingText = DateLabels.timerText(0),
                taskTitle = title,
                completedWorkRounds = run.completedWorkRounds,
                progress = 1f
            )
        }

        // 2) 没有 run：用进程内实时状态区分「已暂停 / 准备开始」
        if (live != null && live.phase != PomodoroPhase.IDLE) {
            val totalSeconds = livePhaseSeconds(live.phase, workSeconds, breakSeconds, longBreakSeconds)
            val remaining = live.remainingSeconds.coerceAtLeast(0)
            // 剩余时间比整段短 = 中途停下的「已暂停」；否则是刚切到下一阶段的「准备开始」
            val paused = !live.running && remaining < totalSeconds
            val phase = when {
                paused -> PomodoroWidgetPhase.PAUSED
                live.phase == PomodoroPhase.WORK -> PomodoroWidgetPhase.WORK
                live.phase == PomodoroPhase.SHORT_BREAK -> PomodoroWidgetPhase.SHORT_BREAK
                else -> PomodoroWidgetPhase.LONG_BREAK
            }
            return PomodoroWidgetUi(
                phase = phase,
                chronometerBase = null,
                remainingText = DateLabels.timerText(remaining),
                taskTitle = live.taskId?.let { taskTitles[it] },
                completedWorkRounds = 0,
                progress = elapsedRatio(totalSeconds, remaining)
            )
        }

        // 3) 什么都没在跑
        return PomodoroWidgetUi(
            phase = PomodoroWidgetPhase.IDLE,
            chronometerBase = null,
            remainingText = DateLabels.timerText(workSeconds),
            taskTitle = null,
            completedWorkRounds = 0,
            progress = 0f
        )
    }

    /** 阶段总时长（秒）：与 App 的番茄设置一致，长休息是休息时长的 3 倍。 */
    fun phaseSeconds(
        phase: PomodoroWidgetPhase,
        workSeconds: Int,
        breakSeconds: Int,
        longBreakSeconds: Int
    ): Int = when (phase) {
        PomodoroWidgetPhase.WORK -> workSeconds
        PomodoroWidgetPhase.SHORT_BREAK -> breakSeconds
        PomodoroWidgetPhase.LONG_BREAK -> longBreakSeconds
        PomodoroWidgetPhase.IDLE, PomodoroWidgetPhase.PAUSED, PomodoroWidgetPhase.FINISHED -> 0
    }

    private fun livePhaseSeconds(
        phase: PomodoroPhase,
        workSeconds: Int,
        breakSeconds: Int,
        longBreakSeconds: Int
    ): Int = when (phase) {
        PomodoroPhase.WORK -> workSeconds
        PomodoroPhase.SHORT_BREAK -> breakSeconds
        PomodoroPhase.LONG_BREAK -> longBreakSeconds
        PomodoroPhase.IDLE -> workSeconds
    }

    /** 已过比例：剩余 >= 总时长时是 0，剩余 <= 0 时是 1。 */
    fun elapsedRatio(totalSeconds: Int, remainingSeconds: Int): Float {
        if (totalSeconds <= 0) return 0f
        return (1f - remainingSeconds.toFloat() / totalSeconds).coerceIn(0f, 1f)
    }

    /** 与 PomodoroState.ROUNDS_BEFORE_LONG_BREAK 一致。 */
    private const val ROUNDS_BEFORE_LONG_BREAK = 4
}

/**
 * 番茄钟小组件的进程内实时状态（只用于显示，不参与计时/闹钟）。
 *
 * 由 `ScheduleViewModel.refreshWidgets()` 在每次番茄状态变化时写入；进程结束即消失。
 */
object PomodoroWidgetState {

    @Volatile
    var live: PomodoroLiveSnapshot? = null
        private set

    fun update(phase: PomodoroPhase, running: Boolean, remainingSeconds: Int, taskId: Long?) {
        live = PomodoroLiveSnapshot(
            phase = phase,
            running = running,
            remainingSeconds = remainingSeconds,
            taskId = taskId
        )
    }
}
