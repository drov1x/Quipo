package app.quipo.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 一条日程。
 *
 * 设计要点：
 * - [dueAt] 日程必须有日期和具体时刻（D1）；列保留可空只为兼容旧备份/同步包，
 *   写入入口统一由 [TaskSchedule] 补齐，不再表示「未安排时间」。
 * - [important] / [urgent] 两个布尔量决定四象限位置，避免存冗余的象限字段。
 * - [pomodoroPlanned] 是预估番茄数，[pomodoroDone] 是实际完成数。
 */
@Entity(tableName = "tasks", indices = [Index(value = ["dueAt"]), Index(value = ["done"])])
data class Task(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String,
    val notes: String = "",
    val dueAt: Long? = null,
    /** 可选的「开始~结束」区间；时间轴上按这段时间画长条。 */
    val startAt: Long? = null,
    val endAt: Long? = null,
    val durationMinutes: Int = 25,
    val important: Boolean = false,
    val urgent: Boolean = false,
    val listName: String = "收件箱",
    /** 归属清单；null 表示「不属于任何清单」，只活在它 due 那天的「我的一天」里。 */
    val listId: Long? = null,
    val done: Boolean = false,
    val doneAt: Long? = null,
    val pomodoroPlanned: Int = 1,
    val pomodoroDone: Int = 0,
    val reminderMinutes: Int = 10,
    val createdAt: Long = System.currentTimeMillis(),
    /** 跨端唯一标识，插入时由数据库触发器生成。 */
    @ColumnInfo(defaultValue = "") val uuid: String = "",
    /** 最后一次本地修改的 HLC，合并时用它比较新旧。 */
    @ColumnInfo(defaultValue = "") val hlc: String = "",
    /** 最后修改者设备号，排查用。 */
    @ColumnInfo(defaultValue = "") val origin: String = "",
    /** 逐字段时间戳（JSON），让手机改标题和平板改时间可以同时保留。 */
    @ColumnInfo(defaultValue = "") val fieldHlc: String = "",
    // ---------------- 重复日程规则（见 D:\WindowsToy\toPC.md 第 2 节） ----------------
    /** NONE / WEEKLY / INTERVAL。 */
    @ColumnInfo(defaultValue = "NONE") val repeatMode: String = RepeatRule.MODE_NONE,
    /** WEEKLY 用：周一=bit0 … 周日=bit6。 */
    @ColumnInfo(defaultValue = "127") val repeatWeekdays: Int = RepeatRule.ALL_WEEKDAYS,
    /** INTERVAL 用：每隔几天（1..90）。 */
    @ColumnInfo(defaultValue = "2") val repeatIntervalDays: Int = 2,
    /** 结束日期（本地 epochDay，含当天）；null = 永不结束。 */
    val repeatEndEpochDay: Long? = null,
    /** 规则生效日（本地 epochDay）：早于该日的未来 occurrence 不生成。 */
    val repeatEffectiveEpochDay: Long? = null,
    /** 新的 occurrence 日期开始时是否自动跳过更早的 PENDING。 */
    @ColumnInfo(defaultValue = "0") val repeatAutoSkipOverdue: Boolean = false
)

/**
 * 一个重复日程的某一期 occurrence。
 *
 * 同步层把它当作普通整行 LWW 实体（类型 `task_occurrence`），跨端 id 是
 * `{taskUuid}@{epochDay}`（与 `habit_log` 的合成 id 同一思路）；本地自增 [id] 只在本机使用。
 * 同一任务同一天最多一行：由 ([taskUuid], [epochDay]) 唯一索引保证。
 */
@Entity(
    tableName = "task_occurrences",
    foreignKeys = [
        ForeignKey(
            entity = Task::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["taskId"]),
        Index(value = ["taskUuid", "epochDay"], unique = true),
        Index(value = ["epochDay"])
    ]
)
data class TaskOccurrence(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    /** 所属任务的本地自增 id。 */
    val taskId: Long,
    /** 所属任务的 uuid（跨端引用，同步合成 id 的前半段）。 */
    @ColumnInfo(defaultValue = "") val taskUuid: String = "",
    /** 这一期的本地日期（LocalDate.toEpochDay）。 */
    val epochDay: Long,
    /** 这一期的到期时刻（epoch 毫秒，按 dueAt 的本地时分）。 */
    val scheduledAt: Long,
    /** PENDING / DONE / SKIPPED。 */
    @ColumnInfo(defaultValue = "PENDING") val status: String = STATUS_PENDING,
    val doneAt: Long? = null,
    val skippedAt: Long? = null,
    /** 最后一次本地修改的 HLC（同步 LWW 用）。 */
    @ColumnInfo(defaultValue = "") val hlc: String = "",
    /** 最后修改者设备号。 */
    @ColumnInfo(defaultValue = "") val origin: String = ""
) {
    /** 同步合成 id：`{taskUuid}@{epochDay}`。 */
    val syncId: String get() = "$taskUuid@$epochDay"

    companion object {
        const val STATUS_PENDING = "PENDING"
        const val STATUS_DONE = "DONE"
        const val STATUS_SKIPPED = "SKIPPED"

        val STATUSES = setOf(STATUS_PENDING, STATUS_DONE, STATUS_SKIPPED)
    }
}

