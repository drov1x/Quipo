package app.quipo.ui.settings

import android.app.Activity
import android.content.Intent
import android.media.RingtoneManager
import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.quipo.domain.formatMinuteOfDay
import app.quipo.notify.HealthItem
import app.quipo.notify.HealthLevel
import app.quipo.notify.NotificationChannels
import app.quipo.notify.ReminderHealth
import app.quipo.notify.ReminderPrefs
import app.quipo.notify.ReminderScheduler
import app.quipo.notify.ReminderStrength
import app.quipo.notify.ReminderType
import app.quipo.notify.VendorHints
import app.quipo.ui.components.SectionHeader
import app.quipo.ui.theme.Space
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 提醒设置：分类开关与强度、声音、免打扰、可靠性检查、测试。
 *
 * 统计/提醒都不进同步：每台设备怎么响，是设备自己的事。
 */
@Composable
fun ReminderSettingsScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    var minutePicker by remember { mutableStateOf<MinutePickerTarget?>(null) }

    // 读一次偏好，tick 变化时重读（改了开关要立刻反映）
    val enabled = remember(tick) { ReminderPrefs.enabled(context) }
    val typeEnabled = remember(tick) {
        ReminderType.entries.associateWith { ReminderPrefs.typeEnabled(context, it) }
    }
    val strengths = remember(tick) {
        ReminderType.entries.associateWith { ReminderPrefs.strength(context, it) }
    }
    val quietEnabled = remember(tick) { ReminderPrefs.quietEnabled(context) }
    val quietStart = remember(tick) { ReminderPrefs.quietStart(context) }
    val quietEnd = remember(tick) { ReminderPrefs.quietEnd(context) }
    val bypassDnd = remember(tick) { ReminderPrefs.alarmBypassDnd(context) }
    val vibrate = remember(tick) { ReminderPrefs.vibrate(context) }
    val wakeScreen = remember(tick) { ReminderPrefs.wakeScreen(context) }
    val snooze = remember(tick) { ReminderPrefs.snoozeMinutes(context) }
    val ring = remember(tick) { ReminderPrefs.ringSeconds(context) }
    val notifSound = remember(tick) { ReminderPrefs.notifSound(context) }
    val alarmSound = remember(tick) { ReminderPrefs.alarmSound(context) }
    val courseMinutes = remember(tick) { ReminderPrefs.courseMinutes(context) }
    val digestEvening = remember(tick) { ReminderPrefs.digestEvening(context) }
    val digestEveningMinute = remember(tick) { ReminderPrefs.digestEveningMinute(context) }
    val digestMorning = remember(tick) { ReminderPrefs.digestMorning(context) }
    val digestMorningMinute = remember(tick) { ReminderPrefs.digestMorningMinute(context) }
    val weeklyReview = remember(tick) { ReminderPrefs.weeklyReview(context) }
    val weeklyReviewMinute = remember(tick) { ReminderPrefs.weeklyReviewMinute(context) }
    val health = remember(tick) { ReminderHealth.checks(context) + ReminderHealth.vendorHints(context) }
    val notifAllowed = remember(tick) { ReminderHealth.canPostNotifications(context) }
    val ignoringBattery = remember(tick) { ReminderHealth.isIgnoringBattery(context) }
    val dndGranted = remember(tick) { ReminderHealth.isDndAccessGranted(context) }
    val exactAlarmOk = remember(tick) { ReminderScheduler.canScheduleExact(context) }

    fun refreshScheduling() {
        tick++
        CoroutineScope(Dispatchers.IO).launch {
            NotificationChannels.ensure(context)
            ReminderScheduler.reconcile(context)
        }
    }

    fun applyChannelChange() {
        // 声音/震动改过之后渠道要重建，否则系统里还是旧设置
        ReminderPrefs.bumpChannelVersion(context)
        refreshScheduling()
    }

    /*
     * 从系统设置页返回（勿扰访问、通知权限、精确闹钟等授权）时重新检测：
     * 勿扰访问往往是用户之后才授予的，渠道的 bypassDnd 只能在创建时设置，
     * 所以回到本页必须再走一次 ensure（指纹变化会重建闹铃渠道）并刷新健康检查。
     */
    val lifecycleOwner = context as? androidx.lifecycle.LifecycleOwner
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                refreshScheduling()
            }
        }
        lifecycleOwner?.lifecycle?.addObserver(observer)
        onDispose { lifecycleOwner?.lifecycle?.removeObserver(observer) }
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        tick++
        refreshScheduling()
    }

    val notifSoundPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.getParcelableExtra<android.net.Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            ReminderPrefs.setNotifSound(context, uri?.toString())
            // 提示音只影响「兜底渠道」的系统声音（指纹里带声音 uri，ensure 会自动只重建兜底渠道），
            // 主渠道保持静音、声音由 App 自己播，不必升版本把用户对主渠道的手动设置重置掉。
            refreshScheduling()
        }
    }
    val alarmSoundPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val uri = result.data?.getParcelableExtra<android.net.Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            ReminderPrefs.setAlarmSound(context, uri?.toString())
            refreshScheduling()
        }
    }

    fun pickRingtone(launcher: androidx.activity.result.ActivityResultLauncher<Intent>, current: String?, type: Int) {
        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, type)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            putExtra(
                RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI,
                RingtoneManager.getDefaultUri(type)
            )
            putExtra(
                RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
                current?.let { android.net.Uri.parse(it) }
            )
        }
        runCatching { launcher.launch(intent) }
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.s, end = Space.pageGutter, top = Space.pageTop),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                text = "提醒",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = Space.pageGutter,
                end = Space.pageGutter,
                top = Space.xs,
                bottom = Space.listBottom
            ),
            verticalArrangement = Arrangement.spacedBy(Space.s)
        ) {
            item {
                GroupCard {
                    SwitchRow(
                        title = "允许提醒",
                        subtitle = "总开关；关掉后所有提醒都不再响",
                        checked = enabled,
                        onCheckedChange = {
                            ReminderPrefs.setEnabled(context, it)
                            refreshScheduling()
                        }
                    )
                }
            }

            item { SectionHeader("分类") }
            item {
                GroupCard {
                    CategoryRow(
                        label = "日程提醒",
                        checked = typeEnabled[ReminderType.TASK] == true,
                        onChecked = {
                            ReminderPrefs.setTypeEnabled(context, ReminderType.TASK, it)
                            refreshScheduling()
                        }
                    )
                    StrengthRow(
                        strength = strengths[ReminderType.TASK] ?: ReminderStrength.NOTIFICATION,
                        enabled = enabled && typeEnabled[ReminderType.TASK] == true,
                        onPick = {
                            ReminderPrefs.setStrength(context, ReminderType.TASK, it)
                            refreshScheduling()
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    CategoryRow(
                        label = "习惯提醒",
                        checked = typeEnabled[ReminderType.HABIT] == true,
                        onChecked = {
                            ReminderPrefs.setTypeEnabled(context, ReminderType.HABIT, it)
                            refreshScheduling()
                        }
                    )
                    StrengthRow(
                        strength = strengths[ReminderType.HABIT] ?: ReminderStrength.NOTIFICATION,
                        enabled = enabled && typeEnabled[ReminderType.HABIT] == true,
                        onPick = {
                            ReminderPrefs.setStrength(context, ReminderType.HABIT, it)
                            refreshScheduling()
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    CategoryRow(
                        label = "备忘提醒",
                        checked = typeEnabled[ReminderType.MEMO] == true,
                        onChecked = {
                            ReminderPrefs.setTypeEnabled(context, ReminderType.MEMO, it)
                            refreshScheduling()
                        }
                    )
                    StrengthRow(
                        strength = strengths[ReminderType.MEMO] ?: ReminderStrength.NOTIFICATION,
                        enabled = enabled && typeEnabled[ReminderType.MEMO] == true,
                        onPick = {
                            ReminderPrefs.setStrength(context, ReminderType.MEMO, it)
                            refreshScheduling()
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                    CategoryRow(
                        label = "番茄钟结束",
                        checked = typeEnabled[ReminderType.POMODORO] == true,
                        onChecked = {
                            ReminderPrefs.setTypeEnabled(context, ReminderType.POMODORO, it)
                            refreshScheduling()
                        }
                    )
                    StrengthRow(
                        strength = strengths[ReminderType.POMODORO] ?: ReminderStrength.NOTIFICATION,
                        enabled = enabled && typeEnabled[ReminderType.POMODORO] == true,
                        onPick = {
                            ReminderPrefs.setStrength(context, ReminderType.POMODORO, it)
                            refreshScheduling()
                        }
                    )
                }
            }

            item {
                GroupCard {
                    CategoryRow(
                        label = "上课提醒",
                        checked = typeEnabled[ReminderType.COURSE] == true,
                        onChecked = {
                            ReminderPrefs.setTypeEnabled(context, ReminderType.COURSE, it)
                            refreshScheduling()
                        }
                    )
                    ValueRow(
                        title = "提前多少分钟",
                        value = "$courseMinutes 分钟",
                        onClick = {
                            minutePicker = MinutePickerTarget.COURSE
                        }
                    )
                }
            }

            item { SectionHeader("汇总") }
            item {
                GroupCard {
                    CategoryRow(
                        label = "汇总提醒",
                        checked = typeEnabled[ReminderType.DIGEST] == true,
                        onChecked = {
                            ReminderPrefs.setTypeEnabled(context, ReminderType.DIGEST, it)
                            refreshScheduling()
                        }
                    )
                    SwitchRow(
                        title = "晚间盘点",
                        subtitle = "提醒今天还剩多少没做",
                        checked = digestEvening,
                        onCheckedChange = {
                            ReminderPrefs.setDigestEvening(context, it)
                            refreshScheduling()
                        },
                        trailingValue = formatMinuteOfDay(digestEveningMinute),
                        onValueClick = { minutePicker = MinutePickerTarget.EVENING }
                    )
                    SwitchRow(
                        title = "早间安排",
                        subtitle = "早上看一眼今天的日程",
                        checked = digestMorning,
                        onCheckedChange = {
                            ReminderPrefs.setDigestMorning(context, it)
                            refreshScheduling()
                        },
                        trailingValue = formatMinuteOfDay(digestMorningMinute),
                        onValueClick = { minutePicker = MinutePickerTarget.MORNING }
                    )
                    SwitchRow(
                        title = "周日回顾",
                        subtitle = "一周完成了多少",
                        checked = weeklyReview,
                        onCheckedChange = {
                            ReminderPrefs.setWeeklyReview(context, it)
                            refreshScheduling()
                        },
                        trailingValue = formatMinuteOfDay(weeklyReviewMinute),
                        onValueClick = { minutePicker = MinutePickerTarget.WEEKLY }
                    )
                }
            }

            item { SectionHeader("声音与震动") }
            item {
                GroupCard {
                    ValueRow(
                        title = "提示音",
                        value = if (notifSound == null) "跟随系统" else "自定义",
                        onClick = {
                            pickRingtone(
                                notifSoundPicker,
                                notifSound,
                                RingtoneManager.TYPE_NOTIFICATION
                            )
                        }
                    )
                    ValueRow(
                        title = "闹铃音",
                        value = if (alarmSound == null) "系统闹钟音" else "自定义",
                        onClick = {
                            pickRingtone(
                                alarmSoundPicker,
                                alarmSound,
                                RingtoneManager.TYPE_ALARM
                            )
                        }
                    )
                    SwitchRow(
                        title = "震动",
                        subtitle = null,
                        checked = vibrate,
                        onCheckedChange = {
                            ReminderPrefs.setVibrate(context, it)
                            applyChannelChange()
                        }
                    )
                    SwitchRow(
                        title = "提醒时点亮屏幕",
                        subtitle = "亮屏并弹一张提醒卡（只在息屏/锁屏时才会弹，不会打断你用手机）",
                        checked = wakeScreen,
                        onCheckedChange = {
                            ReminderPrefs.setWakeScreen(context, it)
                            tick++
                        }
                    )
                    ValueRow(
                        title = "试听提示音",
                        value = "试听",
                        onClick = {
                            runCatching {
                                val uri = ReminderPrefs.notifSound(context)?.let { android.net.Uri.parse(it) }
                                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                                val tone = RingtoneManager.getRingtone(context, uri)
                                tone.audioAttributes = android.media.AudioAttributes.Builder()
                                    .setUsage(android.media.AudioAttributes.USAGE_ALARM)
                                    .build()
                                tone.play()
                                android.os.Handler(android.os.Looper.getMainLooper())
                                    .postDelayed({ runCatching { tone.stop() } }, 3000)
                            }
                        }
                    )
                    ValueRow(
                        title = "闹铃响铃时长",
                        value = if (ring >= 300) "持续到处理" else "$ring 秒",
                        onClick = { minutePicker = MinutePickerTarget.RING }
                    )
                    ValueRow(
                        title = "稍后提醒间隔",
                        value = "$snooze 分钟",
                        onClick = { minutePicker = MinutePickerTarget.SNOOZE }
                    )
                }
            }

            item { SectionHeader("免打扰") }
            item {
                GroupCard {
                    SwitchRow(
                        title = "免打扰时段",
                        subtitle = "这段时间里的普通提醒会静默，闹铃不受影响",
                        checked = quietEnabled,
                        onCheckedChange = {
                            ReminderPrefs.setQuietEnabled(context, it)
                            tick++
                        }
                    )
                    ValueRow(
                        title = "开始",
                        value = formatMinuteOfDay(quietStart),
                        onClick = { minutePicker = MinutePickerTarget.QUIET_START }
                    )
                    ValueRow(
                        title = "结束",
                        value = formatMinuteOfDay(quietEnd),
                        onClick = { minutePicker = MinutePickerTarget.QUIET_END }
                    )
                    SwitchRow(
                        title = "闹铃穿透免打扰",
                        subtitle = "需要系统授予「勿扰访问」权限",
                        checked = bypassDnd,
                        onCheckedChange = {
                            ReminderPrefs.setAlarmBypassDnd(context, it)
                            applyChannelChange()
                            // 打开时如果还没授权，直接带用户去授（否则这个开关是假的）
                            if (it) {
                                val granted = runCatching {
                                    context.getSystemService(android.app.NotificationManager::class.java)
                                        ?.isNotificationPolicyAccessGranted == true
                                }.getOrDefault(false)
                                if (!granted) {
                                    runCatching {
                                        context.startActivity(ReminderHealth.notificationPolicyIntent())
                                    }
                                }
                            }
                        }
                    )
                }
            }

            item { SectionHeader("可靠性检查") }
            // 系统权限一次要齐：锁屏显示、后台弹出界面这类没有标准 API，
            // 统一给一个"权限管理"入口，用户点一次就都看到了。
            item {
                GroupCard {
                    ValueRow(
                        title = "通知权限",
                        value = if (notifAllowed) "已允许" else "未允许 · 去开启",
                        onClick = {
                            if (notifAllowed) {
                                runCatching { context.startActivity(VendorHints.notificationSettings(context)) }
                            } else {
                                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            tick++
                        }
                    )
                    ValueRow(
                        title = "权限管理（自启动 / 后台弹出 / 锁屏显示）",
                        value = "打开",
                        onClick = {
                            runCatching { context.startActivity(VendorHints.permissionEditor(context)) }
                            tick++
                        }
                    )
                    ValueRow(
                        title = "电池优化",
                        value = if (ignoringBattery) "已加入白名单" else "去设置",
                        onClick = {
                            runCatching { context.startActivity(ReminderHealth.batteryOptimizationSettings(context)) }
                            tick++
                        }
                    )
                    ValueRow(
                        title = "勿扰访问",
                        value = if (dndGranted) "已授权" else "去授权",
                        onClick = {
                            runCatching { context.startActivity(ReminderHealth.notificationPolicyIntent()) }
                            tick++
                        }
                    )
                    ValueRow(
                        title = "精确闹钟",
                        value = if (exactAlarmOk) "已允许" else "去开启",
                        onClick = {
                            runCatching {
                                context.startActivity(ReminderHealth.exactAlarmSettings(context))
                            }
                            tick++
                        }
                    )
                }
            }
            item {
                GroupCard {
                    health.forEach { item ->
                        HealthRow(
                            item = item,
                            onFix = {
                                item.fixIntent?.let { intent ->
                                    runCatching { context.startActivity(intent) }
                                }
                                tick++
                            }
                        )
                    }
                }
            }

            item {
                GroupCard {
                    ValueRow(
                        title = "立即测试一条提醒",
                        value = "试试",
                        onClick = {
                            ReminderScheduler.testNow(context, alarm = false)
                        }
                    )
                    ValueRow(
                        title = "立即测试闹铃",
                        value = "试试",
                        onClick = {
                            ReminderScheduler.testNow(context, alarm = true)
                        }
                    )
                    ValueRow(
                        title = "60 秒后测试（请切到后台等它响）",
                        value = "开始",
                        onClick = {
                            ReminderScheduler.scheduleTestIn(context, 60, alarm = false)
                        }
                    )
                    ValueRow(
                        title = "10 秒后测试闹铃（锁屏验证）",
                        value = "开始",
                        onClick = {
                            ReminderScheduler.scheduleTestIn(context, 10, alarm = true)
                        }
                    )
                }
            }

            item {
                Text(
                    text = "提醒是本地计算、不参与同步；每台设备的声音/免打扰都可以单独设置。\n" +
                        "系统通知里保留「提醒 / 静默提醒 / 闹铃」三个主渠道（另有两个「声音兜底」渠道，" +
                        "App 无法自己播放声音时由系统出声），具体分类开关都在这一页。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Space.xs, vertical = Space.s)
                )
            }
        }
    }

    minutePicker?.let { target ->
        MinutePickerDialog(
            title = target.title,
            onDismiss = { minutePicker = null },
            options = target.options,
            current = when (target) {
                MinutePickerTarget.QUIET_START -> quietStart
                MinutePickerTarget.QUIET_END -> quietEnd
                MinutePickerTarget.EVENING -> digestEveningMinute
                MinutePickerTarget.MORNING -> digestMorningMinute
                MinutePickerTarget.WEEKLY -> weeklyReviewMinute
                MinutePickerTarget.COURSE -> courseMinutes
                MinutePickerTarget.SNOOZE -> snooze
                MinutePickerTarget.RING -> ring
            },
            onPick = { value ->
                when (target) {
                    MinutePickerTarget.QUIET_START -> ReminderPrefs.setQuietStart(context, value)
                    MinutePickerTarget.QUIET_END -> ReminderPrefs.setQuietEnd(context, value)
                    MinutePickerTarget.EVENING -> ReminderPrefs.setDigestEveningMinute(context, value)
                    MinutePickerTarget.MORNING -> ReminderPrefs.setDigestMorningMinute(context, value)
                    MinutePickerTarget.WEEKLY -> ReminderPrefs.setWeeklyReviewMinute(context, value)
                    MinutePickerTarget.COURSE -> ReminderPrefs.setCourseMinutes(context, value)
                    MinutePickerTarget.SNOOZE -> ReminderPrefs.setSnoozeMinutes(context, value)
                    MinutePickerTarget.RING -> ReminderPrefs.setRingSeconds(context, value)
                }
                minutePicker = null
                refreshScheduling()
            }
        )
    }
}

private enum class MinutePickerTarget(val title: String) {
    QUIET_START("免打扰开始"),
    QUIET_END("免打扰结束"),
    EVENING("晚间盘点时间"),
    MORNING("早间安排时间"),
    WEEKLY("周日回顾时间"),
    COURSE("上课提前几分钟"),
    SNOOZE("稍后提醒间隔"),
    RING("闹铃响铃时长");

    val options: List<Int>
        get() = when (this) {
            QUIET_START, QUIET_END, EVENING, MORNING, WEEKLY ->
                (0 until 24).flatMap { hour -> listOf(hour * 60, hour * 60 + 30) }
            COURSE -> listOf(0, 5, 10, 15, 20, 30)
            SNOOZE -> listOf(5, 10, 15, 20, 30)
            RING -> listOf(15, 30, 60, 120, 300)
        }

    fun label(value: Int): String = when (this) {
        QUIET_START, QUIET_END, EVENING, MORNING, WEEKLY -> formatMinuteOfDay(value)
        COURSE -> if (value == 0) "到了再提醒" else "$value 分钟"
        SNOOZE -> "$value 分钟"
        RING -> if (value >= 300) "持续到处理" else "$value 秒"
    }
}

// ---------------- 小部件 ----------------

@Composable
private fun GroupCard(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(vertical = Space.xs)) { content() }
    }
}

@Composable
private fun CategoryRow(label: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.m, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        Switch(checked = checked, onCheckedChange = onChecked)
    }
}

@Composable
private fun StrengthRow(
    strength: ReminderStrength,
    enabled: Boolean,
    onPick: (ReminderStrength) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = Space.m, end = Space.m, bottom = Space.xs),
        horizontalArrangement = Arrangement.spacedBy(Space.xs)
    ) {
        ReminderStrength.entries.forEach { option ->
            val selected = option == strength
            val label = when (option) {
                ReminderStrength.SILENT -> "静默"
                ReminderStrength.NOTIFICATION -> "提示音"
                ReminderStrength.ALARM -> "闹铃"
            }
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = when {
                    !enabled -> MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.5f)
                    selected -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.surfaceContainerHigh
                },
                modifier = Modifier
                    .weight(1f)
                    .then(if (enabled) Modifier.clickable { onPick(option) } else Modifier)
                    .height(34.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelMedium,
                        color = when {
                            !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            selected -> MaterialTheme.colorScheme.onPrimary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    trailingValue: String? = null,
    onValueClick: (() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.m, vertical = Space.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (trailingValue != null) {
            TextButton(onClick = { onValueClick?.invoke() }) {
                Text(trailingValue, style = MaterialTheme.typography.labelMedium)
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ValueRow(title: String, value: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Space.m, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary
        )
        Spacer(Modifier.width(Space.xs))
        Text(
            text = "›",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun HealthRow(item: HealthItem, onFix: () -> Unit) {
    val color = when (item.level) {
        HealthLevel.OK -> MaterialTheme.colorScheme.primary
        HealthLevel.WARN -> MaterialTheme.colorScheme.tertiary
        HealthLevel.BAD -> MaterialTheme.colorScheme.error
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.m, vertical = Space.s),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(color)
        )
        Spacer(Modifier.width(Space.s))
        Column(Modifier.weight(1f)) {
            Text(
                text = item.title,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = item.detail,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (item.fixIntent != null && item.level != HealthLevel.OK) {
            TextButton(onClick = onFix) { Text("去处理") }
        }
    }
}

@Composable
private fun MinutePickerDialog(
    title: String,
    options: List<Int>,
    current: Int,
    onPick: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    val target = remember(title) {
        MinutePickerTarget.entries.firstOrNull { it.title == title }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            LazyColumn(Modifier.height(380.dp)) {
                items(options.size) { index ->
                    val value = options[index]
                    val label = target?.label(value) ?: value.toString()
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onPick(value) }
                            .background(
                                if (value == current) MaterialTheme.colorScheme.primaryContainer
                                else androidx.compose.ui.graphics.Color.Transparent
                            )
                            .padding(horizontal = Space.m, vertical = Space.m),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.weight(1f)
                        )
                        if (value == current) {
                            Text(
                                text = "✓",
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}
