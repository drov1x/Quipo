package app.quipo.notify

import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.quipo.MainActivity

/**
 * 闹铃响铃：前台服务播放闹钟音 + 震动，直到用户处理或超时。
 *
 * 为什么要前台服务而不是在广播里放音：广播的生命周期只有十几秒，放不了 60 秒的铃声；
 * 前台服务还能保证进程不被立刻回收。
 */
class AlarmRingingService : Service() {

    private var ringtone: Ringtone? = null
    private var vibrator: Vibrator? = null
    private val handler = Handler(Looper.getMainLooper())
    private var stopRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val type = intent?.getStringExtra(ReminderReceiver.EXTRA_TYPE)
            ?.let { name -> ReminderType.entries.firstOrNull { it.name == name } }
            ?: ReminderType.TASK
        val refId = intent?.getLongExtra(ReminderReceiver.EXTRA_REF_ID, -1L) ?: -1L
        val title = intent?.getStringExtra(ReminderReceiver.EXTRA_TITLE).orEmpty().ifBlank { "闹铃提醒" }
        val body = intent?.getStringExtra(ReminderReceiver.EXTRA_BODY).orEmpty()
        val occurrenceDay = intent?.getLongExtra(ReminderReceiver.EXTRA_OCCURRENCE_DAY, Long.MIN_VALUE)
            ?.takeIf { it != Long.MIN_VALUE }
        val occurrenceTaskUuid =
            intent?.getStringExtra(ReminderReceiver.EXTRA_OCCURRENCE_TASK_UUID).orEmpty()
        val notificationId = intent?.getIntExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, -1)
            ?.takeIf { it >= 0 } ?: defaultNotificationId(type, refId)

        val alarmVolume = runCatching {
            getSystemService(AudioManager::class.java)?.getStreamVolume(AudioManager.STREAM_ALARM)
        }.getOrNull() ?: -1
        // startForeground 也可能失败（例如后台启动前台服务被系统/厂商拦截）：
        // 不能只记日志让用户什么都听不到，退回带系统闹钟音的兜底通知后收尾。
        val foregroundOk = runCatching {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(
                    type, refId, title, body, alarmVolume, notificationId,
                    occurrenceDay, occurrenceTaskUuid
                )
            )
        }.isSuccess
        if (!foregroundOk) {
            Log.w(TAG, "进入前台失败，降级为带系统闹钟音的兜底通知")
            ReminderScheduler.postSoundFallback(
                this,
                ReminderSpec(
                    type = type,
                    refId = refId,
                    triggerAt = System.currentTimeMillis(),
                    strength = ReminderStrength.ALARM,
                    title = title,
                    body = body,
                    occurrenceDay = occurrenceDay,
                    occurrenceTaskUuid = occurrenceTaskUuid
                ),
                notificationId,
                alarm = true
            )
            stopSelf()
            return START_NOT_STICKY
        }
        startRinging(alarmVolume)
        scheduleStop()

        return START_NOT_STICKY
    }

    private fun startRinging(alarmVolume: Int) {
        // 闹钟音：用户选的 > 系统闹钟音 > 系统提示音
        val uri: Uri? = runCatching {
            ReminderPrefs.alarmSound(this)?.let { Uri.parse(it) }
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
        }.getOrNull()

        runCatching {
            // 闹钟音量为 0 时不要硬响（用户可能手动静音了）
            // 但通知里会写明"只有震动"，否则用户会以为闹铃坏了
            if (alarmVolume <= 0) return@runCatching
            ringtone = RingtoneManager.getRingtone(this, uri)?.apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                }
                play()
            }
        }.onFailure { Log.w(TAG, "播放闹铃失败", it) }

        if (ReminderPrefs.vibrate(this)) {
            runCatching {
                vibrator = getSystemService(Vibrator::class.java)
                val pattern = longArrayOf(0, 600, 400, 600, 400)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator?.vibrate(VibrationEffect.createWaveform(pattern, 0))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator?.vibrate(pattern, 0)
                }
            }
        }
    }

    private fun scheduleStop() {
        val seconds = ReminderPrefs.ringSeconds(this).coerceIn(5, 300)
        stopRunnable = Runnable { stopSelf() }
        handler.postDelayed(stopRunnable!!, seconds * 1000L)
    }

    private fun buildNotification(
        type: ReminderType,
        refId: Long,
        title: String,
        body: String,
        alarmVolume: Int,
        notificationId: Int,
        occurrenceDay: Long? = null,
        occurrenceTaskUuid: String = ""
    ): android.app.Notification {
        NotificationChannels.ensure(this)
        val fullScreen = PendingIntent.getActivity(
            this,
            NOTIFICATION_ID + 1,
            Intent(this, AlarmActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(ReminderReceiver.EXTRA_TYPE, type.name)
                putExtra(ReminderReceiver.EXTRA_REF_ID, refId)
                putExtra(ReminderReceiver.EXTRA_TITLE, title)
                putExtra(ReminderReceiver.EXTRA_BODY, body)
                putExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                occurrenceDay?.let { putExtra(ReminderReceiver.EXTRA_OCCURRENCE_DAY, it) }
                if (occurrenceTaskUuid.isNotBlank()) {
                    putExtra(ReminderReceiver.EXTRA_OCCURRENCE_TASK_UUID, occurrenceTaskUuid)
                }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val doneLabel = when (type) {
            ReminderType.HABIT -> "打卡"
            ReminderType.MEMO, ReminderType.POMODORO -> "知道了"
            else -> "完成"
        }
        val done = PendingIntent.getBroadcast(
            this,
            NOTIFICATION_ID + 2,
            Intent(this, ReminderActionReceiver::class.java).apply {
                action = ReminderActionReceiver.ACTION_DONE
                putExtra(ReminderActionReceiver.EXTRA_TYPE, type.name)
                putExtra(ReminderActionReceiver.EXTRA_REF_ID, refId)
                putExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                occurrenceDay?.let { putExtra(ReminderActionReceiver.EXTRA_OCCURRENCE_DAY, it) }
                if (occurrenceTaskUuid.isNotBlank()) {
                    putExtra(ReminderActionReceiver.EXTRA_OCCURRENCE_TASK_UUID, occurrenceTaskUuid)
                }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val snooze = PendingIntent.getBroadcast(
            this,
            NOTIFICATION_ID + 3,
            Intent(this, ReminderActionReceiver::class.java).apply {
                action = ReminderActionReceiver.ACTION_SNOOZE
                putExtra(ReminderActionReceiver.EXTRA_TYPE, type.name)
                putExtra(ReminderActionReceiver.EXTRA_REF_ID, refId)
                putExtra(ReminderActionReceiver.EXTRA_TITLE, title)
                putExtra(ReminderActionReceiver.EXTRA_BODY, body)
                putExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, notificationId)
                occurrenceDay?.let { putExtra(ReminderActionReceiver.EXTRA_OCCURRENCE_DAY, it) }
                if (occurrenceTaskUuid.isNotBlank()) {
                    putExtra(ReminderActionReceiver.EXTRA_OCCURRENCE_TASK_UUID, occurrenceTaskUuid)
                }
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, NotificationChannels.alarmChannel(this))
            .setSmallIcon(app.quipo.R.drawable.ic_stat_quipo)
            .setContentTitle(title)
            .setContentText(if (alarmVolume <= 0) "$body（闹钟音量为 0，只有震动）" else body)
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    if (alarmVolume <= 0) "$body\n\n系统闹钟音量是 0，所以这次只有震动。"
                    else body
                )
            )
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(fullScreen)
            .setFullScreenIntent(fullScreen, true)
            .addAction(0, doneLabel, done)
            .addAction(0, "稍后", snooze)
            .build()
    }

    override fun onDestroy() {
        stopRunnable?.let { handler.removeCallbacks(it) }
        runCatching {
            ringtone?.stop()
            vibrator?.cancel()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AlarmRingingService"
        const val NOTIFICATION_ID = 990_020

        /**
         * 启动响铃服务。
         *
         * @return 是否成功把启动请求交给了系统；false 时调用方应把通知改发到带系统声音的兜底渠道。
         */
        fun start(context: Context, spec: ReminderSpec): Boolean {
            val intent = Intent(context, AlarmRingingService::class.java).apply {
                putExtra(ReminderReceiver.EXTRA_TYPE, spec.type.name)
                putExtra(ReminderReceiver.EXTRA_REF_ID, spec.refId)
                putExtra(ReminderReceiver.EXTRA_TITLE, spec.title)
                putExtra(ReminderReceiver.EXTRA_BODY, spec.body)
                putExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, ReminderScheduler.notificationIdFor(spec))
                spec.occurrenceDay?.let { putExtra(ReminderReceiver.EXTRA_OCCURRENCE_DAY, it) }
                if (spec.occurrenceTaskUuid.isNotBlank()) {
                    putExtra(ReminderReceiver.EXTRA_OCCURRENCE_TASK_UUID, spec.occurrenceTaskUuid)
                }
            }
            // Android 12+ 从后台启动前台服务有限制；精确闹钟触发的场景属于豁免，
            // 但非精确闹钟降级路径 / 厂商拦截仍可能失败：失败时不再只记日志，
            // 由调用方把通知改发到带系统闹钟音的兜底渠道。
            return runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Log.w(TAG, "启动闹铃服务失败（将退化用通知声音兜底）", it) }
                .isSuccess
        }

        /** 旧版/缺省调用没有显式带通知 id 时，按类型反推主通知 id。 */
        private fun defaultNotificationId(type: ReminderType, refId: Long): Int =
            if (type == ReminderType.POMODORO) {
                ReminderScheduler.POMODORO_NOTIFICATION_ID
            } else {
                ReminderSpec(type, refId, 0L, ReminderStrength.NOTIFICATION).requestCode
            }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, AlarmRingingService::class.java)) }
            runCatching {
                NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
            }
        }
    }
}
