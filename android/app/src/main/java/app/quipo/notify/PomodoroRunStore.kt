package app.quipo.notify

import android.content.Context
import kotlinx.coroutines.sync.Mutex

/**
 * 番茄钟的「运行快照」。
 *
 * 计时器本身还跑在 ViewModel 里（1 秒一跳），但进程随时可能被系统杀掉 / 重启；
 * 所以每轮开始时把「这一轮什么时候结束、是第几轮、长休多长」写进偏好，同时挂一个精确闹钟。
 * 进程活着 → ViewModel 正常走到终点；进程被杀 / 重启 → 闹钟/BootReceiver/App 启动时按快照恢复或补记。
 *
 * 字段语义：
 * - [phase]：本轮是专注（WORK）还是休息（BREAK）；
 * - [breakSeconds]：WORK 阶段 = 接下来那次短休时长；BREAK 阶段 = 这次休息的实际时长（长休时是长休时长）；
 * - [longBreakSeconds]：长休时长（第 4 轮之后用）；
 * - [completedWorkRounds]：已经完成的专注轮数。WORK 阶段 = 本轮之前完成的轮数；BREAK 阶段 = 含刚完成那轮；
 * - [handled]：旧版「已处理」标记，仅用于兼容旧快照；新逻辑不再先标记后落库（见 [PomodoroAlarmHandler]）。
 */
object PomodoroRunStore {

    const val PHASE_WORK = 0
    const val PHASE_BREAK = 1

    private const val FILE = "pomodoro_run"
    private const val KEY_ACTIVE = "active"
    private const val KEY_PHASE = "phase"
    private const val KEY_TASK_ID = "task_id"
    private const val KEY_TASK_UUID = "task_uuid"
    private const val KEY_END_AT = "end_at"
    private const val KEY_WORK_STARTED_AT = "work_started_at"
    private const val KEY_WORK_SECONDS = "work_seconds"
    private const val KEY_BREAK_SECONDS = "break_seconds"
    private const val KEY_LONG_BREAK_SECONDS = "long_break_seconds"
    private const val KEY_COMPLETED_ROUNDS = "completed_work_rounds"
    private const val KEY_TOKEN = "token"
    private const val KEY_HANDLED = "handled"
    private const val KEY_WORK_UID = "work_uid"
    private const val KEY_START_EPOCH_DAY = "start_epoch_day"
    private const val KEY_START_MINUTE_OF_DAY = "start_minute_of_day"
    private const val KEY_START_TZ_OFFSET = "start_tz_offset"
    /** 暂停态：快照保留、不挂闹钟，重启后仍是暂停（等用户继续或重置）。 */
    private const val KEY_PAUSED = "paused"
    private const val KEY_REMAINING = "remaining_seconds"

    private val lock = Any()

    /**
     * 结算互斥锁：ViewModel 的「到点结算」与闹钟/恢复路径共用。
     * 拿到锁后先检查 run 是否还属于自己这一轮，再落库、再写下一阶段 / 收尾，
     * 避免两边同时发通知、同时记番茄，或一边把另一边安排的休息重置掉。
     */
    val settleMutex = Mutex()

    data class PomodoroRun(
        val phase: Int,
        val taskId: Long?,
        /** 工作轮开始时冻结的任务 uuid（任务期间被删也保留原绑定，结算仍写它）。 */
        val taskUuid: String? = null,
        val endAt: Long,
        val workStartedAt: Long,
        val workSeconds: Int,
        val breakSeconds: Int,
        val token: String,
        val handled: Boolean,
        val longBreakSeconds: Int = 0,
        val completedWorkRounds: Int = 0,
        /** 工作轮的稳定 uid；休息阶段 / 旧快照为 null。 */
        val workUid: String? = null,
        /** 工作轮开始时固化的来源本地归属；旧快照为 null，结算时按 workStartedAt 兜底。 */
        val startEpochDay: Long? = null,
        val startMinuteOfDay: Int? = null,
        val startTzOffsetMinutes: Int? = null,
        /** true = 暂停态：endAt 不生效、不挂闹钟、恢复后不自动倒计时。 */
        val paused: Boolean = false,
        /** 暂停时剩余秒数（paused=true 时有效）。 */
        val remainingSeconds: Int = 0
    )

