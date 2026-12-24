package app.quipo.widget

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.quipo.domain.Today
import java.util.concurrent.TimeUnit

/**
 * 小组件的周期刷新（15 分钟，WorkManager 的最小周期）。
 *
 * 主要处理「没有数据变更、但显示会过期」的情况：跨天、日期/星期标题、
 * 「接下来」的时间顺序、番茄/统计数字随时间变化等。实时性靠 [WidgetUpdater.refreshAll]，
 * 这里只是兜底；系统 Doze 下可能被延后，接受。
 */
class WidgetUpdateWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // 15 分钟兜底：进程活着时把「今天」校准一次（日期变了会触发统一对账），再刷新组件。
        Today.refresh()
        WidgetUpdater.refreshAllNow(applicationContext)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "widget_periodic_refresh"
        private const val TAG = "Widget"

        /** 幂等：已有排期就保留（KEEP），不会重置下一次执行时间。 */
        fun schedulePeriodic(context: Context) {
            runCatching {
                val request = PeriodicWorkRequestBuilder<WidgetUpdateWorker>(15, TimeUnit.MINUTES).build()
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            }.onFailure { Log.w(TAG, "排小组件周期刷新失败", it) }
        }

        fun cancelPeriodic(context: Context) {
            runCatching { WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME) }
                .onFailure { Log.w(TAG, "取消小组件周期刷新失败", it) }
        }
    }
}
