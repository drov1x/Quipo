package app.quipo.data

import android.content.Context
import androidx.room.withTransaction
import app.quipo.domain.stats.PomodoroContributionIds
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.ZoneId

/**
 * 旧番茄会话 → 统计贡献的一次性迁移与对账（`tmp/F04-stats-sync-design.md` §3.3）。
 *
 * - 旧会话没有 `workUid/contributionId`：按确定性算法补 uid（新会话用 workUid，旧会话用
 *   `sha256("quipo-pomo-legacy-v1|origin|startedAt|minutes|taskUuid|runToken|occurrenceIndex")` 前 32 位），
 *   写贡献行并回写 `origin/workUid/contributionId`；
 * - `occurrenceIndex` 从 1 起，只在同一设备内「前五项完全相同」的多行之间按本地 id 升序递增；
 * - 已有墓碑的 ID：只回写 `contributionId`，**不重建**贡献（尊重「清空」）；
 * - 已有贡献行：跳过插入（备份恢复/重复运行不产生第二条）；
 * - 一次性标记 `migrated_v1`：正常启动只跑一次；备份恢复后用 `force = true` 再对账（幂等）。
 *
 * 在 App 启动（`applying=0` 的普通时刻）与备份恢复后调用；事务内完成，失败整体回滚、下次重试。
 */
object PomodoroContributionMigrator {

    private const val FILE = "pomodoro_contrib_migration"
    private const val KEY_DONE = "migrated_v1"

    private val mutex = Mutex()

    /** @return 本次新建的贡献行数（0 表示无事可做，-1 表示同步正在应用、本次延后） */
    suspend fun migrateIfNeeded(context: Context, force: Boolean = false): Int = mutex.withLock {
        val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (!force && prefs.getBoolean(KEY_DONE, false)) return@withLock 0
        val db = AppDatabase.get(context)
        // 设计 §3.3：applying=1 时触发器被抑制，此时写入会产生「没有 outbox」的贡献，
        // 之后又因「已一致不再 UPDATE」永远补不发。本次不插入、不标完成，交给调用方延后重试。
        if (isApplying(db)) return@withLock -1
        val localOrigin = SyncPrefs.deviceId(context)
        var created = 0
        db.withTransaction {
            val dao = db.taskDao()
            val sessions = dao.allSessions()
            // occurrenceIndex：同 (origin, startedAt, minutes, taskUuid, runToken) 组内按 id 升序
            val seen = HashMap<String, Int>()
            sessions.forEach { s ->
                val origin = s.origin.ifBlank { localOrigin }.lowercase()
                val taskUuid = s.taskId?.let { dao.taskUuidById(it) }
                val existingWorkUid = PomodoroContributionIds.normalizeUid(s.workUid ?: "")
                val id = if (existingWorkUid != null) {
                    PomodoroContributionIds.of(origin, existingWorkUid)
                } else {
                    val groupKey = listOf(
                        origin, s.startedAt, s.minutes, taskUuid ?: "-", s.runToken ?: "-"
                    ).joinToString("|")
                    val occurrenceIndex = (seen[groupKey] ?: 0) + 1
                    seen[groupKey] = occurrenceIndex
                    PomodoroContributionIds.of(
                        origin,
                        PomodoroContributionIds.legacyUid32(
                            origin, s.startedAt, s.minutes, taskUuid, s.runToken, occurrenceIndex
                        )
                    )
                }
                val uid32 = id.substringAfterLast('-')
                if (dao.contributionCount(id) == 0 && !hasTombstone(db, id)) {
                    val local = Instant.ofEpochMilli(s.startedAt).atZone(ZoneId.systemDefault())
                    dao.insertContributionOnce(
                        PomodoroContribution(
                            uuid = id,
                            origin = origin,
                            startedAt = s.startedAt,
                            epochDay = local.toLocalDate().toEpochDay(),
                            minuteOfDay = local.hour * 60 + local.minute,
                            tzOffsetMinutes = local.offset.totalSeconds / 60,
                            minutes = s.minutes,
                            taskUuid = taskUuid,
                            count = 1
                        )
                    )
                    created++
                }
                // 已经一致就不要再 UPDATE：否则更新触发器每次启动都发一条无意义的同步 op
                if (s.origin != origin || s.workUid != uid32 || s.contributionId != id) {
                    dao.stampSession(s.id, origin, uid32, id)
                }
            }
        }
        prefs.edit().putBoolean(KEY_DONE, true).apply()
        created
    }

    /** 墓碑：贡献被删过就不能被迁移重建（尊重「清空」）。`sync_tombstone` 不是 Room 实体，走原生查询。 */
    private fun hasTombstone(db: AppDatabase, id: String): Boolean =
        runCatching {
            db.openHelper.writableDatabase.query(
                "SELECT COUNT(*) FROM `sync_tombstone` WHERE `type` = 'pomodoro_contribution' AND `id` = ?",
                arrayOf(id)
            ).use { if (it.moveToFirst()) it.getInt(0) > 0 else false }
        }.getOrDefault(false)

    /** `sync_state.applying`：同步引擎正在批量应用远端 op 时触发器不记 outbox。 */
    private fun isApplying(db: AppDatabase): Boolean =
        runCatching {
            db.openHelper.writableDatabase.query(
                "SELECT `v` FROM `sync_state` WHERE `k` = 'applying'"
            ).use { if (it.moveToFirst()) it.getString(0) == "1" else false }
        }.getOrDefault(false)
}
