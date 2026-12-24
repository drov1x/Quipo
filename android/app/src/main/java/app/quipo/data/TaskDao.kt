package app.quipo.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Upsert
import androidx.room.Update
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TaskDao {

    /** 主列表：未完成的排前面，有日期的按时间升序，无日期的垫底。 */
    @Query(
        """
        SELECT * FROM tasks
        ORDER BY done ASC,
                 CASE WHEN dueAt IS NULL THEN 1 ELSE 0 END ASC,
                 dueAt ASC,
                 createdAt DESC
        """
    )
    fun observeTasks(): Flow<List<Task>>

    @Query("SELECT * FROM tasks WHERE id = :id")
    suspend fun getTask(id: Long): Task?

    @Query("SELECT * FROM tasks WHERE uuid = :uuid LIMIT 1")
    suspend fun taskByUuid(uuid: String): Task?

    /** 主屏幕小组件用：一次拿全量任务（个人级数据量），在后台线程算今日日程/统计。 */
    @Query("SELECT * FROM tasks")
    suspend fun allTasks(): List<Task>

    /**
     * 更新/插入日程。
     *
     * **不要用 OnConflictStrategy.REPLACE**：SQLite 的 REPLACE 是"先删后插"，
     * 会触发 subtasks / promotions 的 ON DELETE CASCADE，
     * 改个标题就把子任务和"我的一天"全删了（还会被同步出去）。
     */
    @Upsert
    suspend fun upsertTask(task: Task): Long

    @Query("UPDATE tasks SET done = :done, doneAt = :doneAt WHERE id = :id")
    suspend fun setDone(id: Long, done: Boolean, doneAt: Long?)

    // ---------------- 多选批量（选择态底部操作条） ----------------

    /**
     * 批量勾完成/取消完成：只改状态确实需要变化的行。
     *
     * `done != :done` 很关键：对已完成项再点批量完成不得重写 doneAt；
     * 对未完成项批量取消也不得清空已有的 doneAt（正常不会出现，防御异常/并发状态）。
     */
    @Query("UPDATE tasks SET done = :done, doneAt = :doneAt WHERE id IN (:ids) AND done != :done")
    suspend fun setDoneBatch(ids: List<Long>, done: Boolean, doneAt: Long?)

    /** 批量移入清单；回收件箱时 listId = null、listName = "收件箱"。 */
    @Query("UPDATE tasks SET listId = :listId, listName = :listName WHERE id IN (:ids)")
    suspend fun moveTasksToListBatch(ids: List<Long>, listId: Long?, listName: String)

    @Query("DELETE FROM tasks WHERE id IN (:ids)")
    suspend fun deleteTasksBatch(ids: List<Long>)

    /** 四象限批量移动：只改 important/urgent 两个布尔量。 */
    @Query("UPDATE tasks SET important = :important, urgent = :urgent WHERE id IN (:ids)")
    suspend fun setQuadrantBatch(ids: List<Long>, important: Boolean, urgent: Boolean)

    @Query("DELETE FROM myday_dismissed WHERE taskId IN (:ids)")
    suspend fun removeDismissBatch(ids: List<Long>)

    @Query("UPDATE tasks SET pomodoroDone = pomodoroDone + 1 WHERE id = :id")
    suspend fun incrementPomodoroDone(id: Long)

    @Query("DELETE FROM tasks WHERE id = :id")
    suspend fun deleteTask(id: Long)

    @Query("SELECT * FROM tasks WHERE done = 0 AND dueAt IS NOT NULL AND dueAt > :from ORDER BY dueAt ASC")
    suspend fun pendingAfter(from: Long): List<Task>

    /** 提醒对账用：所有未完成任务。 */
    @Query("SELECT * FROM tasks WHERE done = 0")
    suspend fun pendingTasks(): List<Task>

    /** 提醒对账用：课表提醒。 */
    @Query("SELECT * FROM courses")
    suspend fun allCourses(): List<Course>

    /** 老版本闹钟清理用：拿到任务 id 上限。 */
    @Query("SELECT MAX(id) FROM tasks")
    suspend fun maxTaskId(): Long?

    @Query("SELECT * FROM subtasks WHERE taskId = :taskId ORDER BY sortOrder ASC, id ASC")
    fun observeSubtasks(taskId: Long): Flow<List<Subtask>>

    @Query("SELECT * FROM subtasks WHERE taskId = :taskId ORDER BY sortOrder ASC, id ASC")
    suspend fun subtasksOf(taskId: Long): List<Subtask>

    @Query("SELECT COUNT(*) FROM subtasks WHERE taskId = :taskId")
    suspend fun countSubtasks(taskId: Long): Int

    @Query("SELECT COUNT(*) FROM subtasks WHERE taskId IN (:taskIds)")
    suspend fun countSubtasksInTasks(taskIds: List<Long>): Int

    @Upsert
    suspend fun upsertSubtask(subtask: Subtask): Long

    @Query("UPDATE subtasks SET done = :done WHERE id = :id")
    suspend fun setSubtaskDone(id: Long, done: Boolean)

    @Query("DELETE FROM subtasks WHERE id = :id")
    suspend fun deleteSubtask(id: Long)

    /**
     * 记一次番茄。按 [PomodoroSession.runToken] 唯一索引幂等：同一轮重复调用只有第一次插入成功，
     * 之后返回 -1。配合 `withTransaction` 保证「插记录 + 任务番茄数 +1」原子且不重复。
     */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertSessionOnce(session: PomodoroSession): Long

    @Query("SELECT COUNT(*) FROM pomodoro_sessions WHERE startedAt >= :since")
    suspend fun countSessionsSince(since: Long): Int

    @Query("SELECT * FROM pomodoro_sessions WHERE startedAt >= :since ORDER BY startedAt DESC")
    fun observeSessionsSince(since: Long): Flow<List<PomodoroSession>>

    /** 小组件统计用：某时刻之后的番茄记录（一次性读取，不订阅）。 */
    @Query("SELECT * FROM pomodoro_sessions WHERE startedAt >= :since ORDER BY startedAt ASC")
    suspend fun sessionsSince(since: Long): List<PomodoroSession>

    /** 统计用：全部番茄记录（本地很小，直接全取，避免按滚动窗口丢历史）。 */
    @Query("SELECT * FROM pomodoro_sessions ORDER BY startedAt ASC")
    fun observeSessions(): Flow<List<PomodoroSession>>

    // ---------------- 番茄统计贡献（F04） ----------------

    /** 结算时写一条贡献；`uuid` 唯一索引保证同一工作轮只写一次。返回 -1 表示已存在。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertContributionOnce(contribution: PomodoroContribution): Long

    /** 统计的唯一来源：本地 + 各设备同步来的贡献。 */
    @Query("SELECT * FROM pomodoro_contributions ORDER BY startedAt ASC")
    fun observeContributions(): Flow<List<PomodoroContribution>>

    @Query("SELECT * FROM pomodoro_contributions ORDER BY startedAt ASC")
    suspend fun allContributions(): List<PomodoroContribution>

    @Query("SELECT COUNT(*) FROM pomodoro_contributions WHERE uuid = :uuid")
    suspend fun contributionCount(uuid: String): Int

    /** 某天的番茄数（Σcount），番茄页「今日 N」用。 */
    @Query("SELECT COALESCE(SUM(count), 0) FROM pomodoro_contributions WHERE epochDay = :epochDay")
    suspend fun contributionCountOn(epochDay: Long): Int

    @Query("UPDATE pomodoro_sessions SET contributionId = :contributionId WHERE id = :sessionId")
    suspend fun setSessionContributionId(sessionId: Long, contributionId: String)

    @Query("UPDATE pomodoro_sessions SET origin = :origin, workUid = :workUid, contributionId = :contributionId WHERE id = :id")
    suspend fun stampSession(id: Long, origin: String, workUid: String?, contributionId: String?)

    @Query("SELECT * FROM pomodoro_sessions ORDER BY id ASC")
    suspend fun allSessions(): List<PomodoroSession>

    /** 测试/数据清理：清空本机原始番茄会话（贡献与同步墓碑另行处理）。 */
    @Query("DELETE FROM pomodoro_sessions")
    suspend fun deleteAllSessions()

    @Query("DELETE FROM pomodoro_contributions")
    suspend fun deleteAllContributions()

    @Query("SELECT uuid FROM tasks WHERE id = :id")
    suspend fun taskUuidById(id: Long): String?

    // ---------------- 清单 ----------------

    @Query("SELECT * FROM lists ORDER BY sortOrder ASC, id ASC")
    fun observeLists(): Flow<List<TaskList>>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertList(list: TaskList): Long

    @Query("SELECT COUNT(*) FROM lists WHERE name = :name")
    suspend fun countListByName(name: String): Int

    /** 改名时同步任务的冗余字段，列表不用做 join。 */
    @Query("UPDATE tasks SET listName = :name WHERE listId = :listId")
    suspend fun renameListOnTasks(listId: Long, name: String)

    /** 删清单：任务不删，只解除归属（落到"无清单"）。 */
    @Query("UPDATE tasks SET listId = NULL, listName = '收件箱' WHERE listId = :listId")
    suspend fun detachTasksFromList(listId: Long)

    @Query("DELETE FROM lists WHERE id = :id")
    suspend fun deleteList(id: Long)

    @Query("SELECT COUNT(*) FROM tasks WHERE listId = :listId")
    suspend fun countTasksInList(listId: Long): Int

    @Query("SELECT * FROM lists WHERE id = :id")
    suspend fun listById(id: Long): TaskList?

    @Query("UPDATE lists SET name = :name WHERE id = :id")
    suspend fun renameListRow(id: Long, name: String)

    /** 编辑清单：标题 / 备注 / 颜色一次写完；标题变化时由仓库再同步 tasks.listName。 */
    @Query("UPDATE lists SET name = :name, note = :note, color = :color WHERE id = :id")
    suspend fun updateListRow(id: Long, name: String, note: String, color: Int)

    @Query("UPDATE lists SET color = :color WHERE id = :id")
    suspend fun updateListColor(id: Long, color: Int)

    // ---------------- 我的一天 ----------------

    @Query("SELECT * FROM promotions")
    fun observePromotions(): Flow<List<Promotion>>

    /** 小组件用：某一天被手动拉进「我的一天」的任务 id。 */
    @Query("SELECT taskId FROM promotions WHERE day = :day")
    suspend fun promotedTaskIds(day: String): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addPromotion(promotion: Promotion)

    @Query("DELETE FROM promotions WHERE taskId = :taskId AND day = :day")
    suspend fun removePromotion(taskId: Long, day: String)

    // 「移出我的一天」的持久标记（本地表，不进同步）

    @Query("SELECT * FROM myday_dismissed")
    fun observeDismissed(): Flow<List<MyDayDismiss>>

    /** 小组件用：所有被「移出我的一天」的任务 id（持久标记）。 */
    @Query("SELECT taskId FROM myday_dismissed")
    suspend fun dismissedTaskIds(): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun addDismiss(dismiss: MyDayDismiss)

    @Query("DELETE FROM myday_dismissed WHERE taskId = :taskId")
    suspend fun removeDismiss(taskId: Long)

    // ---------------- 课表 ----------------

    @Query("SELECT * FROM courses ORDER BY weekday ASC, startPeriod ASC, id ASC")
    fun observeCourses(): Flow<List<Course>>

    @Query("SELECT * FROM courses WHERE weekday = :weekday ORDER BY startPeriod ASC")
    suspend fun coursesOfDay(weekday: Int): List<Course>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertCourse(course: Course): Long

    @Query("DELETE FROM courses WHERE id = :id")
    suspend fun deleteCourse(id: Long)

    @Query("DELETE FROM courses")
    suspend fun clearCourses()

    /**
     * F06：归档 + 清空课程在同一事务里完成（失败整体回滚，不留半归档/半清空）。
     * [archive] 为 null 时只清空。
     */
    @androidx.room.Transaction
    suspend fun archiveAndClearCourses(archive: TimetableArchive?) {
        if (archive != null) insertArchive(archive)
        clearCourses()
    }

    // ---------------- 历史课表 ----------------

    @Query("SELECT * FROM timetable_archives ORDER BY createdAt DESC")
    fun observeArchives(): Flow<List<TimetableArchive>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertArchive(archive: TimetableArchive): Long

    @Query("DELETE FROM timetable_archives WHERE id = :id")
    suspend fun deleteArchive(id: Long)

    // ---------------- 重复日程 occurrence ----------------

    /** 全部 occurrence（ViewModel / 统计 / AI 订阅用）。 */
    @Query("SELECT * FROM task_occurrences ORDER BY epochDay ASC, id ASC")
    fun observeOccurrences(): Flow<List<TaskOccurrence>>

    @Query("SELECT * FROM task_occurrences WHERE taskId = :taskId ORDER BY epochDay ASC")
    suspend fun occurrencesOf(taskId: Long): List<TaskOccurrence>

    @Query("SELECT * FROM task_occurrences WHERE taskId IN (:taskIds) ORDER BY taskId, epochDay")
    suspend fun occurrencesOfTasks(taskIds: List<Long>): List<TaskOccurrence>

    @Query("SELECT * FROM task_occurrences WHERE taskId = :taskId AND epochDay = :epochDay LIMIT 1")
    suspend fun occurrence(taskId: Long, epochDay: Long): TaskOccurrence?

    @Query("SELECT * FROM task_occurrences")
    suspend fun allOccurrences(): List<TaskOccurrence>

    /** IGNORE：同一任务同一天已存在时返回 -1（对账幂等）。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOccurrence(occurrence: TaskOccurrence): Long

    @Update
    suspend fun updateOccurrence(occurrence: TaskOccurrence)

    @Query(
        "UPDATE task_occurrences SET status = :status, doneAt = :doneAt, skippedAt = :skippedAt " +
            "WHERE id = :id"
    )
    suspend fun setOccurrenceStatus(id: Long, status: String, doneAt: Long?, skippedAt: Long?)

    @Query("UPDATE task_occurrences SET scheduledAt = :scheduledAt WHERE id = :id")
    suspend fun updateOccurrenceSchedule(id: Long, scheduledAt: Long)

    @Query("DELETE FROM task_occurrences WHERE id = :id")
    suspend fun deleteOccurrence(id: Long)

    @Query("DELETE FROM task_occurrences WHERE taskId = :taskId")
    suspend fun deleteOccurrencesOf(taskId: Long)

    @Query("DELETE FROM task_occurrences WHERE taskId IN (:taskIds)")
    suspend fun deleteOccurrencesOfTasks(taskIds: List<Long>)

    @Query("DELETE FROM task_occurrences")
    suspend fun clearOccurrences()

    @Query("SELECT * FROM tasks WHERE id IN (:ids)")
    suspend fun tasksByIds(ids: List<Long>): List<Task>

    @Query("SELECT * FROM tasks")
    suspend fun allTasksOnce(): List<Task>

    /** 有重复规则或 occurrence 历史的任务（对账范围）。 */
    @Query(
        "SELECT * FROM tasks WHERE repeatMode <> 'NONE' " +
            "OR id IN (SELECT DISTINCT taskId FROM task_occurrences)"
    )
    suspend fun tasksWithRepeatHistory(): List<Task>

    /** 活动 occurrence 镜像：只改任务行上由 occurrence 决定的展示字段。 */
    @Query(
        "UPDATE tasks SET done = :done, doneAt = :doneAt, dueAt = :dueAt, " +
            "startAt = :startAt, endAt = :endAt WHERE id = :id"
    )
    suspend fun updateTaskMirror(
        id: Long,
        done: Boolean,
        doneAt: Long?,
        dueAt: Long?,
        startAt: Long?,
        endAt: Long?
    )
}
