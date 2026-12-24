package app.quipo.ai.data

import androidx.room.Dao
import androidx.room.Query
import app.quipo.data.Course
import app.quipo.data.Habit
import app.quipo.data.HabitLog
import app.quipo.data.Memo
import app.quipo.data.PomodoroContribution
import app.quipo.data.PomodoroSession
import app.quipo.data.Subtask
import app.quipo.data.Task
import app.quipo.data.TaskList
import app.quipo.data.TaskOccurrence
import app.quipo.data.TimetableArchive

/**
 * AI 工具层需要的只读查询。
 *
 * 只查 Room 已声明的业务表（同步内部表 `sync_alias` / `sync_tombstone` / `sync_op` /
 * `sync_outbox` 通过 `SupportSQLiteDatabase` 读，见 [AndroidAiDataPort]，与 SyncEngine 一致）。
 * 全部为**阻塞**查询：AI 工具在后台线程执行，同步端口保持与 PC 相同的签名。
 *
 * 不新增表、不改 schema；只读，不参与同步捕获。
 */
@Dao
interface AiDao {

    // ---------------- 任务 / 清单 ----------------

    @Query("SELECT * FROM tasks")
    fun allTasks(): List<Task>

    @Query("SELECT * FROM tasks WHERE uuid = :uuid LIMIT 1")
    fun taskByUuid(uuid: String): Task?

    @Query("SELECT * FROM tasks WHERE id = :id LIMIT 1")
    fun taskById(id: Long): Task?

    @Query("SELECT * FROM task_occurrences ORDER BY epochDay ASC, id ASC")
    fun allOccurrences(): List<TaskOccurrence>

    @Query("SELECT * FROM task_occurrences WHERE taskUuid = :taskUuid ORDER BY epochDay ASC, id ASC")
    fun occurrencesOfTask(taskUuid: String): List<TaskOccurrence>

    @Query("SELECT * FROM lists ORDER BY sortOrder ASC, id ASC")
    fun allLists(): List<TaskList>

    @Query("SELECT * FROM lists WHERE uuid = :uuid LIMIT 1")
    fun listByUuid(uuid: String): TaskList?

    @Query("SELECT * FROM lists WHERE name = :name LIMIT 1")
    fun listByName(name: String): TaskList?

    @Query("SELECT * FROM lists WHERE id = :id LIMIT 1")
    fun listById(id: Long): TaskList?

    // ---------------- 备忘 ----------------

    @Query("SELECT * FROM memos")
    fun allMemos(): List<Memo>

    @Query("SELECT * FROM memos WHERE uuid = :uuid LIMIT 1")
    fun memoByUuid(uuid: String): Memo?

    @Query("SELECT * FROM memos WHERE id = :id LIMIT 1")
    fun memoById(id: Long): Memo?

    // ---------------- 习惯 / 打卡 ----------------

    @Query("SELECT * FROM habits")
    fun allHabits(): List<Habit>

    @Query("SELECT * FROM habits WHERE uuid = :uuid LIMIT 1")
    fun habitByUuid(uuid: String): Habit?

    @Query("SELECT * FROM habits WHERE id = :id LIMIT 1")
    fun habitById(id: Long): Habit?

    @Query("SELECT * FROM habit_logs")
    fun allHabitLogs(): List<HabitLog>

    @Query("SELECT * FROM habit_logs WHERE habitUuid = :habitUuid AND epochDay = :epochDay LIMIT 1")
    fun habitLog(habitUuid: String, epochDay: Long): HabitLog?

    // ---------------- 子任务 / 课表 ----------------

    @Query("SELECT * FROM subtasks")
    fun allSubtasks(): List<Subtask>

    @Query("SELECT * FROM subtasks WHERE uuid = :uuid LIMIT 1")
    fun subtaskByUuid(uuid: String): Subtask?

    @Query(
        "SELECT s.* FROM subtasks s JOIN tasks t ON t.id = s.taskId " +
            "WHERE t.uuid = :taskUuid ORDER BY s.sortOrder ASC, s.id ASC"
    )
    fun subtasksOfTask(taskUuid: String): List<Subtask>

    @Query("SELECT * FROM courses")
    fun allCourses(): List<Course>

    @Query("SELECT * FROM courses WHERE uuid = :uuid LIMIT 1")
    fun courseByUuid(uuid: String): Course?

    @Query("SELECT * FROM courses WHERE id = :id LIMIT 1")
    fun courseById(id: Long): Course?

    @Query("SELECT * FROM timetable_archives ORDER BY createdAt DESC")
    fun allArchives(): List<TimetableArchive>

    @Query("SELECT * FROM timetable_archives WHERE id = :id LIMIT 1")
    fun archiveById(id: Long): TimetableArchive?

    // ---------------- 清单空校验（只读） ----------------

    @Query("SELECT COUNT(*) FROM tasks WHERE listId = :listId")
    fun countTasksInList(listId: Long): Int

    // ---------------- 番茄钟（只读统计） ----------------

    @Query("SELECT * FROM pomodoro_sessions ORDER BY startedAt ASC")
    fun allPomodoroSessions(): List<PomodoroSession>

    /** 番茄统计的唯一来源：同步贡献（不暴露原始会话的内部字段）。 */
    @Query("SELECT * FROM pomodoro_contributions ORDER BY startedAt ASC")
    fun allPomodoroContributions(): List<PomodoroContribution>

    // ---------------- 我的一天（本地表） ----------------

    @Query("SELECT t.uuid FROM promotions p JOIN tasks t ON t.id = p.taskId WHERE p.day = :day")
    fun promotedTaskUuids(day: String): List<String>

    @Query("SELECT t.uuid FROM myday_dismissed d JOIN tasks t ON t.id = d.taskId")
    fun dismissedTaskUuids(): List<String>
}
