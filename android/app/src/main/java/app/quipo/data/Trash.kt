package app.quipo.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * 本机持久回收站的一条记录（D4 方案 B）。
 *
 * 只在删除前保存完整快照；**不参与同步**，也不改同步墓碑的 payload 语义。
 * [payload] 是任务整行 + 全部子任务 + 全部 occurrence 的 JSON（见 [TrashCodec]）。
 */
@Entity(tableName = "trash")
data class TrashEntry(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    /** 目前只有 "task"；清单不进入任务回收站（D5 只允许删空清单）。 */
    val kind: String = KIND_TASK,
    val taskUuid: String,
    val title: String,
    val listName: String,
    val dueAt: Long?,
    val repeatMode: String = RepeatRule.MODE_NONE,
    val subtaskCount: Int = 0,
    val deletedAt: Long,
    val expiresAt: Long,
    val payload: String,
    /** 删除时本机设备 id（排查用；回收站不跨端共享）。 */
    val origin: String = ""
) {
    companion object {
        const val KIND_TASK = "task"

        /** 默认保留 30 天。 */
        const val RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000
    }
}

/** 一次回收站恢复的结果（UI 据此提示冲突 / 清单回退 / 快照损坏）。 */
data class TrashRestoreResult(
    val restoredTaskId: Long?,
    val conflict: Boolean,
    val listFallback: Boolean,
    val title: String,
    val corrupted: Boolean = false,
    /** 已超过 30 天保留期，拒绝恢复。 */
    val expired: Boolean = false
)

@Dao
interface TrashDao {

    @Query("SELECT * FROM trash ORDER BY deletedAt DESC, id DESC")
    fun observeAll(): Flow<List<TrashEntry>>

    @Query("SELECT * FROM trash ORDER BY deletedAt DESC, id DESC")
    suspend fun all(): List<TrashEntry>

    @Query("SELECT * FROM trash WHERE id = :id")
    suspend fun get(id: Long): TrashEntry?

    @Query("SELECT * FROM trash WHERE id IN (:ids) ORDER BY deletedAt ASC, id ASC")
    suspend fun byIds(ids: List<Long>): List<TrashEntry>

    @Query("SELECT COUNT(*) FROM trash")
    suspend fun count(): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(entry: TrashEntry): Long

    @Query("DELETE FROM trash WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM trash WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    @Query("DELETE FROM trash")
    suspend fun clear()

    /** 到期清理：只删回收站快照，业务数据早已硬删，墓碑仍在，不会复活。 */
    @Query("DELETE FROM trash WHERE expiresAt <= :now")
    suspend fun deleteExpired(now: Long): Int

}
