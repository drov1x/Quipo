package app.quipo.notify

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import app.quipo.data.AppDatabase
import app.quipo.data.PomodoroContribution
import app.quipo.data.PomodoroSession
import app.quipo.data.SyncPrefs
import app.quipo.domain.stats.PomodoroContributionIds
import app.quipo.domain.PomodoroState
import app.quipo.widget.WidgetUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 番茄钟「这一轮结束了」的统一处理：落库、提醒、排下一阶段。
 *
 * 两条路径共用同一份结算逻辑：
 * - 进程活着：ViewModel 计时到点，在 [PomodoroRunStore.settleMutex] 内直接调 [settleWorkLocked] / [settleBreakLocked]；
 * - 进程被杀 / 系统重启：闹钟 / BootReceiver / App 启动时按 [PomodoroRunStore] 快照补上（[handle]）。
 *
 * 并发与可靠性（2026-12-15 第二轮评审 P0-5 残留）：
 * - 两边都先拿 [PomodoroRunStore.settleMutex]，进来先看 run 的 token 是否还是自己这一轮：
 *   闹钟先结算完会把 run 换成休息的新 token（或清掉），VM 随后进来认不出 token 就只对齐 UI；
 * - **先落库、再推进 run**：番茄记录按 `runToken` 唯一索引幂等（同一轮只插一次），
 *   与「任务番茄数 +1」在同一个事务里；数据库失败时保留快照等下次重试，不会提前把 handled 置位；
 * - 到点后的休息时长按轮数算（第 4 轮长休），休息结束时刻按自然时间 `run.endAt + 休息时长`：
 *   Doze / 关机导致结算迟到很久、整段休息都已经过去时，不写过去的 BREAK 快照、不排过去的闹钟、
 *   也不再发「休息结束」，直接清 run 收尾（session 仍只记一次，「专注完成」仍发一次）。
 */
object PomodoroAlarmHandler {

    private const val TAG = "PomodoroAlarm"

    /** 一次 WORK 结算的结果；VM 路径据此决定把 UI 对齐到哪里。 */
    sealed interface WorkSettleResult {
        /**
         * 已落库并推进。
         * [nextRun] 为接下来的休息快照；为 null 表示休息窗口已经过去（或本来没有休息），run 已清。
         */
        data class Settled(val nextRun: PomodoroRunStore.PomodoroRun?) : WorkSettleResult

        /** 落库失败：run 快照原样保留，这一轮没有推进，调用方不要继续。 */
        data class RecordFailed(val error: Throwable) : WorkSettleResult
    }

    /**
     * 记一次番茄：**一个事务**内写原始会话 + 同步贡献 + 兼容 `pomodoroDone+1`。
     *
     * 幂等：会话按 `runToken`/`workUid` 唯一索引、贡献按 `uuid` 唯一索引，重复结算/崩溃重试
     * 只有第一次真的写入。返回 true 表示这次真的写入了；false 表示这一轮之前已经记过。
     *
     * 失败整体回滚：调用方保留 run 快照，闹钟/恢复/下一秒 tick 可重试。
     *
     * @param workUid 工作轮的稳定 uid；旧快照没有时用确定性兜底（同一轮重试结果不变）
     */
    suspend fun recordPomodoroOnce(
        context: Context,
        taskId: Long?,
        startedAt: Long,
        minutes: Int,
        token: String?,
        workUid: String? = null,
        startEpochDay: Long? = null,
        startMinuteOfDay: Int? = null,
        startTzOffsetMinutes: Int? = null,
        /** 工作轮开始时冻结的任务 uuid；任务期间被删也照写，不让贡献退化成自由专注。 */
        taskUuid: String? = null
    ): Boolean {
        val db = AppDatabase.get(context)
        val origin = SyncPrefs.deviceId(context)
        val uid32 = PomodoroContributionIds.normalizeUid(workUid ?: "")
            ?: PomodoroContributionIds.runFallbackUid32(startedAt, minutes * 60, taskId)
        val contributionId = PomodoroContributionIds.of(origin, uid32)
        // 归属以工作轮开始时捕获的值为准；旧快照缺字段时才用 startedAt 兜底（确定性，重试稳定）
        val fallback = java.time.Instant.ofEpochMilli(startedAt)
            .atZone(java.time.ZoneId.systemDefault())
        val epochDay = startEpochDay ?: fallback.toLocalDate().toEpochDay()
        val minuteOfDay = startMinuteOfDay ?: (fallback.hour * 60 + fallback.minute)
        val tzOffsetMinutes = startTzOffsetMinutes ?: (fallback.offset.totalSeconds / 60)
        return db.withTransaction {
            val dao = db.taskDao()
            val sessionId = dao.insertSessionOnce(
                PomodoroSession(
                    taskId = taskId,
                    startedAt = startedAt,
                    minutes = minutes,
                    runToken = token?.takeIf { it.isNotBlank() },
                    origin = origin,
                    workUid = uid32,
                    contributionId = contributionId
                )
            )
            if (sessionId == -1L) {
                false
            } else {
                val boundTaskUuid = taskUuid ?: taskId?.let { dao.taskUuidById(it) }
                dao.insertContributionOnce(
                    PomodoroContribution(
                        uuid = contributionId,
                        origin = origin,
                        startedAt = startedAt,
                        epochDay = epochDay,
                        minuteOfDay = minuteOfDay,
                        tzOffsetMinutes = tzOffsetMinutes,
                        minutes = minutes,
                        taskUuid = boundTaskUuid,
                        count = 1
                    )
                )
                dao.setSessionContributionId(sessionId, contributionId)
                // 兼容字段：旧端仍读它；F04 之后任何统计都不再以它为准
                if (taskId != null) dao.incrementPomodoroDone(taskId)
                true
            }
        }
    }

