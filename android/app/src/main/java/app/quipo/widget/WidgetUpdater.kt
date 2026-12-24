package app.quipo.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 小组件刷新的统一入口。
 *
 * 刷新链路：
 * 1. **数据变更** → [refreshAll]：给每个已添加的 Provider 发一次显式 `ACTION_APPWIDGET_UPDATE`
 *    广播（Provider 内部 goAsync + IO 重算），不阻塞调用线程、不在主线程读库；
 * 2. **定时** → [WidgetUpdateWorker] 每 15 分钟跑一次 [refreshAllNow]，处理跨天、时间敏感的标题；
 * 3. **系统时间变化** → [WidgetRefreshReceiver] 收到改时间/改时区/改日期广播后同样走 [refreshAll]。
 *
 * 下一阶段加「课表 / 番茄钟」小组件时，只需要把 Provider 加进 [providers]，
 * 刷新链路、周期任务、点击基础能力都不用再动。
 */
object WidgetUpdater {

    private const val TAG = "Widget"

    /** 所有 widget provider；新增 widget 只在这里登记。 */
    fun providers(): List<WidgetProviderBase> = listOf(
        TodayWidgetProvider(),
        StatsWidgetProvider(),
        TimetableWidgetProvider(),
        PomodoroWidgetProvider()
    )

    /** App 启动时：有小组件才确保周期任务存在，并补一次刷新（后台期间可能错过变更）。 */
    fun onAppStart(context: Context) {
        if (!hasWidgets(context)) return
        ensurePeriodic(context)
        refreshAll(context)
    }

    /** 幂等：已有周期任务就保留，不重置下一次执行时间。 */
    fun ensurePeriodic(context: Context) = WidgetUpdateWorker.schedulePeriodic(context)

    /**
     * 通用刷新入口：任务/统计/课表/番茄数据一变就调用它。
     *
     * 没有已添加的小组件时直接返回（不启动任何后台任务）。
     */
    fun refreshAll(context: Context) {
        providers().forEach { refresh(context, it) }
    }

    /**
     * 只刷新番茄钟小组件：运行中每 10 秒由计时循环调用一次（环进度需要随时间走），
     * 避免每秒/每次全量刷新其它三个 widget。
     */
    fun refreshPomodoro(context: Context) = refresh(context, PomodoroWidgetProvider())

    /** 刷新单个 Provider 的所有实例（没有实例时什么都不做）。 */
    fun refresh(context: Context, provider: WidgetProviderBase) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        val component = ComponentName(context, provider.javaClass)
        val ids = manager.getAppWidgetIds(component)
        if (ids.isEmpty()) return
        context.sendBroadcast(
            Intent(AppWidgetManager.ACTION_APPWIDGET_UPDATE).apply {
                this.component = component
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
        )
    }

    /** 直接在后台线程（Worker 里）刷新所有实例，不走广播。 */
    suspend fun refreshAllNow(context: Context) {
        val manager = AppWidgetManager.getInstance(context) ?: return
        providers().forEach { provider ->
            val component = ComponentName(context, provider.javaClass)
            val ids = manager.getAppWidgetIds(component)
            if (ids.isNotEmpty()) {
                runCatching { provider.refreshInstances(context, manager, ids) }
                    .onFailure { Log.w(TAG, "后台刷新失败（${provider.javaClass.simpleName}）", it) }
            }
        }
    }

    /** 某个 Provider 的最后一个实例被移除：所有 widget 都没了就停掉周期任务。 */
    fun onProviderDisabled(context: Context) {
        if (!hasWidgets(context)) WidgetUpdateWorker.cancelPeriodic(context)
    }

    /** 当前是否有任意一个小组件实例（没有就不发广播、不排周期任务）。 */
    private fun hasWidgets(context: Context): Boolean {
        val manager = AppWidgetManager.getInstance(context) ?: return false
        return providers().any { provider ->
            manager.getAppWidgetIds(ComponentName(context, provider.javaClass)).isNotEmpty()
        }
    }
}
