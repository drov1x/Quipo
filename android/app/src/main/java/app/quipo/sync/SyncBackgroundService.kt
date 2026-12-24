package app.quipo.sync

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.quipo.MainActivity
import app.quipo.R
import app.quipo.data.SyncPrefs
import app.quipo.notify.NotificationChannels
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 后台同步常驻服务。
 *
 * 以前只有 App 在前台（亮屏）时才同步：锁屏 / 切到别的应用之后两端就不同步了，
 * 必须两边都重新打开 App 才会对齐。这里用一个可选的常驻通知（设置 → 同步选项 → 后台同步）
 * 让进程在后台也活着：
 * - 保持局域网监听 / 广播（[LanSync.ensureServing]），对方可以直接连进来推 / 拉；
 * - 自己退到后台时每 [TICK_MS] 主动和已配对设备同步一轮（App 在前台时由前台的
 *   5 分钟循环 + 改动即时推送负责，这里不重复跑）；
 * - 通知里的「停止后台同步」= 关掉后台同步开关并停服务，回到前台后不会被再拉起。
 *
 * 前台服务类型用 specialUse：targetSdk 35 下 dataSync 每 24 小时只有 6 小时额度，
 * 撑不住"整天常驻"；本项目是自用直接安装，不涉及商店审核。
 *
 * 启停由进程级 `SyncCoordinator` 的 4 秒循环按偏好驱动（`MainActivity.onCreate` 启动；
 * 2026-12-15 P1-5 起编排已从 `ScheduleApp` 的 Composable 迁出）。
 */
class SyncBackgroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var loop: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        NotificationChannels.ensure(this)
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            // 通知里点「停止」：把开关关掉，否则前台循环 4 秒后又会把服务拉起来
            SyncPrefs.setBackgroundSync(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        if (!SyncPrefs.backgroundSyncWanted(this)) {
            // 开关/同步已被关掉（系统重启服务、或开关刚关）：不常驻
            stopSelf()
            return START_NOT_STICKY
        }
        if (loop?.isActive != true) {
            loop = scope.launch { runLoop() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        loop?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private suspend fun runLoop() {
        while (scope.isActive) {
            if (!SyncPrefs.backgroundSyncWanted(this)) {
                stopSelf()
                return
            }
            runCatching {
                val lan = LanSync.shared(this)
                // 保证端口监听 + 广播没掉（网络切换后需要重新注册）
                lan.ensureServing()
                // 前台时由 App 里的循环负责主动同步，这里只在退到后台后跑
                if (!SyncForegroundState.foreground) {
                    val engine = SyncEngine.of(this)
                    engine.syncNow(SyncEngine.shareDir(this))
                    val result = LanSync.syncAllPaired(this)
                    if (result.tried > 0) {
                        SyncPrefs.setLastSyncAt(this, System.currentTimeMillis())
                        SyncPrefs.setLastSyncMessage(this, "后台" + result.message)
                    }
                }
            }
            delay(TICK_MS)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, SyncBackgroundService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NotificationChannels.ongoingChannel(this))
            .setSmallIcon(R.drawable.ic_stat_quipo)
            .setContentTitle("日程同步运行中")
            .setContentText("后台保持局域网同步；点按打开，或在这里停止")
            .setContentIntent(open)
            .addAction(0, "停止后台同步", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
    }

    companion object {
        const val ACTION_STOP = "app.quipo.action.STOP_BACKGROUND_SYNC"
        private const val NOTIFICATION_ID = 0x53594E // "SYN"
        private const val TICK_MS = 60_000L

        /** 进程内是否已有该服务在跑（避免前台循环每 4 秒重复 startForegroundService）。 */
        @Volatile
        var running: Boolean = false
            private set

        fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, SyncBackgroundService::class.java)
                )
            }
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, SyncBackgroundService::class.java)) }
        }
    }
}

/**
 * App 是否在前台（由 ScheduleApp 的生命周期观察者维护）。
 *
 * 后台同步服务的主动同步只在退到后台时跑：前台有"5 分钟一轮 + 改动 0.7 秒即时推送"，
 * 服务再跑一遍纯属重复。
 */
object SyncForegroundState {
    @Volatile
    var foreground: Boolean = false
}
