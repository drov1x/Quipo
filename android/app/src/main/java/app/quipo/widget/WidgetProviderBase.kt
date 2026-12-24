package app.quipo.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 所有小组件 Provider 的公共基类。
 *
 * - 系统回调都在主线程，读库/计算一律 `goAsync()` + IO 协程，广播超时前 `finish()`；
 * - [onUpdate] 顺带确保周期刷新任务已排上（WorkManager KEEP，幂等）；
 * - 最后一个实例被移除时停掉周期任务（[WidgetUpdater.onProviderDisabled]）。
 */
abstract class WidgetProviderBase : AppWidgetProvider() {

    /** 读库 + 计算 + 组装 RemoteViews；由基类在后台线程调用。 */
    abstract suspend fun buildViews(context: Context, widgetId: Int): RemoteViews

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        WidgetUpdater.ensurePeriodic(context)
        updateAsync(context, appWidgetManager, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        updateAsync(context, appWidgetManager, intArrayOf(appWidgetId))
    }

    override fun onEnabled(context: Context) {
        WidgetUpdater.ensurePeriodic(context)
    }

    override fun onDisabled(context: Context) {
        WidgetUpdater.onProviderDisabled(context)
    }

    /** 异步刷新一批实例：先占住广播的 [goAsync] 结果，再在 IO 线程干活。 */
    fun updateAsync(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                refreshInstances(context, manager, ids)
            } catch (t: Throwable) {
                Log.w(TAG, "小组件刷新失败（${javaClass.simpleName}）", t)
            } finally {
                pending.finish()
            }
        }
    }

    /** 逐个实例渲染；单个实例失败不影响其它实例。 */
    suspend fun refreshInstances(context: Context, manager: AppWidgetManager, ids: IntArray) {
        ids.forEach { id ->
            runCatching { buildViews(context, id) }
                .onSuccess { manager.updateAppWidget(id, it) }
                .onFailure { Log.w(TAG, "小组件 $id 渲染失败（${javaClass.simpleName}）", it) }
        }
    }

    private companion object {
        const val TAG = "Widget"
    }
}
