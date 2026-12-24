package app.quipo.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Upsert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface HabitDao {

    @Query("SELECT * FROM habits WHERE archived = 0 ORDER BY createdAt")
    fun observeHabits(): Flow<List<Habit>>

    @Query("SELECT * FROM habits WHERE archived = 1 ORDER BY createdAt")
    fun observeArchivedHabits(): Flow<List<Habit>>

    @Query("SELECT * FROM habit_logs")
    fun observeLogs(): Flow<List<HabitLog>>

    @Query("SELECT * FROM habits WHERE id = :id")
    suspend fun findHabit(id: Long): Habit?

    /** 提醒对账用：包含已归档的习惯（归档的在规划阶段被跳过，这里要能读到）。 */
    @Query("SELECT * FROM habits")
    suspend fun allHabits(): List<Habit>

    /** 提醒对账用：全部打卡（判断"今天是否已打卡"）。 */
    @Query("SELECT * FROM habit_logs")
    suspend fun allLogs(): List<HabitLog>

    @Query("SELECT * FROM habit_logs WHERE habitId = :id")
    suspend fun logsOf(id: Long): List<HabitLog>

    @Query("SELECT * FROM habit_logs WHERE habitId IN (:ids)")
    suspend fun logsOfHabits(ids: List<Long>): List<HabitLog>

    @Upsert
    suspend fun upsert(habit: Habit): Long

    @Query("DELETE FROM habits WHERE id = :id")
    suspend fun deleteHabit(id: Long)

    @Query("DELETE FROM habit_logs WHERE habitId = :id")
    suspend fun deleteLogsOf(id: Long)

    // ---------- 多选批量（IN (:ids)，不改表结构） ----------

    @Query("DELETE FROM habits WHERE id IN (:ids)")
    suspend fun deleteHabits(ids: List<Long>)

    @Query("DELETE FROM habit_logs WHERE habitId IN (:ids)")
    suspend fun deleteLogsOfHabits(ids: List<Long>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addLog(log: HabitLog)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addLogs(logs: List<HabitLog>)

    @Query("DELETE FROM habit_logs WHERE habitId = :habitId AND epochDay = :epochDay")
    suspend fun removeLog(habitId: Long, epochDay: Long)

    @Query("DELETE FROM habit_logs WHERE habitId IN (:ids) AND epochDay = :epochDay")
    suspend fun removeLogs(ids: List<Long>, epochDay: Long)

    @Query("DELETE FROM habits")
    suspend fun clearHabits()

    @Query("DELETE FROM habit_logs")
    suspend fun clearLogs()

    // ---------- 备忘录 ----------

    @Query("SELECT * FROM memos ORDER BY updatedAt DESC, id DESC")
    fun observeMemos(): Flow<List<Memo>>

    @Upsert
    suspend fun upsertMemo(memo: Memo): Long

    @Query("SELECT * FROM memos")
    suspend fun allMemos(): List<Memo>

    @Query("SELECT * FROM memos WHERE id = :id")
    suspend fun findMemo(id: Long): Memo?

    @Query("DELETE FROM memos")
    suspend fun clearMemos()

    @Query("DELETE FROM memos WHERE id = :id")
    suspend fun deleteMemo(id: Long)

    @Query("DELETE FROM memos WHERE id IN (:ids)")
    suspend fun deleteMemos(ids: List<Long>)
}
