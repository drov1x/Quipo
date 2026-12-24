package app.quipo.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.quipo.data.SyncPrefs
import java.util.concurrent.TimeUnit

/**
 * 后台同步的兜底：每 15 分钟由 WorkManager 跑一轮「主动同步」。
 *
 * 常驻前台服务（[SyncBackgroundService]）是最可靠的那条路；但用户关掉后台同步、
 * 或厂商把常驻服务杀了之后，还有系统周期任务补一轮。受到 Doze / 厂商限制时可能被延后，
 * 所以只当兜底；打开 App 时的同步（回前台补一轮 + 5 分钟循环 + 改动即时推）不变。
 */
class SyncWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        if (!SyncPrefs.enabled(context) || !SyncPrefs.autoSync(context)) return Result.success()
        runCatching {
            val engine = SyncEngine.of(context)
            engine.syncNow(SyncEngine.shareDir(context))
            val result = LanSync.syncAllPaired(context)
            if (result.tried > 0) {
                SyncPrefs.setLastSyncAt(context, System.currentTimeMillis())
                SyncPrefs.setLastSyncMessage(context, "兜底" + result.message)
            }
        }.onFailure { Log.w("SyncWorker", "周期兜底同步失败", it) }
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "lan_sync_periodic"

        /** 幂等：已有排期就保留（KEEP），不会重置下一次执行时间。 */
        fun schedule(context: Context) {
            runCatching {
                val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES).build()
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            }.onFailure { Log.w("SyncWorker", "排周期任务失败", it) }
        }
    }
}
