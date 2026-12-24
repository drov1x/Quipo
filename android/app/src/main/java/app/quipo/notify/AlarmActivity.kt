package app.quipo.notify

import android.app.KeyguardManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.OnBackPressedCallback
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.quipo.ui.theme.ScheduleTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * 闹铃全屏界面：锁屏也能直接看到，必须点「完成 / 稍后 / 关闭」才走。
 */
class AlarmActivity : ComponentActivity() {

    companion object {
        const val EXTRA_SOFT = "extra_alarm_soft"
    }

    private val type: ReminderType by lazy {
        intent.getStringExtra(ReminderReceiver.EXTRA_TYPE)
            ?.let { name -> ReminderType.entries.firstOrNull { it.name == name } }
            ?: ReminderType.TASK
    }
    private val refId: Long by lazy { intent.getLongExtra(ReminderReceiver.EXTRA_REF_ID, -1L) }
    /** 重复任务的期；普通任务/旧通知为 null。 */
    private val occurrenceDay: Long? by lazy {
        intent.getLongExtra(ReminderReceiver.EXTRA_OCCURRENCE_DAY, Long.MIN_VALUE)
            .takeIf { it != Long.MIN_VALUE }
    }
    private val occurrenceTaskUuid: String by lazy {
        intent.getStringExtra(ReminderReceiver.EXTRA_OCCURRENCE_TASK_UUID).orEmpty()
    }
    private val title: String by lazy {
        intent.getStringExtra(ReminderReceiver.EXTRA_TITLE).orEmpty().ifBlank { "闹铃提醒" }
    }
    private val body: String by lazy { intent.getStringExtra(ReminderReceiver.EXTRA_BODY).orEmpty() }
    /**
     * 这张全屏卡对应的提醒通知 id（由通知的 fullScreenIntent / 响铃服务带进来）：
     * 完成/稍后/关闭时要把通知栏里那条一起收掉，否则闹铃/番茄提醒的通知会一直挂着。
     */
    private val notificationId: Int by lazy {
        val extra = intent.getIntExtra(ReminderActionReceiver.EXTRA_NOTIFICATION_ID, -1)
        if (extra >= 0) {
            extra
        } else if (type == ReminderType.POMODORO) {
            ReminderScheduler.POMODORO_NOTIFICATION_ID
        } else {
            ReminderSpec(type, refId, 0L, ReminderStrength.NOTIFICATION).requestCode
        }
    }
    /** 普通提醒（非闹铃）弹的"软"全屏：不响铃，30 秒后自动关。 */
    private val soft: Boolean by lazy { intent.getBooleanExtra(EXTRA_SOFT, false) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        // 返回键不能"默默关掉闹铃"：当成稍后处理，至少不会漏
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    snoozeAndFinish()
                }
            }
        )

        setContent {
            ScheduleTheme {
                AlarmScreen(
                    title = title,
                    body = body,
                    doneLabel = when (type) {
                        ReminderType.HABIT -> "打卡"
                        ReminderType.MEMO, ReminderType.POMODORO -> "知道了"
                        else -> "完成"
                    },
                    onDone = { finishWithAction(done = true) },
                    onSnooze = {
                        snoozeAndFinish()
                    },
                    onDismiss = { finishWithAction(done = false) }
                )
            }
        }

        if (soft) {
            // 普通提醒：亮屏展示 30 秒，用户不处理就自己关掉，不打扰
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                if (!isFinishing) finish()
            }, 30_000)
        }
    }

    private fun finishWithAction(done: Boolean) {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                if (done) ReminderActions.done(applicationContext, type, refId, occurrenceDay)
                else ReminderActions.silentDismiss(applicationContext, type, refId)
                ReminderScheduler.reconcile(applicationContext)
            }
            ReminderScheduler.cancelNotification(applicationContext, notificationId)
            AlarmRingingService.stop(applicationContext)
            ReminderSoundService.stop(applicationContext)
        }
        finish()
    }

    /** 稍后：按设置的间隔重排，并立刻停铃关页。返回键和「稍后提醒」都走这里。 */
    private fun snoozeAndFinish() {
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                // ToA §3.3：目标期已不合法（停止/改期/已完成/跳过）时静默丢弃，不再排稍后。
                if (ReminderActions.canSnooze(applicationContext, type, refId, occurrenceDay)) {
                    ReminderScheduler.snooze(
                        applicationContext,
                        ReminderSpec(
                            type = type,
                            refId = refId,
                            triggerAt = System.currentTimeMillis(),
                            strength = ReminderPrefs.strength(applicationContext, type),
                            title = title,
                            body = body,
                            occurrenceDay = occurrenceDay,
                            occurrenceTaskUuid = occurrenceTaskUuid
                        )
                    )
                }
            }
            ReminderScheduler.cancelNotification(applicationContext, notificationId)
            AlarmRingingService.stop(applicationContext)
            ReminderSoundService.stop(applicationContext)
        }
        finish()
    }

    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        runCatching {
            val keyguard = getSystemService(KeyguardManager::class.java)
            keyguard?.requestDismissKeyguard(this, null)
        }
    }
}

@Composable
private fun AlarmScreen(
    title: String,
    body: String,
    doneLabel: String,
    onDone: () -> Unit,
    onSnooze: () -> Unit,
    onDismiss: () -> Unit
) {
    Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF11131A)) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 28.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                text = LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm")),
                style = MaterialTheme.typography.displayLarge,
                color = Color.White,
                fontWeight = FontWeight.Light
            )
            Spacer(Modifier.height(28.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = Color.White,
                textAlign = TextAlign.Center
            )
            if (body.isNotBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = body,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.75f),
                    textAlign = TextAlign.Center
                )
            }
            Spacer(Modifier.height(44.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier
                        .weight(1f)
                        .height(56.dp)
                        .background(Color.White.copy(alpha = 0.1f), RoundedCornerShape(16.dp))
                ) {
                    Text("关闭", color = Color.White.copy(alpha = 0.85f))
                }
                Button(
                    onClick = onDone,
                    modifier = Modifier
                        .weight(1.4f)
                        .height(56.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    )
                ) {
                    Text(doneLabel, style = MaterialTheme.typography.titleMedium)
                }
            }
            Spacer(Modifier.height(12.dp))
            TextButton(onClick = onSnooze) {
                Text(
                    text = "稍后提醒",
                    color = Color.White.copy(alpha = 0.7f)
                )
            }
        }
    }
}
