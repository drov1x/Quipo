package app.quipo.notify

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import app.quipo.notify.ReminderType

/**
 * 提醒可靠性检查：把"为什么收不到提醒"拆成一条条可验证的状态。
 *
 * 判定全部用标准 Android API（不假设厂商），厂商跳转只是"更省事的入口"。
 */
enum class HealthLevel { OK, WARN, BAD }

data class HealthItem(
    val title: String,
    val detail: String,
    val level: HealthLevel,
    /** 能直接修的话给个 Intent；不能就直接跳应用详情页。 */
    val fixIntent: Intent? = null
)

object ReminderHealth {

    fun canPostNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) return false
        }
        return androidx.core.app.NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun isIgnoringBattery(context: Context): Boolean = runCatching {
        context.getSystemService(PowerManager::class.java)
            ?.isIgnoringBatteryOptimizations(context.packageName) == true
    }.getOrDefault(false)

    fun isDndAccessGranted(context: Context): Boolean = runCatching {
        context.getSystemService(NotificationManager::class.java)
            ?.isNotificationPolicyAccessGranted == true
    }.getOrDefault(false)

    fun batteryOptimizationSettings(context: Context): Intent = batteryOptimizationIntent(context)

    fun exactAlarmSettings(context: Context): Intent = exactAlarmSettingsIntent(context)

    fun checks(context: Context): List<HealthItem> {
        val items = mutableListOf<HealthItem>()

        // 1. 通知权限
        items += if (canPostNotifications(context)) {
            HealthItem("通知权限", "已允许", HealthLevel.OK)
        } else {
            HealthItem(
                "通知权限",
                "系统没有允许本应用发通知，提醒不会出现",
                HealthLevel.BAD,
                appNotificationSettingsIntent(context)
            )
        }

        // 2. 系统渠道（提醒 / 静默 / 闹铃 + 两个声音兜底）是否被关或静音
        val channelIssues = NotificationChannels.describe(context)
        items += if (channelIssues.isEmpty()) {
            HealthItem("通知渠道", "提醒 / 静默 / 闹铃及声音兜底渠道都正常", HealthLevel.OK)
        } else {
            HealthItem(
                "通知渠道",
                channelIssues.joinToString("；") + "（系统设置 → 通知 → Quipo）",
                HealthLevel.WARN,
                appNotificationSettingsIntent(context)
            )
        }

        // 3. 精确闹钟
        items += if (ReminderScheduler.canScheduleExact(context)) {
            HealthItem("精确闹钟", "可以准点响", HealthLevel.OK)
        } else {
            HealthItem(
                "精确闹钟",
                "没有精确闹钟权限，提醒可能晚几分钟到几十分钟",
                HealthLevel.WARN,
                exactAlarmSettingsIntent(context)
            )
        }

        // 4. 电池优化
        val ignoring = runCatching {
            context.getSystemService(PowerManager::class.java)
                ?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.getOrDefault(false)
        items += if (ignoring) {
            HealthItem("电池优化", "已加入白名单", HealthLevel.OK)
        } else {
            HealthItem(
                "电池优化",
                "系统可能压后台，导致提醒延迟（建议允许不优化）",
                HealthLevel.WARN,
                batteryOptimizationIntent(context)
            )
        }

        // 5. 待机桶（28+）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val bucket = runCatching {
                val usm = context.getSystemService(android.app.usage.UsageStatsManager::class.java)
                usm?.appStandbyBucket ?: -1
            }.getOrDefault(-1)
            val bucketText = when (bucket) {
                0 -> "活跃"
                5 -> "经常使用"
                10 -> "常用"
                20 -> "极少使用（容易被限制）"
                30 -> "受限"
                40 -> "已停用"
                else -> "未知"
            }
            items += HealthItem(
                "后台活跃度",
                if (bucket >= 20) "系统把应用归为「$bucketText」，提醒可能被延迟" else bucketText,
                if (bucket >= 30) HealthLevel.BAD else if (bucket >= 20) HealthLevel.WARN else HealthLevel.OK
            )
        }

        // 6. 全屏闹铃（29+）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val canFullScreen = runCatching {
                context.getSystemService(NotificationManager::class.java)?.canUseFullScreenIntent() == true
            }.getOrDefault(false)
            items += if (canFullScreen) {
                HealthItem("全屏闹铃", "可以弹全屏", HealthLevel.OK)
            } else {
                HealthItem(
                    "全屏闹铃",
                    "没有全屏意图权限，闹铃会退化成普通通知",
                    HealthLevel.WARN,
                    fullScreenIntentSettingsIntent(context)
                )
            }
        }

        // 7. 闹钟音量：音量 0 时闹铃只会震动，用户会以为"闹铃不响"
        val alarmVolume = runCatching {
            context.getSystemService(android.media.AudioManager::class.java)
                ?.getStreamVolume(android.media.AudioManager.STREAM_ALARM)
        }.getOrNull() ?: -1
        items += if (alarmVolume > 0) {
            HealthItem("闹钟音量", "当前 ${alarmVolume} 级，闹铃能响", HealthLevel.OK)
        } else {
            HealthItem(
                "闹钟音量",
                "系统闹钟音量是 0，闹铃只会震动不会响",
                HealthLevel.BAD,
                soundSettingsIntent(context)
            )
        }

        // 8. 勿扰访问：只有拿到这个权限，闹铃渠道才能真正穿透免打扰
        if (ReminderPrefs.alarmBypassDnd(context)) {
            val granted = runCatching {
                context.getSystemService(NotificationManager::class.java)
                    ?.isNotificationPolicyAccessGranted == true
            }.getOrDefault(false)
            items += if (granted) {
                HealthItem("勿扰穿透", "已授权，闹铃可以穿透免打扰", HealthLevel.OK)
            } else {
                HealthItem(
                    "勿扰穿透",
                    "没有「勿扰访问」权限，闹铃可能被免打扰拦下",
                    HealthLevel.WARN,
                    notificationPolicyIntent()
                )
            }
        }

        return items
    }

    /** 厂商/ROM 的额外设置：不保证存在，能跳就跳。 */
    fun vendorHints(context: Context): List<HealthItem> {
        val hints = mutableListOf<HealthItem>()
        val manufacturer = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        val family = when {
            listOf("xiaomi", "redmi", "poco").any { manufacturer.contains(it) } -> "小米 / Redmi / POCO"
            listOf("huawei", "honor").any { manufacturer.contains(it) } -> "华为 / 荣耀"
            listOf("oppo", "oneplus", "realme").any { manufacturer.contains(it) } -> "OPPO / 一加 / realme"
            listOf("vivo", "iqoo").any { manufacturer.contains(it) } -> "vivo / iQOO"
            manufacturer.contains("samsung") -> "三星"
            manufacturer.contains("meizu") -> "魅族"
            listOf("zte", "nubia", "lenovo", "motorola").any { manufacturer.contains(it) } -> "中兴 / 努比亚 / 联想 / 摩托罗拉"
            listOf("tecno", "infinix", "itel").any { manufacturer.contains(it) } -> "传音"
            listOf("google", "pixel", "nothing", "sony", "asus", "nokia").any { manufacturer.contains(it) } -> "原生 Android"
            else -> null
        }
        hints += HealthItem(
            "当前设备",
            family ?: Build.MANUFACTURER + "（未收录的机型，用通用设置即可）",
            HealthLevel.OK
        )
        val candidates = VendorHints.backgroundCandidates(context)
        if (candidates.isEmpty()) {
            hints += HealthItem(
                "后台运行",
                "这台设备没有公开的跳转入口，请在系统设置里允许「自启动 / 后台运行 / 锁屏通知」",
                HealthLevel.WARN,
                appDetailsIntent(context)
            )
        } else {
            hints += HealthItem(
                "后台运行",
                "如果你用的是 ${family ?: "定制系统"}，建议手动允许「自启动 / 后台运行 / 锁屏显示通知」",
                HealthLevel.WARN,
                candidates.first()
            )
        }
        return hints
    }

    private fun channelName(type: ReminderType): String = when (type) {
        ReminderType.TASK -> "日程提醒"
        ReminderType.HABIT -> "习惯提醒"
        ReminderType.MEMO -> "备忘提醒"
        ReminderType.COURSE -> "上课提醒"
        ReminderType.POMODORO -> "番茄钟"
        ReminderType.DIGEST -> "汇总提醒"
    }

    fun appNotificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun exactAlarmSettingsIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            appDetailsIntent(context)
        }

    private fun batteryOptimizationIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun fullScreenIntentSettingsIntent(context: Context): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            appDetailsIntent(context)
        }

    private fun soundSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_SOUND_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun notificationPolicyIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}
