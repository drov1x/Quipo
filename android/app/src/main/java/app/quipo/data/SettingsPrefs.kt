package app.quipo.data

import android.content.Context

/**
 * 全局设置。
 *
 * 主题色已迁到同步门面 [AppearancePrefs]（F08）：这里只保留委托，其它键仍是本机 Prefs。
 */
object SettingsPrefs {

    private const val FILE = "settings"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_CARD_GLOW = "card_glow"
    private const val KEY_VIEW_MODE = "view_mode"
    private const val KEY_DOCK_ITEMS = "dock_items"
    private const val KEY_NOTIF_ASKED = "notif_asked"

    fun baseColorIndex(context: Context): Int = AppearancePrefs.baseColor(context)

    fun setBaseColorIndex(context: Context, index: Int) {
        AppearancePrefs.setBaseColor(context, index)
    }

    /** 0 = 跟随系统（默认），1 = 浅色，2 = 深色。 */
    fun themeMode(context: Context): Int =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_THEME_MODE, 0)

    fun setThemeMode(context: Context, mode: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_THEME_MODE, mode).apply()
    }

    /**
     * 日程卡片的归属色表现方式：
     * 0 = 不显示，1 = 外发光（默认），2 = 右缘线性渐变，3 = 右下角光弧。
     */
    fun cardGlow(context: Context): Int =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_CARD_GLOW, 1)

    fun setCardGlow(context: Context, style: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_CARD_GLOW, style).apply()
    }

    /** 视图页上次用的模式：0 月 / 1 周 / 2 日（跨进程保留）。 */
    fun viewMode(context: Context): Int =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(KEY_VIEW_MODE, 0)

    fun setViewMode(context: Context, mode: Int) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putInt(KEY_VIEW_MODE, mode).apply()
    }

    /** 底栏放哪些页面，逗号分隔的页面 id；空串表示用默认。 */
    fun dockItems(context: Context): String =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .getString(KEY_DOCK_ITEMS, "") ?: ""

    /** 通知权限是否已经问过：问过一次就不再弹，避免每次启动都糊一个系统框。 */
    fun notifAsked(context: Context): Boolean =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_NOTIF_ASKED, false)

    fun setNotifAsked(context: Context) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_NOTIF_ASKED, true).apply()
    }

    fun setDockItems(context: Context, ids: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_DOCK_ITEMS, ids).apply()
    }
}
