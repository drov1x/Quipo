package app.quipo.notify

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.quipo.R

/**
 * 普通提醒的提示音：**由 App 自己播放**，不依赖系统通知渠道的声音。
 *
 * 为什么这么做：
 * - 系统渠道声音会被用户/系统静音，而且渠道声音改不了、只能重建（重建又会把用户设置重置）；
 * - 自己播可以用闹钟音量（比通知音量大很多），也不会被"通知音关闭"影响。
 *
 * 前台服务保证界面息屏/App 被杀时也能完整播放 N 秒；播放期间的通知本身是静音的。
 */
class ReminderSoundService : Service() {

    private var ringtone: Ringtone? = null
    private val handler = Handler(Looper.getMainLooper())
    private var stopRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        NotificationChannels.ensure(this)
        // 后台启动前台服务可能被系统/厂商拦截：startForeground 失败时不能只记日志，
        // 退回带系统提示音的兜底渠道，保证用户至少能听到/看到这条提醒。
        val foregroundOk = runCatching {
            startForeground(NOTIFICATION_ID, buildNotification())
        }.isSuccess
        if (!foregroundOk) {
            Log.w(TAG, "进入前台失败，降级为带系统提示音的兜底通知")
            postFallback(intent)
            stopSelf()
            return START_NOT_STICKY
        }
        playSound()
        val seconds = ReminderPrefs.notifRingSeconds(this).coerceIn(1, 30)
        stopRunnable = Runnable { stopSelf() }
        handler.postDelayed(stopRunnable!!, seconds * 1000L)
        return START_NOT_STICKY
    }

    /** 把触发这次提示音的提醒通知改发到带系统提示音的兜底渠道（同一个通知 id 覆盖）。 */
    private fun postFallback(intent: Intent?) {
        val type = intent?.getStringExtra(ReminderReceiver.EXTRA_TYPE)
            ?.let { name -> ReminderType.entries.firstOrNull { it.name == name } }
            ?: ReminderType.TASK
        val refId = intent?.getLongExtra(ReminderReceiver.EXTRA_REF_ID, 0L) ?: 0L
        val spec = ReminderSpec(
            type = type,
            refId = refId,
            triggerAt = System.currentTimeMillis(),
            strength = ReminderStrength.NOTIFICATION,
            title = intent?.getStringExtra(ReminderReceiver.EXTRA_TITLE).orEmpty(),
            body = intent?.getStringExtra(ReminderReceiver.EXTRA_BODY).orEmpty()
        )
        val fallbackId = intent?.getIntExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, -1)
            ?.takeIf { it >= 0 } ?: ReminderScheduler.notificationIdFor(spec)
        ReminderScheduler.postSoundFallback(this, spec, fallbackId, alarm = false)
    }

    private fun playSound() {
        val volume = runCatching {
            getSystemService(AudioManager::class.java)?.getStreamVolume(AudioManager.STREAM_ALARM)
        }.getOrNull() ?: 0
        if (volume <= 0) {
            Log.w(TAG, "闹钟音量为 0，提示音无法播放")
            return
        }
        val uri: Uri = runCatching {
            ReminderPrefs.notifSound(this)?.let { Uri.parse(it) }
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        }.getOrNull() ?: return
        runCatching {
            ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
                audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                play()
            }
        }.onFailure { Log.w(TAG, "播放提示音失败", it) }
    }

    private fun buildNotification(): android.app.Notification =
        NotificationCompat.Builder(this, NotificationChannels.silentChannel(this))
            .setSmallIcon(R.drawable.ic_stat_quipo)
            .setContentTitle("提醒")
            .setContentText("正在播放提示音")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()

    override fun onDestroy() {
        stopRunnable?.let { handler.removeCallbacks(it) }
        runCatching { ringtone?.stop() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ReminderSoundService"
        private const val NOTIFICATION_ID = 990_030

        /**
         * 启动提示音服务。
         *
         * @param spec 触发这次提示音的提醒（用于失败兜底时还原通知内容/动作）；旧调用可不传。
         * @return 是否成功把启动请求交给了系统；false 时调用方应把通知改发到带系统声音的兜底渠道。
         */
        fun start(context: Context, spec: ReminderSpec? = null): Boolean {
            val intent = Intent(context, ReminderSoundService::class.java).apply {
                if (spec != null) {
                    putExtra(ReminderReceiver.EXTRA_TYPE, spec.type.name)
                    putExtra(ReminderReceiver.EXTRA_REF_ID, spec.refId)
                    putExtra(ReminderReceiver.EXTRA_TITLE, spec.title)
                    putExtra(ReminderReceiver.EXTRA_BODY, spec.body)
                    putExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, ReminderScheduler.notificationIdFor(spec))
                }
            }
            return runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "启动提示音服务失败（将退化用系统通知声音兜底）", it) }
                .isSuccess
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, ReminderSoundService::class.java)) }
        }
    }
}
