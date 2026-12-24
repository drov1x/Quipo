package app.quipo.notify

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.quipo.MainActivity
import app.quipo.R
import app.quipo.domain.PomodoroPhase
import app.quipo.ui.Routes

/**
 * 番茄钟常驻倒计时通知（前台服务）。
 *
 * 职责边界：
 * - 倒计时数据来自 [ScheduleViewModel]：运行中每秒 tick 后经 [PomodoroNoticeController.update] 推过来，
 *   通知里的秒数以 ViewModel 的 `remainingSeconds` 为准；
 * - 本服务只负责让通知以「前台服务」形式常驻、随状态刷新，并把通知按钮动作转回 ViewModel；
 * - 到点的「专注完成 / 休息结束」提醒仍由 [ReminderScheduler.showPomodoro] 发（不同通知 id、不同渠道），
 *   这里不重复发提醒：专注自然到点转休息时，常驻通知直接切成休息倒计时继续显示；暂停/重置/跳过/进入 IDLE 时收掉。
 *
 * 进程被杀后的兜底仍是既有逻辑（[PomodoroRunStore] + 精确闹钟 + [PomodoroAlarmHandler]），这里不重复实现。
 * 若系统用 START_STICKY 空 intent 重启本服务、而 ViewModel 已不在，则先满足 startForeground 时限后收尾，不空转。
 */
