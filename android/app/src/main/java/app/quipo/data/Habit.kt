package app.quipo.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 习惯：反复出现的事情，和日程完全独立。
 *
 * 重复规则两种：
 * - [REPEAT_WEEKLY]：每周固定几天（[weekdays] 用位图，周一=bit0 … 周日=bit6）
 * - [REPEAT_INTERVAL]：从 [startEpochDay] 起每隔 [intervalDays] 天
 */
@Entity(tableName = "habits")
data class Habit(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val colorIndex: Int = 0,
    /** 提醒时间（当天第几分钟，0..1439），null = 不提醒。 */
    val remindMinute: Int? = null,
    val repeatType: Int = REPEAT_WEEKLY,
    val weekdays: Int = ALL_WEEKDAYS,
    val intervalDays: Int = 2,
    val startEpochDay: Long = 0,
    val archived: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    /** 跨端唯一标识，插入时由数据库触发器生成。 */
    @ColumnInfo(defaultValue = "") val uuid: String = "",
    /** 最后一次本地修改的 HLC，合并时用它比较新旧。 */
    @ColumnInfo(defaultValue = "") val hlc: String = "",
    /** 最后修改者设备号，排查用。 */
    @ColumnInfo(defaultValue = "") val origin: String = "",
    /** 习惯级备注（纯文本，可多行）；不用于统计/提醒/到期。 */
    @ColumnInfo(defaultValue = "''") val note: String = ""

) {
    companion object {
        const val REPEAT_WEEKLY = 0
        const val REPEAT_INTERVAL = 1
        const val ALL_WEEKDAYS = 0b1111111
    }
}

/** 某天某个习惯是否打了勾。有记录即完成。 */
@Entity(tableName = "habit_logs", primaryKeys = ["habitId", "epochDay"])
data class HabitLog(
    val habitId: Long,
    val epochDay: Long,
    /** 跨端唯一标识，插入时由数据库触发器生成。 */
    @ColumnInfo(defaultValue = "") val uuid: String = "",
    /** 最后一次本地修改的 HLC，合并时用它比较新旧。 */
    @ColumnInfo(defaultValue = "") val hlc: String = "",
    /** 最后修改者设备号，排查用。 */
    @ColumnInfo(defaultValue = "") val origin: String = "",
    /** 所属习惯的 uuid（跨端引用）。 */
    @ColumnInfo(defaultValue = "") val habitUuid: String = ""

)

/** 备忘录：一段随手记的文字，可以带一个提醒时间。 */
@Entity(tableName = "memos")
data class Memo(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val remindAt: Long? = null,
    /** 跨端唯一标识，插入时由数据库触发器生成。 */
    @ColumnInfo(defaultValue = "") val uuid: String = "",
    /** 最后一次本地修改的 HLC，合并时用它比较新旧。 */
    @ColumnInfo(defaultValue = "") val hlc: String = "",
    /** 最后修改者设备号，排查用。 */
    @ColumnInfo(defaultValue = "") val origin: String = "",
    /** 可选自定义标题；空串表示由正文派生显示标题。 */
    @ColumnInfo(defaultValue = "''") val title: String = ""

)
