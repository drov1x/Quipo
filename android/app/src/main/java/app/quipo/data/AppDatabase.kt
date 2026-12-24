package app.quipo.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        Task::class, Subtask::class, PomodoroSession::class, PomodoroContribution::class, TaskList::class,
        Promotion::class, MyDayDismiss::class, Course::class, TimetableArchive::class,
        Habit::class, HabitLog::class, Memo::class, TaskOccurrence::class, TrashEntry::class
    ],
    version = 20,
    // 导出 schema 到 app/schemas/（build.gradle.kts 的 ksp room.schemaLocation），供迁移测试与 review 使用
    exportSchema = true
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun taskDao(): TaskDao

    abstract fun habitDao(): HabitDao

    /** 本机持久回收站（D4 方案 B，不参与同步）。 */
    abstract fun trashDao(): TrashDao

    /** AI 助手工具层的只读查询（不新增表、不改 schema）。 */
    abstract fun aiDao(): app.quipo.ai.data.AiDao

    companion object {
        private const val NAME = "quipo.db"

        /**
         * v1 → v2：引入清单。
         *
         * 1. 建 lists 表；
         * 2. tasks 增加可空的 listId；
         * 3. 写入「默认」；
         * 4. 按现有 listName 去重建清单并回填 listId。
         *
         * listName 字段暂时保留（作为展示用的冗余），改名/删除清单时同步更新。
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `lists` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`sortOrder` INTEGER NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
                db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_lists_name` ON `lists` (`name`)")
                db.execSQL("ALTER TABLE `tasks` ADD COLUMN `listId` INTEGER")

                db.execSQL("INSERT OR IGNORE INTO `lists` (`name`, `sortOrder`, `createdAt`) VALUES ('默认', 0, 0)")
                db.execSQL(
                    "INSERT OR IGNORE INTO `lists` (`name`, `sortOrder`, `createdAt`) " +
                        "SELECT DISTINCT `listName`, 1, 0 FROM `tasks` WHERE `listName` IS NOT NULL AND `listName` <> ''"
                )
                db.execSQL("UPDATE `tasks` SET `listId` = (SELECT `id` FROM `lists` WHERE `lists`.`name` = `tasks`.`listName`)")
            }
        }

        /** v2 → v3：加入"拉进某天我的一天"的记录表。 */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `promotions` (" +
                        "`taskId` INTEGER NOT NULL, " +
                        "`day` TEXT NOT NULL, " +
                        "PRIMARY KEY(`taskId`, `day`), " +
                        "FOREIGN KEY(`taskId`) REFERENCES `tasks`(`id`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_promotions_day` ON `promotions` (`day`)")
            }
        }

        /** v3 → v4：清单增加备注与颜色。 */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `lists` ADD COLUMN `note` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `lists` ADD COLUMN `color` INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v4 → v5：课表。 */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `courses` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`room` TEXT NOT NULL, " +
                        "`teacher` TEXT NOT NULL, " +
                        "`weekday` INTEGER NOT NULL, " +
                        "`startPeriod` INTEGER NOT NULL, " +
                        "`endPeriod` INTEGER NOT NULL, " +
                        "`weeks` TEXT NOT NULL, " +
                        "`color` INTEGER NOT NULL, " +
                        "`note` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_courses_weekday` ON `courses` (`weekday`)")
            }
        }

        /** v5 → v6：历史课表归档。 */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `timetable_archives` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`payload` TEXT NOT NULL, " +
                        "`courseCount` INTEGER NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
            }
        }

        /** v6 → v7：日程支持「时间点 + 起止区间」。 */
        /** v7 → v8：备忘模块（习惯 / 打卡记录 / 备忘录）。 */
        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `habits` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`colorIndex` INTEGER NOT NULL, " +
                        "`remindMinute` INTEGER, " +
                        "`repeatType` INTEGER NOT NULL, " +
                        "`weekdays` INTEGER NOT NULL, " +
                        "`intervalDays` INTEGER NOT NULL, " +
                        "`startEpochDay` INTEGER NOT NULL, " +
                        "`archived` INTEGER NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `habit_logs` (" +
                        "`habitId` INTEGER NOT NULL, " +
                        "`epochDay` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`habitId`, `epochDay`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `memos` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`text` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "`remindAt` INTEGER)"
                )
            }
        }

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `tasks` ADD COLUMN `startAt` INTEGER")
                db.execSQL("ALTER TABLE `tasks` ADD COLUMN `endAt` INTEGER")
            }
        }

        /** v8 → v9：同步地基（uuid/hlc/origin + outbox + 触发器）。 */
        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                SyncSchema.migrationStatements().forEach { db.execSQL(it) }
                SyncSchema.setupStatements().forEach { db.execSQL(it) }
            }
        }

        /** v9 → v10：墓碑表、挂起队列、触发器修正（uuid 回填不再产生重复 op）。 */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                SyncSchema.setupStatements().forEach { db.execSQL(it) }
                // 触发器定义变了：先删后建
                SyncSchema.triggerNames().forEach { db.execSQL("DROP TRIGGER IF EXISTS `$it`") }
                SyncSchema.setupStatements().forEach { db.execSQL(it) }
            }
        }

        /** v10 → v11：op 仓库（转发、去重、未知类型原样保存）。 */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                SyncSchema.setupStatements().forEach { db.execSQL(it) }
            }
        }

        /**
         * v11 → v12：sync_op 增加 applied 标记，用于重试那些"存下了但没应用"的 op。
         *
         * 幂等：老版本（≤v10）直接跳到 v12+ 时，8→9 / 10→11 的 [SyncSchema.setupStatements]
         * 用的是**当前** DDL，已经建出带 `applied` 的 sync_op，这里再 ALTER 会 duplicate column；
         * 所以只在缺列时补。逐个版本升上来的库（v11 的 sync_op 无 applied）仍会正常加列。
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val alreadyHasApplied = db.query("PRAGMA table_info(`sync_op`)").use { cursor ->
                    val nameIndex = cursor.getColumnIndexOrThrow("name")
                    var found = false
                    while (cursor.moveToNext()) {
                        if (cursor.getString(nameIndex) == "applied") found = true
                    }
                    found
                }
                if (!alreadyHasApplied) {
                    db.execSQL("ALTER TABLE `sync_op` ADD COLUMN `applied` INTEGER NOT NULL DEFAULT 0")
                }
            }
        }

        /**
         * v12 → v13：「移出我的一天」持久标记（本地表，不进同步）。
         *
         * 之前只能对"手动拉进来的"任务移出，且移出只影响当天；现在「我的一天」包含全部逾期未完成，
         * 移出后必须记住"别再自动进来"，直到用户重新拉进来/改期到今天以后。
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `myday_dismissed` (" +
                        "`taskId` INTEGER NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`taskId`), " +
                        "FOREIGN KEY(`taskId`) REFERENCES `tasks`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE" +
                        ")"
                )
            }
        }

        /**
         * v13 → v14：番茄记录加 `runToken`（可空 + 唯一索引），让「同一轮只记一次」由 DB 兜底。
         * 旧记录为 NULL；SQLite 唯一索引允许多个 NULL，所以旧数据不冲突。
         */
        val MIGRATION_13_14 = object : Migration(13, 14) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `pomodoro_sessions` ADD COLUMN `runToken` TEXT")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_pomodoro_sessions_runToken` " +
                        "ON `pomodoro_sessions` (`runToken`)"
                )
            }
        }

        /**
         * v14 → v15：重复日程。
         *
         * - tasks 增加重复规则字段（列名 = 同步字段名，默认值与实体一致）；
         * - 新建 task_occurrences（同步合成 id = taskUuid@epochDay，唯一索引保证同一任务同一天只有一行）；
         * - 补同步触发器（幂等；老库升级路径可能已经在 setupStatements 里提前建过表）。
         */
        val MIGRATION_14_15 = object : Migration(14, 15) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `tasks` ADD COLUMN `repeatMode` TEXT NOT NULL DEFAULT 'NONE'")
                db.execSQL("ALTER TABLE `tasks` ADD COLUMN `repeatWeekdays` INTEGER NOT NULL DEFAULT 127")
                db.execSQL("ALTER TABLE `tasks` ADD COLUMN `repeatIntervalDays` INTEGER NOT NULL DEFAULT 2")
                db.execSQL("ALTER TABLE `tasks` ADD COLUMN `repeatEndEpochDay` INTEGER")
                db.execSQL("ALTER TABLE `tasks` ADD COLUMN `repeatEffectiveEpochDay` INTEGER")
                db.execSQL("ALTER TABLE `tasks` ADD COLUMN `repeatAutoSkipOverdue` INTEGER NOT NULL DEFAULT 0")
                SyncSchema.setupStatements().forEach { db.execSQL(it) }
            }
        }

        /**
         * v15 → v16：D1 历史无时间日程补时间 + D4 本机持久回收站表。
         *
         * 补时间口径（用户已确认）：`floorToHour(创建时间 + 1h)`；创建时间缺失/为 0 时用迁移时刻。
         * 取整按**本地时区整点**（与 [TaskSchedule.floorToHour] 一致，半小时时区也正确）。
         * 只向前改数据，不删任何行；已有时间的任务不动。
         */
        val MIGRATION_15_16 = object : Migration(15, 16) {
            override fun migrate(db: SupportSQLiteDatabase) {
                val now = System.currentTimeMillis()
                val rows = ArrayList<Pair<Long, Long>>()
                db.query("SELECT `id`, `createdAt` FROM `tasks` WHERE `dueAt` IS NULL").use { c ->
                    while (c.moveToNext()) rows += c.getLong(0) to c.getLong(1)
                }
                rows.forEach { (id, createdAt) ->
                    db.execSQL(
                        "UPDATE `tasks` SET `dueAt` = ? WHERE `id` = ?",
                        arrayOf(TaskSchedule.normalizedDue(null, createdAt, now), id)
                    )
                }
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `trash` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`taskUuid` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`listName` TEXT NOT NULL, " +
                        "`dueAt` INTEGER, " +
                        "`repeatMode` TEXT NOT NULL, " +
                        "`subtaskCount` INTEGER NOT NULL, " +
                        "`deletedAt` INTEGER NOT NULL, " +
                        "`expiresAt` INTEGER NOT NULL, " +
                        "`payload` TEXT NOT NULL, " +
                        "`origin` TEXT NOT NULL)"
                )
            }
        }

        /**
         * v16 → v17：番茄统计贡献（F04）。
         *
         * - 原始会话加 `origin/workUid/contributionId`（旧会话可空，由迁移对账补）；
         * - 新表 `pomodoro_contributions`：跨端同步的脱敏贡献，统计的唯一来源；
         * - 注册同步触发器（幂等 DDL 先建表，避免触发器挂在不存在的表上）。
         *
         * 只加列/加表，不删不改旧数据；`pomodoroDone` 保留为兼容字段。
         */
        val MIGRATION_16_17 = object : Migration(16, 17) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `pomodoro_sessions` ADD COLUMN `origin` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `pomodoro_sessions` ADD COLUMN `workUid` TEXT")
                db.execSQL("ALTER TABLE `pomodoro_sessions` ADD COLUMN `contributionId` TEXT")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_pomodoro_sessions_workUid` " +
                        "ON `pomodoro_sessions` (`workUid`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_pomodoro_sessions_contributionId` " +
                        "ON `pomodoro_sessions` (`contributionId`)"
                )
                SyncSchema.pomodoroContributionTableStatements().forEach { db.execSQL(it) }
                SyncSchema.setupStatements().forEach { db.execSQL(it) }
            }
        }

        /** v17 → v18：F05 备忘标题 + 习惯备注（只加列，旧数据缺省空串）。 */
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `memos` ADD COLUMN `title` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `habits` ADD COLUMN `note` TEXT NOT NULL DEFAULT ''")
            }
        }

        /**
         * v18 → v19：F06 课表设置同步表 `timetable_settings`（同步层私有表，不是 Room 实体）。
         *
         * 只建表/索引/触发器；Room 不校验额外表，因此不需要实体/DAO/schema 变化。
         * 与全新安装的 onCreate 走同一份幂等 DDL。
         */
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                SyncSchema.setupStatements().forEach { db.execSQL(it) }
            }
        }

        /**
         * v19 → v20：F08 主题色同步表 `appearance_settings`（同步层私有表，不是 Room 实体）。
         *
         * 只建表/索引/触发器；Room 不校验额外表，因此不需要实体/DAO/schema 变化。
         * 与全新安装的 onCreate 走同一份幂等 DDL。
         */
        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                SyncSchema.setupStatements().forEach { db.execSQL(it) }
            }
        }

        @Volatile
    private var instance: AppDatabase? = null

    /**
     * 仅测试用：清掉进程内单例，让每个用例拿到独立的数据库。
     *
     * **只丢引用，不在这里 close()**：Robolectric 的用例跑在"主线程"，而 Room 的 close() 要等
     * `arch_disk_io` 线程收尾 / InvalidationTracker 初始化；那边一旦要回主线程就会和 close() 互相等死。
     * Robolectric 每个用例的 app 数据目录是独立的，旧实例留在后台即可（测试进程结束即释放）。
     */
    @androidx.annotation.VisibleForTesting
    internal fun resetForTests() {
        synchronized(this) { instance = null }
    }

    fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    NAME
                )
                    .addMigrations(
                        MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
                        MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12,
                        MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16,
                        MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20
                    )
                    // 全新安装时先放一条「默认」清单，否则清单面板是空的
                    .addCallback(object : androidx.room.RoomDatabase.Callback() {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            super.onCreate(db)
                            db.execSQL(
                                "INSERT INTO `lists` (`name`, `note`, `color`, `sortOrder`, `createdAt`, `uuid`) " +
                                    "VALUES ('默认', '', 1, 0, 0, '${SyncSchema.BUILTIN_DEFAULT_LIST_UUID}')"
                            )
                            // 全新安装时 Room 只建实体表，触发器与同步表要自己补
                            SyncSchema.setupStatements().forEach { db.execSQL(it) }
                        }
                    })
                    .build()
                    .also { instance = it }
            }
    }
}
