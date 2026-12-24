package app.quipo.notify

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * 厂商后台设置入口表（数据驱动，尽力而为）。
 *
 * 原则：
 * - 先按厂商给候选 Intent，逐个 resolve + try/catch；
 * - 全部失败 → 调用方回退到"应用详情页 + 文字说明"，**不崩、不假设某一家**；
 * - 名单只影响"能不能一步跳到位"，不影响提醒本身能否工作（那是 §可靠性四道保险的事）。
 */
object VendorHints {

    private data class Candidate(val pkg: String, val cls: String, val action: String? = null)

    fun backgroundCandidates(context: Context): List<Intent> {
        val manufacturer = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        val raw = when {
            listOf("xiaomi", "redmi", "poco").any { manufacturer.contains(it) } -> listOf(
                Candidate("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                Candidate("com.miui.securitycenter", "com.miui.powercenter.PowerSettings"),
                Candidate("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
            )

            listOf("huawei", "honor").any { manufacturer.contains(it) } -> listOf(
                Candidate(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                ),
                Candidate(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.optimize.process.ProtectActivity"
                ),
                Candidate(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"
                )
            )

            listOf("oppo", "oneplus", "realme").any { manufacturer.contains(it) } -> listOf(
                Candidate("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                Candidate("com.oplus.safecenter", "com.oplus.safecenter.apps.startup.StartupAppListActivity"),
                Candidate("com.coloros.safecenter", "com.coloros.safecenter.startupapp.AppListActivity"),
                Candidate("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity")
            )

            listOf("vivo", "iqoo").any { manufacturer.contains(it) } -> listOf(
                Candidate("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                Candidate("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
                Candidate("com.vivo.abe", "com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity")
            )

            manufacturer.contains("samsung") -> listOf(
                Candidate("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
                Candidate("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity")
            )

            manufacturer.contains("meizu") -> listOf(
                Candidate("com.meizu.safe", "com.meizu.safe.permission.SmartBGActivity"),
                Candidate("com.meizu.safe", "com.meizu.safe.security.SHOW_APPSEC")
            )

            listOf("zte", "nubia", "lenovo", "motorola", "tecno", "infinix", "itel")
                .any { manufacturer.contains(it) } -> listOf(
                Candidate("com.zte.heartyservice", "com.zte.heartyservice.setting.ClearMemoryActivity"),
                Candidate("com.transsion.phonemaster", "com.transsion.phonemaster.activitys.main.HomeActivity")
            )

            else -> emptyList()
        }

        val intents = raw.mapNotNull { candidate ->
            runCatching {
                val intent = if (candidate.action != null) {
                    Intent(candidate.action)
                } else {
                    Intent().setComponent(ComponentName(candidate.pkg, candidate.cls))
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (intent.resolveActivity(context.packageManager) == null) null else intent
            }.getOrNull()
        }.toMutableList()

        // 通用兜底：各家都有的「应用详情页」，用户能从这里进通知/电池/权限
        intents += Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return intents
    }

    fun packageName(): String = "app.quipo"

    /**
     * 直接打开本应用的「权限管理」页（MIUI/HyperOS 的 自启动 / 后台弹出界面 / 锁屏显示 都在这里）。
     *
     * 这类权限没有标准 API，只能跳过去让用户点一次；跳不到就回退应用详情页。
     */
    fun permissionEditor(context: Context): Intent {
        val candidates = buildList {
            // MIUI / HyperOS
            add(
                Intent("miui.intent.action.APP_PERM_EDITOR").apply {
                    putExtra("extra_pkgname", context.packageName)
                    putExtra("extra_uid", context.applicationInfo.uid)
                }
            )
            // 部分 ROM 的应用权限页
            add(
                Intent("com.android.settings.applications.appinfo.AppInfoDashboardActivity").apply {
                    setPackage("com.android.settings")
                }
            )
        }.map { it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }

        return candidates.firstOrNull { intent ->
            runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
        } ?: appDetails(context)
    }

    fun appDetails(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun notificationSettings(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun batterySettings(context: Context): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
}
