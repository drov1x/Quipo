package app.quipo.domain

/** 番茄钟所处的阶段。 */
enum class PomodoroPhase(val label: String) {
    IDLE("准备开始"),
    WORK("专注中"),
    SHORT_BREAK("短休息"),
    LONG_BREAK("长休息")
}

/**
 * 番茄钟状态；不可变，所有变化都通过 [PomodoroLogic] 产生新状态。
 *
 * 时长不是常量而是状态的一部分：用户可以在界面上把专注改成 30/40/50 分钟、
 * 休息改成 5/10/15 分钟，落到状态里才能保证「正在跑的这一轮」不受后续设置影响。
 */
data class PomodoroState(
    val phase: PomodoroPhase = PomodoroPhase.IDLE,
    val remainingSeconds: Int = WORK_SECONDS,
    val running: Boolean = false,
    val taskId: Long? = null,
    val completedWorkRounds: Int = 0,
    val workSeconds: Int = WORK_SECONDS,
    val shortBreakSeconds: Int = SHORT_BREAK_SECONDS,
    val longBreakSeconds: Int = LONG_BREAK_SECONDS,
    /**
     * 这一轮工作轮的稳定 uid（32 位小写 hex）：工作轮第一次运行时生成，
     * 暂停/恢复/切任务/进程重启都不变；结算成功、重置、跳过时清除。
     * 休息阶段没有工作 uid（为 null）。
     */
    val workUid: String? = null
) {
    val totalSeconds: Int
        get() = when (phase) {
            PomodoroPhase.WORK, PomodoroPhase.IDLE -> workSeconds
            PomodoroPhase.SHORT_BREAK -> shortBreakSeconds
            PomodoroPhase.LONG_BREAK -> longBreakSeconds
        }

    val progress: Float
        get() = if (totalSeconds <= 0) 0f
        else ((totalSeconds - remainingSeconds).toFloat() / totalSeconds).coerceIn(0f, 1f)

    val displayTime: String get() = DateLabels.timerText(remainingSeconds)

    /**
     * 能否切换本轮关联任务（Q4）：
     * - 专注运行或暂停时冻结当前轮绑定；
     * - 空闲、休息、或工作轮已走完（剩余 0）时可以改，自由专注/解除关联同样可用。
     */
    val canChangeTask: Boolean
        get() = phase != PomodoroPhase.WORK || remainingSeconds <= 0

    companion object {
        const val WORK_SECONDS = 25 * 60
        const val SHORT_BREAK_SECONDS = 5 * 60
        const val LONG_BREAK_SECONDS = 15 * 60
        const val ROUNDS_BEFORE_LONG_BREAK = 4
    }
}

/** 番茄钟状态机。纯函数，方便单元测试覆盖「计时结束 → 进入休息 → 回到专注」。 */
object PomodoroLogic {

    fun startFresh(
        taskId: Long?,
        workSeconds: Int = PomodoroState.WORK_SECONDS,
        shortBreakSeconds: Int = PomodoroState.SHORT_BREAK_SECONDS,
        longBreakSeconds: Int = PomodoroState.LONG_BREAK_SECONDS
    ): PomodoroState = PomodoroState(
        phase = PomodoroPhase.WORK,
        remainingSeconds = workSeconds,
        running = true,
        taskId = taskId,
        workSeconds = workSeconds,
        shortBreakSeconds = shortBreakSeconds,
        longBreakSeconds = longBreakSeconds
    )

    fun tick(state: PomodoroState): PomodoroState {
        if (!state.running) return state
        if (state.remainingSeconds > 1) return state.copy(remainingSeconds = state.remainingSeconds - 1)
        return transition(state)
    }

