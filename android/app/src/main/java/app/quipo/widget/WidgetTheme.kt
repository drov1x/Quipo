package app.quipo.widget

import android.content.Context
import android.content.res.Configuration
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import app.quipo.R
import app.quipo.data.SettingsPrefs
import app.quipo.domain.Quadrant
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.QuadrantPalette

/**
 * 小组件的取色（非 Composable）：把应用主题里的颜色映射成 RemoteViews 能用的 ARGB。
 *
 * 深浅色必须跟随 **App 设置**（[SettingsPrefs.themeMode]：0 跟随系统 / 1 浅色 / 2 深色），
 * 不能只靠 `values-night`：RemoteViews 由 launcher 进程 inflate，资源限定符跟的是 launcher/系统，
 * 而 App 允许强制浅色或深色。所以每个颜色/背景都由 Provider 显式写进 RemoteViews
 * （[applyOuterCard] / [applyInnerCard] / 各 setTextColor）。
 *
 * - 强调色 = 用户选的基础色（[SettingsPrefs.baseColorIndex] → [ListPalette]），与 `Theme.kt` 的
 *   primary 一致（深浅色都用同一个基础色，App 本身也没有在深色下换色）；
 * - 正文/次要色是不随基础色变的中性色，保证任何基础色下都可读；
 * - 四象限色与应用的四象限页一致：Q1 红 / Q2 琥珀 / Q3 蓝 / Q4 中性灰（Q4 不再用绿色）。
 */
object WidgetTheme {

    // ---- 浅色（与应用 M3 中性色一致，见 Theme.kt 的 Radix Slate） ----
    private const val LIGHT_SURFACE = 0xFFFFFFFF.toInt()
    private const val LIGHT_TEXT = 0xFF1C2024.toInt()
    private const val LIGHT_TEXT_SECONDARY = 0xFF60646C.toInt()
    private const val LIGHT_INNER = 0xFFF0F0F3.toInt()
    private const val LIGHT_TRACK = 0x0F000000
    private const val LIGHT_RING_TRACK = 0xFFE4E4E8.toInt()

    // ---- 深色 ----
    private const val DARK_SURFACE = 0xFF18191B.toInt()
    private const val DARK_TEXT = 0xFFEDEEF0.toInt()
    private const val DARK_TEXT_SECONDARY = 0xFFB0B4BA.toInt()
    private const val DARK_INNER = 0xFF212225.toInt()
    private const val DARK_TRACK = 0x1FFFFFFF
    private const val DARK_RING_TRACK = 0xFF2E3135.toInt()

    /** App 设置里的深浅色；themeMode=0 时跟随系统当前配置。 */
    fun isDark(context: Context): Boolean = when (SettingsPrefs.themeMode(context)) {
        1 -> false
        2 -> true
        else -> (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    fun surface(context: Context): Int = if (isDark(context)) DARK_SURFACE else LIGHT_SURFACE

    fun text(context: Context): Int = if (isDark(context)) DARK_TEXT else LIGHT_TEXT

    fun textSecondary(context: Context): Int =
        if (isDark(context)) DARK_TEXT_SECONDARY else LIGHT_TEXT_SECONDARY

    fun innerSurface(context: Context): Int = if (isDark(context)) DARK_INNER else LIGHT_INNER

    fun track(context: Context): Int = if (isDark(context)) DARK_TRACK else LIGHT_TRACK

    /** 番茄进度环的轨道色（位图要有透明底，所以用不透明的中性灰而不是半透明黑/白）。 */
    fun ringTrack(context: Context): Int =
        if (isDark(context)) DARK_RING_TRACK else LIGHT_RING_TRACK

    /** 强调色 = 基础色；深浅色相同（App 的 ScheduleTheme 也是这样）。 */
    fun accent(context: Context): Int =
        ListPalette.color(SettingsPrefs.baseColorIndex(context)).toArgb()

    /**
     * 四象限圆点色：与应用同一取色源（[QuadrantPalette]），Q4 = 中性灰。
     * 深浅色不同（尤其 Q4），调用方必须传当前 App 主题的 [dark]。
     */
    fun quadrantColor(quadrant: Quadrant, dark: Boolean): Int =
        QuadrantPalette.accent(quadrant, dark).toArgb()

    /**
     * 外卡背景：显式按 App 设置选浅/深 drawable。
     *
     * RemoteViews 支持调用 View 上带 @RemotableViewMethod 的 setBackgroundResource，
     * 所以用 setInt(id, "setBackgroundResource", resId)，不依赖 launcher 侧的资源限定符。
     */
    fun applyOuterCard(context: Context, views: RemoteViews, viewId: Int) {
        views.setInt(
            viewId,
            "setBackgroundResource",
            if (isDark(context)) R.drawable.widget_card_bg_dark else R.drawable.widget_card_bg_light
        )
    }

    /** 组件内部「扁平圆角小卡片」的背景（比外卡低一层的灰）。 */
    fun applyInnerCard(context: Context, views: RemoteViews, viewId: Int) {
        views.setInt(
            viewId,
            "setBackgroundResource",
            if (isDark(context)) R.drawable.widget_inner_card_bg_dark
            else R.drawable.widget_inner_card_bg_light
        )
    }
}