    private fun sp(context: Context) =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun save(context: Context, run: PomodoroRun) {
        sp(context).edit()
            .putBoolean(KEY_ACTIVE, true)
            .putInt(KEY_PHASE, run.phase)
            .putLong(KEY_TASK_ID, run.taskId ?: -1L)
            .putString(KEY_TASK_UUID, run.taskUuid)
            .putLong(KEY_END_AT, run.endAt)
            .putLong(KEY_WORK_STARTED_AT, run.workStartedAt)
            .putInt(KEY_WORK_SECONDS, run.workSeconds)
            .putInt(KEY_BREAK_SECONDS, run.breakSeconds)
            .putInt(KEY_LONG_BREAK_SECONDS, run.longBreakSeconds)
            .putInt(KEY_COMPLETED_ROUNDS, run.completedWorkRounds)
            .putString(KEY_TOKEN, run.token)
            .putBoolean(KEY_HANDLED, run.handled)
            .putString(KEY_WORK_UID, run.workUid)
            .putLong(KEY_START_EPOCH_DAY, run.startEpochDay ?: -1L)
            .putInt(KEY_START_MINUTE_OF_DAY, run.startMinuteOfDay ?: -1)
            .putInt(KEY_START_TZ_OFFSET, run.startTzOffsetMinutes ?: Int.MIN_VALUE)
            .putBoolean(KEY_PAUSED, run.paused)
            .putInt(KEY_REMAINING, run.remainingSeconds)
            .apply()
    }

    fun load(context: Context): PomodoroRun? {
        val sp = sp(context)
        if (!sp.getBoolean(KEY_ACTIVE, false)) return null
        val token = sp.getString(KEY_TOKEN, null) ?: return null
        val taskId = sp.getLong(KEY_TASK_ID, -1L).takeIf { it > 0L }
        val breakSeconds = sp.getInt(KEY_BREAK_SECONDS, 0)
        return PomodoroRun(
            phase = sp.getInt(KEY_PHASE, PHASE_WORK),
            taskId = taskId,
            taskUuid = sp.getString(KEY_TASK_UUID, null)?.takeIf { it.isNotBlank() },
            endAt = sp.getLong(KEY_END_AT, 0L),
            workStartedAt = sp.getLong(KEY_WORK_STARTED_AT, 0L),
            workSeconds = sp.getInt(KEY_WORK_SECONDS, 0),
            breakSeconds = breakSeconds,
            token = token,
            handled = sp.getBoolean(KEY_HANDLED, false),
            // 旧快照没有这两个字段：长休按短休 ×3 兜底（默认 5 分钟短休 / 15 分钟长休）
            longBreakSeconds = sp.getInt(KEY_LONG_BREAK_SECONDS, 0).takeIf { it > 0 }
                ?: (breakSeconds * 3),
            completedWorkRounds = sp.getInt(KEY_COMPLETED_ROUNDS, 0),
            workUid = sp.getString(KEY_WORK_UID, null)?.takeIf { it.isNotBlank() },
            startEpochDay = sp.getLong(KEY_START_EPOCH_DAY, -1L).takeIf { it >= 0L },
            startMinuteOfDay = sp.getInt(KEY_START_MINUTE_OF_DAY, -1).takeIf { it >= 0 },
            startTzOffsetMinutes = sp.getInt(KEY_START_TZ_OFFSET, Int.MIN_VALUE)
                .takeIf { it != Int.MIN_VALUE },
            paused = sp.getBoolean(KEY_PAUSED, false),
            remainingSeconds = sp.getInt(KEY_REMAINING, 0)
        )
    }

    fun clear(context: Context) {
        sp(context).edit().putBoolean(KEY_ACTIVE, false).apply()
    }

    fun newToken(): String = java.util.UUID.randomUUID().toString().take(8)
}
