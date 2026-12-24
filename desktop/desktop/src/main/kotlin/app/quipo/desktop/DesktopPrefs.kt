package app.quipo.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.quipo.core.Store
import kotlin.jvm.JvmName

/**
 * 桌面端本地偏好。
 *
 * [closeToTray] 存在 Store 的 meta 表里；[autostart] 以 Windows 注册表为准，
 * 启动时读取一次，用户切换时再写。开发模式下 [autostartSupported] 为 false，
 * 不会写注册表。
 */
class DesktopPrefs(private val store: Store) {
    /** 关闭窗口时最小化到托盘；默认开（meta close_to_tray 缺省视为 "1"）。 */
    var closeToTray by mutableStateOf(store.getMeta(KEY_CLOSE_TO_TRAY) != "0")
        private set

    /** 开机自启状态（以注册表为准，启动时读取一次）。 */
    var autostart by mutableStateOf(runCatching { Autostart.isEnabled() }.getOrDefault(false))
        private set

    /** 当前是否支持写注册表（打包版；开发模式 false）。 */
    val autostartSupported: Boolean =
        runCatching { Autostart.isSupported() }.getOrDefault(false)

    @JvmName("applyCloseToTray")
    fun setCloseToTray(value: Boolean) {
        closeToTray = value
        store.setMeta(KEY_CLOSE_TO_TRAY, if (value) "1" else "0")
    }

    /**
     * 开启/关闭开机自启。
     * 只有注册表写入成功才更新 [autostart]；失败时返回带中文原因的 failure。
     */
    fun setAutostart(value: Boolean): Result<Unit> {
        val result = runCatching { Autostart.setEnabled(value) }
            .getOrElse { Result.failure(it) }
        if (result.isSuccess) autostart = value
        return result
    }

    /** 重新查询注册表里的开机自启状态。 */
    fun refreshAutostart() {
        autostart = runCatching { Autostart.isEnabled() }.getOrDefault(false)
    }

    private companion object {
        const val KEY_CLOSE_TO_TRAY = "close_to_tray"
    }
}