    /** 专注轮结束后接下来那次休息的时长：第 4 轮 → 长休（缺省长休按短休 ×3 兜底）。 */
    fun breakAfterWork(run: PomodoroRunStore.PomodoroRun): Int {
        val rounds = run.completedWorkRounds + 1
        val long = run.longBreakSeconds.takeIf { it > 0 } ?: (run.breakSeconds * 3)
        return if (rounds % PomodoroState.ROUNDS_BEFORE_LONG_BREAK == 0) long else run.breakSeconds
    }

    suspend fun handle(context: Context, token: String): Boolean = withContext(Dispatchers.IO) {
        PomodoroRunStore.settleMutex.withLock {
            val run = PomodoroRunStore.load(context) ?: return@withLock false
            if (run.token != token) return@withLock false
            // 旧版快照可能带着 handled=true（旧逻辑先认领后落库）；这类按已结算处理
            if (run.handled) return@withLock false

            if (run.phase == PomodoroRunStore.PHASE_WORK) {
                when (val result = settleWorkLocked(context, run)) {
                    is WorkSettleResult.Settled -> {
                        // 番茄轮结算（可能新增番茄记录）→ 刷新主屏幕小组件
                        WidgetUpdater.refreshAll(context)
                        true
                    }
                    is WorkSettleResult.RecordFailed -> {
                        Log.w(TAG, "记录番茄失败，保留快照等重试", result.error)
                        false
                    }
                }
            } else {
                // 休息结束
                settleBreakLocked(context, run.token)
                WidgetUpdater.refreshAll(context)
                true
            }
        }
    }

