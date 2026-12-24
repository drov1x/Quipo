package app.quipo.notify

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * 提醒对账的每日兜底。
 *
 * 现在对账靠：开机 / 改时间 / 改时区 / 启动 / 数据变化 / 权限收回触发，够用但不算最强；
 * 极端情况下（闹钟被系统清掉、时区变更广播丢了、厂商杀进程）可能漏排。
 * WorkManager 每 24 小时再对一遍账，最坏晚一天恢复，比没有强。
 * 只有「提醒总开关」打开时才真正重排（关着时 reconcile 本身也会直接返回）。
 */
class ReminderDailyWorker(appContext: Context, params: WorkerParameters) :
    CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        runCatching {
            // 24 小时兜底：跨天 occurrence 对账 → 提醒重排 → 小组件刷新（提醒关着也做前/后两步）。
            DailyRefresh.reconcileAllNow(context)
            Log.i(TAG, "每日对账完成")
        }.onFailure { Log.w(TAG, "每日对账失败", it) }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "reminder_daily_reconcile"
        private const val TAG = "ReminderDaily"

        /** 幂等：已有排期就保留，不重置下一次执行时间。 */
        fun schedule(context: Context) {
            runCatching {
                val request = PeriodicWorkRequestBuilder<ReminderDailyWorker>(24, TimeUnit.HOURS).build()
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            }.onFailure { Log.w(TAG, "排每日对账任务失败", it) }
        }
    }
}