class PomodoroCountdownService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private var ticker: Runnable? = null

    /** 最近一次收到 ViewModel 状态推送的时刻；超过 [VM_STALE_MS] 没收到就由服务按快照截止时刻兜底。 */
    private var vmLastSeenAt = 0L

    /** ViewModel 销毁（进程还在）后接管倒计时的状态。 */
    private var fallback: Fallback? = null

    private class Fallback(
        val phase: PomodoroPhase,
        val taskId: Long?,
        val taskTitle: String?,
        val endAtElapsed: Long
    )

    /** 通知按钮 → 动态注册的接收器 → 控制器回调；不拉起 Activity，也不用改 Manifest。 */
    private val actionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val action = when (intent.action) {
                ACTION_PAUSE -> PomodoroNoticeController.Action.PAUSE
                ACTION_RESUME -> PomodoroNoticeController.Action.RESUME
                ACTION_STOP -> PomodoroNoticeController.Action.STOP
                else -> return
            }
            onAction(action)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.ensure(this)
        val filter = IntentFilter().apply {
            addAction(ACTION_PAUSE)
            addAction(ACTION_RESUME)
            addAction(ACTION_STOP)
        }
        ContextCompat.registerReceiver(this, actionReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationChannels.ensure(this)
        // 先挂上刷新器并立刻进入前台：Android 14+ 要求 startForegroundService 后 5 秒内必须 startForeground
        val snapshot = PomodoroNoticeController.attachService { refreshFromViewModel() }
        if (snapshot.active) {
            fallback = null
            vmLastSeenAt = PomodoroNoticeController.lastUpdateAtElapsed
            startForegroundCompat(buildNotification(snapshot))
            ensureTicker()
        } else {
            // 没有运行中的番茄（ViewModel 刚启动就被暂停/结束，或进程重启后空 intent 拉起）：
            // 先满足 startForeground 时限，随后立即收尾
            startForegroundCompat(buildNotification(PomodoroNoticeController.Snapshot()))
            stopSelf()
        }
        return START_STICKY
    }

    /** ViewModel 在 tick 时由它直接刷新通知：数值以 ViewModel 的 remainingSeconds 为准。 */
    private fun refreshFromViewModel() {
        vmLastSeenAt = SystemClock.elapsedRealtime()
        fallback = null
        val snapshot = PomodoroNoticeController.snapshot
        if (!snapshot.active) return
        notifySafely(buildNotification(snapshot))
    }

    private fun notifySafely(notification: Notification) {
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS 被拒（或系统/OEM 拦截）时不要崩：通知不显示不影响计时，
            // 前台服务本身仍由 startForeground 维持（系统会在任务管理器里展示）。
            Log.w(TAG, "没有通知权限，跳过刷新番茄钟常驻通知", e)
        } catch (t: Throwable) {
            Log.w(TAG, "刷新番茄钟常驻通知失败", t)
        }
    }

    private fun ensureTicker() {
        if (ticker != null) return
        val runnable = object : Runnable {
            override fun run() {
                onTickerTick()
                handler.postDelayed(this, TICK_MS)
            }
        }
        ticker = runnable
        handler.postDelayed(runnable, TICK_MS)
    }

    /**
     * 每秒检查一次：
     * - ViewModel 还在 tick → 什么都不做（通知由它驱动）；
     * - ViewModel 不在了（按返回键/划掉页面后 ViewModel 被销毁，或主线程被冻结）
     *   → 按最后一次快照的截止时刻继续走完倒计时，到点即收掉常驻通知；
     *   到点的完成/休息结束提醒交给既有精确闹钟 + [PomodoroAlarmHandler]。
     */
    private fun onTickerTick() {
        val now = SystemClock.elapsedRealtime()
        val snapshot = PomodoroNoticeController.snapshot
        if (!snapshot.active) {
            // 快照已不在运行态（ViewModel 恢复后停在 IDLE/暂停）：不再兜底，收工
            stopSelf()
            return
        }
        if (now - vmLastSeenAt <= VM_STALE_MS) {
            fallback = null
            return
        }
        val current = fallback ?: run {
            if (snapshot.endAtElapsed <= 0L) {
                // 没有可用的截止时刻，无法继续倒计时：收工
                stopSelf()
                return
            }
            Fallback(
                phase = snapshot.phase,
                taskId = snapshot.taskId,
                taskTitle = snapshot.taskTitle,
                endAtElapsed = snapshot.endAtElapsed
            ).also { fallback = it }
        }
        val remaining = ((current.endAtElapsed - now + 999L) / 1000L).toInt()
        if (remaining <= 0) {
            Log.d(TAG, "兜底倒计时到点，停止常驻通知")
            stopSelf()
            return
        }
        notifySafely(
            buildNotification(
                PomodoroNoticeController.Snapshot(
                    phase = current.phase,
                    remainingSeconds = remaining,
                    running = true,
                    taskId = current.taskId,
                    taskTitle = current.taskTitle,
                    endAtElapsed = current.endAtElapsed
                )
            )
        )
    }

    private fun onAction(action: PomodoroNoticeController.Action) {
        if (PomodoroNoticeController.dispatch(action)) return
        // ViewModel 已销毁：按约定安全忽略，不崩；只有「结束」还能收尾，避免兜底倒计时停不下来
        Log.d(TAG, "ViewModel 不在，忽略番茄钟通知动作：$action")
        if (action != PomodoroNoticeController.Action.STOP) return
        /*
         * 无 VM 的兜底收尾也要和闹钟/恢复/VM 结算互斥：tryLock 拿不到说明正有结算在跑，
         * 这时不要清 run 快照（否则会把结算方正在写/刚写的下一阶段抹掉），交给它收尾；
         * 拿得到才取消闹钟、清快照并停服务。
         */
        if (!PomodoroRunStore.settleMutex.tryLock()) {
            Log.d(TAG, "番茄结算进行中，忽略兜底结束动作")
            return
        }
        try {
            val run = PomodoroRunStore.load(this)
            run?.let { ReminderScheduler.cancelPomodoro(this, it.token) }
            PomodoroRunStore.clear(this)
        } finally {
            PomodoroRunStore.settleMutex.unlock()
        }
        stopSelf()
    }

    private fun buildNotification(snapshot: PomodoroNoticeController.Snapshot): Notification {
        val open = PendingIntent.getActivity(
            this,
            REQUEST_OPEN,
            Intent(this, MainActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_OPEN_TAB, Routes.POMODORO)
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                )
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(this, NotificationChannels.ongoingChannel(this))
            .setSmallIcon(R.drawable.ic_stat_quipo)
            .setContentTitle(snapshot.title)
            .setContentText(snapshot.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(snapshot.body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_STOPWATCH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .setAutoCancel(false)
        if (snapshot.phase != PomodoroPhase.IDLE) {
            // 暂停/继续随 running 切换文案；结束 = 重置并取消这一轮
            val toggle = if (snapshot.running) {
                ACTION_PAUSE to REQUEST_PAUSE
            } else {
                ACTION_RESUME to REQUEST_RESUME
            }
            builder.addAction(0, snapshot.toggleLabel, actionIntent(toggle.first, toggle.second))
            builder.addAction(0, "结束", actionIntent(ACTION_STOP, REQUEST_STOP))
        }
        return builder.build()
    }

    private fun actionIntent(action: String, requestCode: Int): PendingIntent =
        PendingIntent.getBroadcast(
            this,
            requestCode,
            Intent(action).setPackage(packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    private fun startForegroundCompat(notification: Notification) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // Android 14+ 显式指定 specialUse（与 Manifest 里声明的类型一致）
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure {
            Log.w(TAG, "进入前台失败，停止番茄钟常驻服务", it)
            stopSelf()
        }
    }

    override fun onDestroy() {
        ticker?.let { handler.removeCallbacks(it) }
        ticker = null
        fallback = null
        runCatching { unregisterReceiver(actionReceiver) }
        PomodoroNoticeController.detachService()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        runCatching { NotificationManagerCompat.from(this).cancel(NOTIFICATION_ID) }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "PomodoroCountdownService"

        /** 固定通知 id：重复 start 时始终更新同一条通知，不会堆叠。 */
        const val NOTIFICATION_ID = 0x504F4D

        // 按钮动作：只发给本服务动态注册的接收器（同应用内），不拉起 Activity
        const val ACTION_PAUSE = "app.quipo.pomodoro.action.PAUSE"
        const val ACTION_RESUME = "app.quipo.pomodoro.action.RESUME"
        const val ACTION_STOP = "app.quipo.pomodoro.action.STOP"

        private const val REQUEST_OPEN = NOTIFICATION_ID + 1
        private const val REQUEST_PAUSE = NOTIFICATION_ID + 2
        private const val REQUEST_RESUME = NOTIFICATION_ID + 3
        private const val REQUEST_STOP = NOTIFICATION_ID + 4

        /** 超过这么久没收到 ViewModel 的 tick，就认为它不在了，由服务自己走完倒计时。 */
        private const val VM_STALE_MS = 2_500L
        private const val TICK_MS = 1_000L

        fun start(context: Context) {
            val app = context.applicationContext
            runCatching {
                ContextCompat.startForegroundService(
                    app,
                    Intent(app, PomodoroCountdownService::class.java)
                )
            }.onFailure { Log.w(TAG, "启动番茄钟常驻服务失败", it) }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            runCatching { app.stopService(Intent(app, PomodoroCountdownService::class.java)) }
            // onDestroy 里也会 stopForeground + cancel；这里先取消一次，让通知立刻消失
            runCatching { NotificationManagerCompat.from(app).cancel(NOTIFICATION_ID) }
        }
    }
}