/**
 * 重复规则常量与校验（数据层默认值；完整展开逻辑在 `domain/RepeatRules.kt`）。
 *
 * 放在 data 包是因为 [Task] 的列默认值要引用它；domain 层的纯函数再引用这些常量。
 */
object RepeatRule {
    const val MODE_NONE = "NONE"
    const val MODE_WEEKLY = "WEEKLY"
    const val MODE_INTERVAL = "INTERVAL"

    const val ALL_WEEKDAYS = 0b1111111
    const val MIN_INTERVAL_DAYS = 1
    const val MAX_INTERVAL_DAYS = 90

    val MODES = setOf(MODE_NONE, MODE_WEEKLY, MODE_INTERVAL)
}

/** 单条日程下的子任务（清单项）。 */
@Entity(
    tableName = "subtasks",
    foreignKeys = [
        ForeignKey(
            entity = Task::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["taskId"])]
)
data class Subtask(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val taskId: Long,
    val title: String,
    val done: Boolean = false,
    val sortOrder: Int = 0,
    /** 跨端唯一标识，插入时由数据库触发器生成。 */
    @ColumnInfo(defaultValue = "") val uuid: String = "",
    /** 最后一次本地修改的 HLC，合并时用它比较新旧。 */
    @ColumnInfo(defaultValue = "") val hlc: String = "",
    /** 最后修改者设备号，排查用。 */
    @ColumnInfo(defaultValue = "") val origin: String = "",
    /** 所属日程的 uuid（跨端引用，不依赖本地自增 id）。 */
    @ColumnInfo(defaultValue = "") val taskUuid: String = ""

)

/**
 * 一个已完成的番茄，用于统计。
 *
 * [runToken] 是这一轮番茄在 `PomodoroRunStore` 里的 token：唯一索引（可空、允许多个 NULL）
 * 让「同一轮只记一次」由数据库兜底——ViewModel 与闹钟/恢复路径同时结算时不会记两遍，
 * 落库成功后才推进 run 状态，进程半路被杀重试也不会丢或重复。
 */
@Entity(
    tableName = "pomodoro_sessions",
    indices = [
        Index(value = ["startedAt"]),
        Index(value = ["runToken"], unique = true),
        // 同一工作轮只结算一次：workUid 唯一（可空，SQLite 允许多个 NULL，旧记录不受影响）
        Index(value = ["workUid"], unique = true),
        Index(value = ["contributionId"])
    ]
)
data class PomodoroSession(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val taskId: Long? = null,
    val startedAt: Long,
    val minutes: Int,
    /** 旧记录 / 升级前遗留没有 token，为 null（唯一索引允许多个 NULL）。 */
    val runToken: String? = null,
    /** 来源设备号（同步贡献 ID 用）；旧记录为空，迁移时补本机 deviceId。 */
    @ColumnInfo(defaultValue = "") val origin: String = "",
    /** 这一轮工作轮的稳定 uid（32 位小写 hex）：贡献 ID 的 uid32，暂停/恢复/重启不变。 */
    val workUid: String? = null,
    /** 结算时写下的贡献 ID；对账据此判断是否已有贡献行。 */
    val contributionId: String? = null
)

/**
 * 跨端同步的「脱敏统计贡献」（`tmp/F04-stats-sync-design.md` §2.1）。
 *
 * 一行 = 一次自然完成的工作轮，不可变：只有来源设备能创建/删除，接收端只读。
 * 原始 [PomodoroSession] 不同步、只留本机；统计、最近记录、每日明细、小组件、MCP 都只读这张表。
 *
 * [uuid] 就是同步键 `pc1-<origin8>-<uid32>`（不是随机值），[hlc] 由同步引擎维护。
 * 不含原始会话 id / runToken / 标题 / 备注 / 设备名。
 */