    fun transition(state: PomodoroState): PomodoroState = when (state.phase) {
        PomodoroPhase.WORK -> {
            val rounds = state.completedWorkRounds + 1
            val longBreak = rounds % PomodoroState.ROUNDS_BEFORE_LONG_BREAK == 0
            state.copy(
                phase = if (longBreak) PomodoroPhase.LONG_BREAK else PomodoroPhase.SHORT_BREAK,
                remainingSeconds = if (longBreak) state.longBreakSeconds else state.shortBreakSeconds,
                running = true,
                completedWorkRounds = rounds,
                // 工作轮已结算：下一轮重新生成
                workUid = null
            )
        }

        PomodoroPhase.SHORT_BREAK, PomodoroPhase.LONG_BREAK -> state.copy(
            phase = PomodoroPhase.WORK,
            remainingSeconds = state.workSeconds,
            running = false,
            workUid = null
        )

        PomodoroPhase.IDLE -> startFresh(
            state.taskId,
            state.workSeconds,
            state.shortBreakSeconds,
            state.longBreakSeconds
        )
    }

    fun pause(state: PomodoroState): PomodoroState = state.copy(running = false)

    fun resume(state: PomodoroState): PomodoroState =
        if (state.phase == PomodoroPhase.IDLE) {
            startFresh(state.taskId, state.workSeconds, state.shortBreakSeconds, state.longBreakSeconds)
        } else {
            state.copy(running = true)
        }

    fun reset(state: PomodoroState): PomodoroState = state.copy(
        phase = PomodoroPhase.IDLE,
        remainingSeconds = state.workSeconds,
        running = false,
        completedWorkRounds = 0,
        workUid = null
    )

    fun withTask(state: PomodoroState, taskId: Long?): PomodoroState = state.copy(taskId = taskId)

    /**
     * 任务完成事件是否应暂停当前番茄。
     *
     * 只对「运行中的工作轮 + 绑定任务正好是刚完成的任务」生效：
     * 休息、已暂停、未绑定或完成的是其它任务都不动。用 taskId 判断，不看任务的 done
     * （重复任务完成一期后任务行会镜像到下一期，done 可能仍为 false）。
     */
    fun shouldPauseForCompletedTask(
        state: PomodoroState,
        completedTaskIds: Set<Long>
    ): Boolean = state.running &&
        state.phase == PomodoroPhase.WORK &&
        state.taskId != null &&
        state.taskId in completedTaskIds

    /**
     * 本轮工作轮的真实开始时刻（P2-V3）：同一 workUid 内首次捕获后冻结，
     * 暂停/继续/重启都不推后；只有新一轮（没有已存值）才按「现在 - 已过秒数」估算。
     */
    fun workStartedAt(
        existingStartedAt: Long?,
        nowMillis: Long,
        workSeconds: Int,
        remainingSeconds: Int
    ): Long = existingStartedAt
        ?: (nowMillis - (workSeconds - remainingSeconds) * 1000L)

    /**
     * 能否跳过本轮：只要有活动轮次就可以，**与是否运行无关**。
     *
     * 运行和暂停都算活动轮次（用户 09:08 纠正：暂停中也可跳过）；
     * IDLE 没有可跳过的轮次，禁用。跳过后的结算/记录/阶段反馈/重置策略仍由 [skip] 决定，不在这里改。
     */
    fun canSkip(state: PomodoroState): Boolean = state.phase != PomodoroPhase.IDLE

    /**
     * 用户可见的阶段文案：**运行与暂停必须是两种说法**。
     *
     * 之前页头/表盘直接用 [PomodoroPhase.label]，暂停时仍写「专注中」，与按钮「继续」
     * 自相矛盾（F04 A03 / M-U04-01）。常驻通知也复用这里，避免两套口径漂移；
     * 通知的调度与开关仍由 F09 负责，不因文案复用而改变。
     */
    fun phaseText(phase: PomodoroPhase, running: Boolean): String = when (phase) {
        PomodoroPhase.IDLE -> "准备开始"
        PomodoroPhase.WORK -> if (running) "专注中" else "已暂停"
        PomodoroPhase.SHORT_BREAK -> if (running) "短休息" else "已暂停"
        PomodoroPhase.LONG_BREAK -> if (running) "长休息" else "已暂停"
    }

