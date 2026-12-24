package app.quipo.desktop

import app.quipo.core.TimetableSettings

/**
 * 课表设置被远端整行 LWW 替换时的一次性提示状态（设计 §2.3）。
 *
 * 只在「页面已有一份内存值 → 被另一设备的非默认值替换」时触发一次；本地保存
 * （origin 是本机）或值未变化时不打扰。不持久化、不提供恢复 UI。
 */
class TimetableRemoteHint {
    private var last: TimetableSettings? = null

    /** 返回 true 表示本次变化应显示一次提示。调用方负责展示并允许关闭。 */
    fun onSettings(settings: TimetableSettings, origin: String?, localDeviceId: String): Boolean {
        val previous = last
        last = settings
        if (previous == null || previous == settings) return false
        if (origin.isNullOrBlank() || origin == localDeviceId) return false
        if (settings == TimetableSettings()) return false
        return true
    }
}