@Entity(
    tableName = "pomodoro_contributions",
    indices = [
        Index(value = ["uuid"], unique = true),
        Index(value = ["epochDay"]),
        Index(value = ["startedAt"]),
        Index(value = ["taskUuid"])
    ]
)
data class PomodoroContribution(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val uuid: String = "",
    @ColumnInfo(defaultValue = "") val hlc: String = "",
    @ColumnInfo(defaultValue = "") val origin: String = "",
    @ColumnInfo(defaultValue = "1") val v: Int = 1,
    val startedAt: Long,
    val epochDay: Long,
    val minuteOfDay: Int,
    @ColumnInfo(defaultValue = "0") val tzOffsetMinutes: Int = 0,
    val minutes: Int,
    val taskUuid: String? = null,
    @ColumnInfo(defaultValue = "1") val count: Int = 1
)

/**
 * 普通清单。
 *
 * 「我的一天」不是清单记录：它是按日期算出来的视图（见 docs/LISTS-DESIGN.md），
 * 所以这里只存用户自建的清单与一条「默认」。
 */
@Entity(tableName = "lists", indices = [Index(value = ["name"], unique = true)])
data class TaskList(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    /** 备注，显示在清单名下方（内置清单用固定说明）。 */
    val note: String = "",
    /** ListPalette 里的下标。 */
    val color: Int = 0,
    val sortOrder: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
    /** 跨端唯一标识，插入时由数据库触发器生成。 */
    @ColumnInfo(defaultValue = "") val uuid: String = "",
    /** 最后一次本地修改的 HLC，合并时用它比较新旧。 */
    @ColumnInfo(defaultValue = "") val hlc: String = "",
    /** 最后修改者设备号，排查用。 */
    @ColumnInfo(defaultValue = "") val origin: String = ""

)

/**
 * 「把这条日程拉进某一天的我的一天」。
 *
 * 只对 [day] 这一天生效，所以不需要任何"过期回收"逻辑：昨天拉进去的，今天自然不命中。
 * 删除日程时靠外键 CASCADE 自动清理。
 */
@Entity(
    tableName = "promotions",
    primaryKeys = ["taskId", "day"],
    foreignKeys = [
        ForeignKey(
            entity = Task::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["day"])]
)
data class Promotion(
    val taskId: Long,
    /** yyyy-MM-dd（设备本地日期） */
    val day: String
)

/**
 * 「移出我的一天」的本地标记：被移出过的日程不再自动回到「我的一天」。
 *
 * 规则（2026-12-15 定）：
 * - 「我的一天」= 今天到期 ∪ 逾期未完成 ∪ 今天完成 ∪ 今天被手动拉进来的；
 * - 在这些里被用户左滑「移出我的一天」的，写一条本表记录 → 之后（包括第二天它变成逾期）
 *   都不再自动出现，直到用户重新把它拉进来（[Promotion]）或重新安排到今天/以后。
 * - 纯本地表，不进同步（promotions 也不进）；任务删除靠外键 CASCADE 清理。
 */
@Entity(
    tableName = "myday_dismissed",
    foreignKeys = [
        ForeignKey(
            entity = Task::class,
            parentColumns = ["id"],
            childColumns = ["taskId"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class MyDayDismiss(
    @PrimaryKey val taskId: Long,
    val createdAt: Long = System.currentTimeMillis()
)

/**
 * 课表里的一门课（占用若干周的某天连续几节）。
 *
 * 课表不是"生成一堆日程"，而是独立存储后按周几 + 周次实时展开，
 * 因此改课程名/教室只需要改这一行，不用去追几十条日程。
 */
@Entity(tableName = "courses", indices = [Index(value = ["weekday"])])
data class Course(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val room: String = "",
    val teacher: String = "",
    /** 1 = 周一 … 7 = 周日。 */
    val weekday: Int = 1,
    /** 1-based 节次，闭区间。 */
    val startPeriod: Int = 1,
    val endPeriod: Int = 1,
    /** 生效周次，"1,2,3"；空串表示每周。 */
    val weeks: String = "",
    /** ListPalette 下标。 */
    val color: Int = 0,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    /** 跨端唯一标识，插入时由数据库触发器生成。 */
    @ColumnInfo(defaultValue = "") val uuid: String = "",
    /** 最后一次本地修改的 HLC，合并时用它比较新旧。 */
    @ColumnInfo(defaultValue = "") val hlc: String = "",
    /** 最后修改者设备号，排查用。 */
    @ColumnInfo(defaultValue = "") val origin: String = ""

)

/**
 * 历史课表快照。
 *
 * 「开始新课表」时把当前设置 + 全部课程序列化成一整段 JSON 存进来，
 * 这样归档表不需要跟着课程字段改，查询时反序列化即可只读展示。
 */
@Entity(tableName = "timetable_archives")
data class TimetableArchive(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    /** 例如「2026 秋 · 20周」。 */
    val name: String,
    val payload: String,
    val courseCount: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)