    fun phaseText(state: PomodoroState): String = phaseText(state.phase, state.running)

    /** 主按钮文案：空闲开始、运行暂停、暂停继续；继续时说明继续的是专注还是休息。 */
    fun primaryActionLabel(state: PomodoroState): String = when {
        state.phase == PomodoroPhase.IDLE -> "开始专注"
        state.running -> "暂停"
        state.phase == PomodoroPhase.WORK -> "继续专注"
        else -> "继续休息"
    }

    /** 有活动轮次（非 IDLE）时重置会丢弃当前进度，UI 需要二次确认。 */
    fun resetNeedsConfirm(state: PomodoroState): Boolean = state.phase != PomodoroPhase.IDLE

    /**
     * 阶段变化的轻量反馈文案（纯函数，便于测试）：没有值得提示的变化时返回 null。
     *
     * 只描述用户已经看到的状态变化，不参与状态机、不写库、不影响提醒调度：
     * - 工作轮自然走完（完成轮数 +1）→ 专注完成；
     * - 工作轮被跳过（轮数不变）→ 已跳过；
     * - 休息回到专注 → 准备下一轮；
     * - 非 IDLE → IDLE → 已重置。
     * 暂停/继续、换任务、每秒倒计时都不提示。
     */
    fun transitionMessage(previous: PomodoroState, current: PomodoroState): String? {
        if (current.phase == PomodoroPhase.IDLE && previous.phase != PomodoroPhase.IDLE) {
            return "已重置"
        }
        if (previous.phase == PomodoroPhase.WORK &&
            (current.phase == PomodoroPhase.SHORT_BREAK || current.phase == PomodoroPhase.LONG_BREAK)
        ) {
            return if (current.completedWorkRounds > previous.completedWorkRounds) {
                "专注完成，休息一下"
            } else {
                "已跳过本轮，进入休息"
            }
        }
        if ((previous.phase == PomodoroPhase.SHORT_BREAK || previous.phase == PomodoroPhase.LONG_BREAK) &&
            current.phase == PomodoroPhase.WORK
        ) {
            return "回到专注，准备开始下一轮"
        }
        return null
    }

    /**
     * 手动跳过：直接进入下一阶段，**不计入「本轮已完成」**。
     *
     * 和 [transition] 的区别就在这里：transition 是"跑完了一轮"，会累加完成数；
     * 跳过只是"这一轮我不做了"。之前用 transition 实现跳过，
     * 任何误触/连点都会把完成数刷上去，数据就失真了。
     */
    fun skip(state: PomodoroState): PomodoroState = when (state.phase) {
        PomodoroPhase.WORK -> state.copy(
            phase = PomodoroPhase.SHORT_BREAK,
            remainingSeconds = state.shortBreakSeconds,
            running = false,
            workUid = null
        )

        PomodoroPhase.SHORT_BREAK, PomodoroPhase.LONG_BREAK -> state.copy(
            phase = PomodoroPhase.WORK,
            remainingSeconds = state.workSeconds,
            running = false,
            workUid = null
        )

        PomodoroPhase.IDLE -> state
    }

    /** 修改时长设置：未开始（IDLE）时同步把剩余时间重置，运行中只改后续阶段。 */
    fun withDurations(
        state: PomodoroState,
        workSeconds: Int,
        shortBreakSeconds: Int,
        longBreakSeconds: Int
    ): PomodoroState {
        val updated = state.copy(
            workSeconds = workSeconds,
            shortBreakSeconds = shortBreakSeconds,
            longBreakSeconds = longBreakSeconds
        )
        return if (state.phase == PomodoroPhase.IDLE) {
            updated.copy(remainingSeconds = workSeconds)
        } else {
            updated
        }
    }
}