    /**
     * 结算一个 WORK 轮。
     *
     * **调用方必须已持有 [PomodoroRunStore.settleMutex]，并确认 [run] 就是当前这一轮**（token 匹配、未 handled）。
     * 顺序固定为：先落库 → 再发「专注完成」→ 最后推进 run 快照/闹钟。
     * 落库失败返回 [WorkSettleResult.RecordFailed]：run 快照与 token 原样保留，不通知、不推进。
     */
    internal suspend fun settleWorkLocked(
        context: Context,
        run: PomodoroRunStore.PomodoroRun
    ): WorkSettleResult {
        // 旧快照没有开始归属：用 workStartedAt 兜底并写回快照，后续重试 / 进程重启都以它为准
        val effectiveRun = if (run.startEpochDay == null || run.startMinuteOfDay == null ||
            run.startTzOffsetMinutes == null
        ) {
            val local = java.time.Instant.ofEpochMilli(run.workStartedAt)
                .atZone(java.time.ZoneId.systemDefault())
            run.copy(
                startEpochDay = run.startEpochDay ?: local.toLocalDate().toEpochDay(),
                startMinuteOfDay = run.startMinuteOfDay ?: (local.hour * 60 + local.minute),
                startTzOffsetMinutes = run.startTzOffsetMinutes ?: (local.offset.totalSeconds / 60)
            ).also { PomodoroRunStore.save(context, it) }
        } else {
            run
        }
        // 1) 先落库：失败立即返回，run 快照不动（闹钟重试 / 重启恢复 / VM 下一秒重试都还能补上）
        val recorded = runCatching {
            recordPomodoroOnce(
                context, effectiveRun.taskId, effectiveRun.workStartedAt,
                effectiveRun.workSeconds / 60, effectiveRun.token, effectiveRun.workUid,
                effectiveRun.startEpochDay, effectiveRun.startMinuteOfDay,
                effectiveRun.startTzOffsetMinutes,
                taskUuid = effectiveRun.taskUuid
            )
        }
        val error = recorded.exceptionOrNull()
        if (error != null) return WorkSettleResult.RecordFailed(error)

        // 已记账重放（同一 workUid 之前已成功落库，只是 run 没来得及推进）：
        // 不再发一次「专注完成」，也不再累加轮数；只把 run 收敛到休息/收尾，避免无限重试。
        if (recorded.getOrNull() == false) {
            if (run.token.isNotBlank()) ReminderScheduler.cancelPomodoro(context, run.token)
            val breakSec = breakAfterWork(run)
            val breakEnd = run.endAt + breakSec * 1000L
            if (breakSec > 0 && System.currentTimeMillis() < breakEnd) {
                val nextToken = PomodoroRunStore.newToken()
                val nextRun = run.copy(
                    phase = PomodoroRunStore.PHASE_BREAK,
                    endAt = breakEnd,
                    breakSeconds = breakSec,
                    token = nextToken,
                    handled = false,
                    workUid = null,
                    startEpochDay = null,
                    startMinuteOfDay = null,
                    startTzOffsetMinutes = null,
                    taskUuid = null,
                    paused = false,
                    remainingSeconds = 0
                )
                PomodoroRunStore.save(context, nextRun)
                ReminderScheduler.schedulePomodoro(context, breakEnd, nextToken)
                return WorkSettleResult.Settled(nextRun)
            }
            PomodoroRunStore.clear(context)
            return WorkSettleResult.Settled(null)
        }

        // 本轮自己的结束闹钟：VM 可能比闹钟先到点结算，统一在这里取消，避免旧 token 的孤儿闹钟。
        // 落库失败时不能取消（闹钟/下一秒 tick 还要靠它重试）。
        if (run.token.isNotBlank()) ReminderScheduler.cancelPomodoro(context, run.token)

        // 2) 休息窗口按自然时间算：run.endAt + 休息时长。不能用 now + 休息，
        //    否则 Doze / 关机延迟很久后补结算会把整段休息往后拉长。
        val breakSec = breakAfterWork(run)
        val breakEnd = run.endAt + breakSec * 1000L
        val now = System.currentTimeMillis()
        val breakWindowOpen = breakSec > 0 && now < breakEnd

        // 3) 通知仍按既有策略：完成即发一条「专注完成」；休息窗口已过时不发「休息结束」（下面直接清 run）。
        //    休息已过去时把正文里的“休息一下”去掉，避免让用户以为现在才开始休息。
        val taskTitle = run.taskId?.let { id ->
            runCatching { AppDatabase.get(context).taskDao().getTask(id)?.title }.getOrNull()
        }
        ReminderScheduler.showPomodoro(
            context,
            "专注完成 🍅",
            when {
                taskTitle == null -> if (breakWindowOpen) "完成 1 个番茄，休息一下" else "完成 1 个番茄"
                breakWindowOpen -> "「$taskTitle」+1 个番茄，休息一下"
                else -> "「$taskTitle」+1 个番茄"
            }
        )

        // 4) 再推进：休息窗口还开着 → 写 BREAK 快照并排未来闹钟；已经过去 → 清 run 收尾
        if (breakWindowOpen) {
            val nextToken = PomodoroRunStore.newToken()
            val nextRun = run.copy(
                phase = PomodoroRunStore.PHASE_BREAK,
                endAt = breakEnd,
                breakSeconds = breakSec,
                completedWorkRounds = run.completedWorkRounds + 1,
                token = nextToken,
                handled = false,
                // 工作轮已结算：下一轮重新生成
                workUid = null,
                startEpochDay = null,
                startMinuteOfDay = null,
                startTzOffsetMinutes = null,
                paused = false,
                remainingSeconds = 0
            )
            PomodoroRunStore.save(context, nextRun)
            ReminderScheduler.schedulePomodoro(context, breakEnd, nextToken)
            return WorkSettleResult.Settled(nextRun)
        }
        PomodoroRunStore.clear(context)
        return WorkSettleResult.Settled(null)
    }

    /**
     * 结算一个 BREAK 轮（**调用方必须已持有 [PomodoroRunStore.settleMutex]**）：
     * 发「休息结束」并清快照。休息结束不存在「迟到跳过」问题：迟到的休息结束只是晚一点看到通知。
     */
    internal fun settleBreakLocked(context: Context, token: String? = null) {
        // VM 可能比闹钟先到点结算：先取消本轮休息结束闹钟，避免孤儿闹钟
        if (!token.isNullOrBlank()) ReminderScheduler.cancelPomodoro(context, token)
        ReminderScheduler.showPomodoro(context, "休息结束", "准备好开始下一个番茄了吗？")
        PomodoroRunStore.clear(context)
    }
}
