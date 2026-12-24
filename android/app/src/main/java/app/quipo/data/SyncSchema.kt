package app.quipo.data

/**
 * 同步所需的数据地基（P1）。
 *
 * 设计原则：**尽量不侵入现有业务代码**。
 * - 不新增 UI、不改查询：需要跨端身份的地方加 uuid，需要比较新旧的地方加 hlc
 * - 删除仍然是物理删除，墓碑只存在于 op log 里（见 docs/SYNC.md）
 * - 所有"哪些行变了"的记录靠 SQLite 触发器完成，Repository/ViewModel 一行都不用改
 *
 * 表说明：
 * - `sync_outbox`：触发器写入的待处理变更队列
 * - `sync_state`：键值状态（applying 抑制标记、本机时钟、日志偏移、已应用的包）
 * - `sync_row_state`：每条上行的最后一次快照，用于计算"哪些字段真的变了"
 */
object SyncSchema {

    /** 需要同步的表：表名 → 实体类型。 */
    val TABLES = linkedMapOf(
        "tasks" to "task",
        "lists" to "list",
        "courses" to "course",
        "habits" to "habit",
        "memos" to "memo",
        "subtasks" to "subtask",
        "habit_logs" to "habit_log",
        "task_occurrences" to "task_occurrence",
        // F04：跨端统计贡献（脱敏汇总，原始番茄会话不同步）
        "pomodoro_contributions" to "pomodoro_contribution",
        // F06：课表设置（单例行，id=1 / uuid=main）。课程本身仍是 course 实体。
        "timetable_settings" to "timetable",
        // F08：全局主题色（单例行，id=1 / uuid=main），归 settings 范围。
        "appearance_settings" to "appearance"
    )

    /** 实体类型 → 表名（同步引擎用）。 */
    val ENTITY_TO_TABLE: Map<String, String> =
        TABLES.entries.associate { (table, entity) -> entity to table }

    /** 只有 tasks 需要逐字段合并。 */
    const val FIELD_LEVEL_ENTITY = "task"

    const val STATE_APPLYING = "applying"
    const val STATE_HLC = "hlc"
    const val STATE_LOG_OFFSET = "log_offset"
    const val STATE_DRAIN_OFFSET = "drain_offset"

    /**
     * 预置清单「默认」的固定 uuid。
     *
     * 以前每台设备首次启动各自随机生成 uuid —— 同一份「默认」清单变成两个不同的行，
     * 而 lists.name 上又有唯一索引，同步时 INSERT OR REPLACE 会互相把对方顶掉，
     * 最终表现为颜色/名字在两端来回打架。新装设备都从这里取同一个值。
     */
    const val BUILTIN_DEFAULT_LIST_UUID = "00000000000000000000000000000101"

    /** 只跑一次：给已有数据库补列、回填 uuid。 */
    fun migrationStatements(): List<String> {
        val sql = mutableListOf<String>()

        // ---- 1. 业务表加同步列并回填 ----
        listOf("tasks", "lists", "courses", "habits", "memos").forEach { table ->
            sql += "ALTER TABLE `$table` ADD COLUMN `uuid` TEXT NOT NULL DEFAULT ''"
            sql += "ALTER TABLE `$table` ADD COLUMN `hlc` TEXT NOT NULL DEFAULT ''"
            sql += "ALTER TABLE `$table` ADD COLUMN `origin` TEXT NOT NULL DEFAULT ''"
            sql += "UPDATE `$table` SET `uuid` = lower(hex(randomblob(16))) WHERE `uuid` = ''"
        }

        // tasks 额外需要字段级时间戳
        sql += "ALTER TABLE `tasks` ADD COLUMN `fieldHlc` TEXT NOT NULL DEFAULT ''"

        // subtasks：记住父日程的 uuid，跨端引用不依赖自增 id
        sql += "ALTER TABLE `subtasks` ADD COLUMN `uuid` TEXT NOT NULL DEFAULT ''"
        sql += "ALTER TABLE `subtasks` ADD COLUMN `hlc` TEXT NOT NULL DEFAULT ''"
        sql += "ALTER TABLE `subtasks` ADD COLUMN `origin` TEXT NOT NULL DEFAULT ''"
        sql += "ALTER TABLE `subtasks` ADD COLUMN `taskUuid` TEXT NOT NULL DEFAULT ''"
        sql += "UPDATE `subtasks` SET `uuid` = lower(hex(randomblob(16))) WHERE `uuid` = ''"
        sql += "UPDATE `subtasks` SET `taskUuid` = " +
            "COALESCE((SELECT `uuid` FROM `tasks` WHERE `tasks`.`id` = `subtasks`.`taskId`), '') " +
            "WHERE `taskUuid` = ''"

        // habit_logs：主键是 (habitId, epochDay)，同步键用 habitUuid@epochDay
        sql += "ALTER TABLE `habit_logs` ADD COLUMN `uuid` TEXT NOT NULL DEFAULT ''"
        sql += "ALTER TABLE `habit_logs` ADD COLUMN `hlc` TEXT NOT NULL DEFAULT ''"
        sql += "ALTER TABLE `habit_logs` ADD COLUMN `origin` TEXT NOT NULL DEFAULT ''"
        sql += "ALTER TABLE `habit_logs` ADD COLUMN `habitUuid` TEXT NOT NULL DEFAULT ''"
        sql += "UPDATE `habit_logs` SET `uuid` = lower(hex(randomblob(16))) WHERE `uuid` = ''"
        sql += "UPDATE `habit_logs` SET `habitUuid` = " +
            "COALESCE((SELECT `uuid` FROM `habits` WHERE `habits`.`id` = `habit_logs`.`habitId`), '') " +
            "WHERE `habitUuid` = ''"

        return sql
    }

    /**
     * 建同步自己的表与触发器。**幂等**，全新安装与升级都要执行。
     */
    fun setupStatements(): List<String> {
        val sql = mutableListOf<String>()

        // ---- 1.00 课表设置同步表（F06）：单例行，id=1、uuid=main ----
        sql += timetableTableStatements()

        // ---- 1.01 外观主题色同步表（F08）：单例行，id=1、uuid=main ----
        sql += appearanceTableStatements()

        // ---- 1.0 番茄统计贡献表（v17 正式迁移也会建；这里最前面幂等建好，
        //         否则更早的迁移路径上建触发器时会因表不存在失败） ----
        sql += pomodoroContributionTableStatements()

        // ---- 1.5 重复日程 occurrence（v15 正式迁移也会建；这里提前幂等建好，
        //         让老版本升级路径上的触发器/同步映射有表可挂） ----
        sql += taskOccurrenceTableStatements()

        // 清单别名：不同设备各自预置的「默认」清单 uuid 不同，
        // 同步时按"同名"归并成同一行后，用这张表把旧 uuid 指到本机保留的那一行。
        sql += "CREATE TABLE IF NOT EXISTS `sync_alias` (" +
            "`type` TEXT NOT NULL, `uuid` TEXT NOT NULL, `target` TEXT NOT NULL, " +
            "PRIMARY KEY(`type`, `uuid`))"

        // ---- 2. 同步自己的表 ----
        sql += "CREATE TABLE IF NOT EXISTS `sync_outbox` (" +
            "`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`entity` TEXT NOT NULL, `rowKey` TEXT NOT NULL, " +
            "`op` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)"
        sql += "CREATE TABLE IF NOT EXISTS `sync_state` (" +
            "`k` TEXT NOT NULL PRIMARY KEY, `v` TEXT NOT NULL)"
        sql += "CREATE TABLE IF NOT EXISTS `sync_row_state` (" +
            "`k` TEXT NOT NULL PRIMARY KEY, `payload` TEXT NOT NULL)"
        sql += "CREATE TABLE IF NOT EXISTS `sync_peer` (" +
            "`deviceId` TEXT NOT NULL PRIMARY KEY, `name` TEXT NOT NULL DEFAULT '', " +
            "`cursor` INTEGER NOT NULL DEFAULT 0, `addedAt` INTEGER NOT NULL DEFAULT 0)"

        // 幂等回填：全新安装的种子行、以及任何漏网的空 uuid
        listOf("tasks", "lists", "courses", "habits", "memos", "subtasks").forEach { table ->
            sql += "UPDATE `$table` SET `uuid` = lower(hex(randomblob(16))) WHERE `uuid` = ''"
        }

        // ---- 2.5 墓碑与挂起队列 ----
        // 删除后本地也要留痕，否则迟到的旧 upsert 会把数据复活（ToA P0-4）
        sql += "CREATE TABLE IF NOT EXISTS `sync_tombstone` (" +
            "`type` TEXT NOT NULL, `id` TEXT NOT NULL, `hlc` TEXT NOT NULL, " +
            "`origin` TEXT NOT NULL, `deletedAt` INTEGER NOT NULL, `payload` TEXT, " +
            "PRIMARY KEY(`type`, `id`))"
        // op 仓库：本机产出的 + 收到的都存这里，转发与去重都靠它
        sql += "CREATE TABLE IF NOT EXISTS `sync_op` (" +
            "`origin` TEXT NOT NULL, `hlc` TEXT NOT NULL, `json` TEXT NOT NULL, " +
            "`receivedAt` INTEGER NOT NULL, `applied` INTEGER NOT NULL DEFAULT 0, " +
            "PRIMARY KEY(`origin`, `hlc`))"

        // 引用还没到的 op 先挂起（父任务/清单/习惯可能比子项晚到）
        sql += "CREATE TABLE IF NOT EXISTS `sync_pending` (" +
            "`seq` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `json` TEXT NOT NULL, " +
            "`reason` TEXT NOT NULL, `createdAt` INTEGER NOT NULL)"

        // ---- 3. 触发器：把变更记进 outbox ----
        sql += triggerStatements()
        return sql
    }

    /** 所有触发器名，升级时用于先删后建。 */
    fun triggerNames(): List<String> {
        val tables = listOf("tasks", "lists", "courses", "habits", "memos")
        return tables.flatMap { listOf("trg_${it}_insert", "trg_${it}_update", "trg_${it}_delete") } +
            listOf(
                "trg_subtasks_insert", "trg_subtasks_update", "trg_subtasks_delete",
                "trg_habit_logs_insert", "trg_habit_logs_delete",
                "trg_task_occurrences_insert", "trg_task_occurrences_update", "trg_task_occurrences_delete",
                "trg_pomodoro_contributions_insert", "trg_pomodoro_contributions_update",
                "trg_pomodoro_contributions_delete",
                "trg_timetable_settings_insert", "trg_timetable_settings_update",
                "trg_timetable_settings_delete",
                "trg_appearance_settings_insert", "trg_appearance_settings_update",
                "trg_appearance_settings_delete"
            )
    }

    /**
     * F06 课表设置同步表：**单例**一行（`id = 1`，`uuid = 'main'`）。
     *
     * 不是 Room 实体：只是同步层私有表，`TimetablePrefs` 是它的门面。
     * 列名与 wire 字段一致（`settingsVersion` 不能叫 `v`：`v` 在 `SKIP_COLUMNS` 里会被当同步元数据跳过）。
     * 幂等 DDL：全新安装、升级路径、备份恢复都可能重复执行。
     */
    fun timetableTableStatements(): List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `timetable_settings` (" +
            "`id` INTEGER PRIMARY KEY NOT NULL, " +
            "`uuid` TEXT NOT NULL DEFAULT 'main', " +
            "`hlc` TEXT NOT NULL DEFAULT '', " +
            "`origin` TEXT NOT NULL DEFAULT '', " +
            "`settingsVersion` INTEGER NOT NULL DEFAULT 1, " +
            "`semesterMonday` INTEGER NOT NULL DEFAULT 0, " +
            "`totalWeeks` INTEGER NOT NULL DEFAULT 20, " +
            "`showWeekends` INTEGER NOT NULL DEFAULT 0, " +
            "`showInactiveCourses` INTEGER NOT NULL DEFAULT 1, " +
            "`morning` INTEGER NOT NULL DEFAULT 4, " +
            "`afternoon` INTEGER NOT NULL DEFAULT 4, " +
            "`evening` INTEGER NOT NULL DEFAULT 3, " +
            "`periodMinutes` INTEGER NOT NULL DEFAULT 45, " +
            "`breakMinutes` INTEGER NOT NULL DEFAULT 5, " +
            "`periods` TEXT NOT NULL DEFAULT '')",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_timetable_settings_uuid` " +
            "ON `timetable_settings` (`uuid`)"
    )

    /**
     * F08 主题色同步表：**单例**一行（`id = 1`，`uuid = 'main'`）。
     *
     * 不是 Room 实体：只是同步层私有表，`AppearancePrefs` 是它的门面。
     * 只放主题色（`settingsVersion` + `baseColor`）；其它外观偏好仍是本机 SharedPreferences。
     * `settingsVersion` 不能叫 `v`：`v` 在 `SKIP_COLUMNS` 里会被当同步元数据跳过。
     * 幂等 DDL：全新安装、升级路径、备份恢复都可能重复执行。
     */
    fun appearanceTableStatements(): List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `appearance_settings` (" +
            "`id` INTEGER PRIMARY KEY NOT NULL, " +
            "`uuid` TEXT NOT NULL DEFAULT 'main', " +
            "`hlc` TEXT NOT NULL DEFAULT '', " +
            "`origin` TEXT NOT NULL DEFAULT '', " +
            "`settingsVersion` INTEGER NOT NULL DEFAULT 1, " +
            "`baseColor` INTEGER NOT NULL DEFAULT 5)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_appearance_settings_uuid` " +
            "ON `appearance_settings` (`uuid`)"
    )

    /**
     * `pomodoro_contributions` 的建表/索引语句（与 Room 导出的 schema 完全一致的 DDL）。
     *
     * 幂等：老库升级路径会先建一次，正式迁移 16→17 再 `IF NOT EXISTS` 一次；同步触发器也依赖这张表存在。
     * [uuid] 是同步键 `pc1-<origin8>-<uid32>`，由结算代码写入，不靠触发器随机生成。
     */
    fun pomodoroContributionTableStatements(): List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `pomodoro_contributions` (" +
            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`uuid` TEXT NOT NULL, " +
            "`hlc` TEXT NOT NULL DEFAULT '', " +
            "`origin` TEXT NOT NULL DEFAULT '', " +
            "`v` INTEGER NOT NULL DEFAULT 1, " +
            "`startedAt` INTEGER NOT NULL, " +
            "`epochDay` INTEGER NOT NULL, " +
            "`minuteOfDay` INTEGER NOT NULL, " +
            "`tzOffsetMinutes` INTEGER NOT NULL DEFAULT 0, " +
            "`minutes` INTEGER NOT NULL, " +
            "`taskUuid` TEXT, " +
            "`count` INTEGER NOT NULL DEFAULT 1)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_pomodoro_contributions_uuid` " +
            "ON `pomodoro_contributions` (`uuid`)",
        "CREATE INDEX IF NOT EXISTS `index_pomodoro_contributions_epochDay` " +
            "ON `pomodoro_contributions` (`epochDay`)",
        "CREATE INDEX IF NOT EXISTS `index_pomodoro_contributions_startedAt` " +
            "ON `pomodoro_contributions` (`startedAt`)",
        "CREATE INDEX IF NOT EXISTS `index_pomodoro_contributions_taskUuid` " +
            "ON `pomodoro_contributions` (`taskUuid`)"
    )

    /**
     * `task_occurrences` 的建表/索引语句（与 Room 导出 schema 完全一致的 DDL）。
     *
     * 幂等：老库升级路径会先建一次，正式迁移 14→15 再 `IF NOT EXISTS` 一次；
     * 同步触发器也依赖这张表存在。
     */
    fun taskOccurrenceTableStatements(): List<String> = listOf(
        "CREATE TABLE IF NOT EXISTS `task_occurrences` (" +
            "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`taskId` INTEGER NOT NULL, " +
            "`taskUuid` TEXT NOT NULL DEFAULT '', " +
            "`epochDay` INTEGER NOT NULL, " +
            "`scheduledAt` INTEGER NOT NULL, " +
            "`status` TEXT NOT NULL DEFAULT 'PENDING', " +
            "`doneAt` INTEGER, " +
            "`skippedAt` INTEGER, " +
            "`hlc` TEXT NOT NULL DEFAULT '', " +
            "`origin` TEXT NOT NULL DEFAULT '', " +
            "FOREIGN KEY(`taskId`) REFERENCES `tasks`(`id`) " +
            "ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE INDEX IF NOT EXISTS `index_task_occurrences_taskId` " +
            "ON `task_occurrences` (`taskId`)",
        "CREATE UNIQUE INDEX IF NOT EXISTS `index_task_occurrences_taskUuid_epochDay` " +
            "ON `task_occurrences` (`taskUuid`, `epochDay`)",
        "CREATE INDEX IF NOT EXISTS `index_task_occurrences_epochDay` " +
            "ON `task_occurrences` (`epochDay`)"
    )

    private fun triggerStatements(): List<String> {
        val sql = mutableListOf<String>()
        val notApplying = "(SELECT COALESCE((SELECT `v` FROM `sync_state` WHERE `k` = 'applying'), '0')) = '0'"
        val now = "CAST(strftime('%s','now') AS INTEGER) * 1000"

        /** 普通表：uuid 自己就是同步键。 */
        fun simpleTable(table: String, entity: String) {
            sql += "CREATE TRIGGER IF NOT EXISTS `trg_${table}_insert` AFTER INSERT ON `$table` " +
                "WHEN $notApplying BEGIN " +
                "UPDATE `$table` SET `uuid` = lower(hex(randomblob(16))) " +
                "WHERE `id` = NEW.`id` AND `uuid` = ''; " +
                "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
                "SELECT '$entity', `uuid`, 'upsert', $now FROM `$table` WHERE `id` = NEW.`id`; END"

            // 只记录"业务字段"的变化：写入 hlc 的动作本身不该再产生一条变更
            sql += "CREATE TRIGGER IF NOT EXISTS `trg_${table}_update` AFTER UPDATE ON `$table` " +
                "WHEN $notApplying AND OLD.`uuid` <> '' AND NEW.`uuid` <> '' AND NEW.`hlc` = OLD.`hlc` BEGIN " +
                "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
                "VALUES ('$entity', NEW.`uuid`, 'upsert', $now); END"

            sql += "CREATE TRIGGER IF NOT EXISTS `trg_${table}_delete` AFTER DELETE ON `$table` " +
                "WHEN $notApplying AND OLD.`uuid` <> '' BEGIN " +
                "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
                "VALUES ('$entity', OLD.`uuid`, 'delete', $now); END"
        }

        listOf("tasks" to "task", "lists" to "list", "courses" to "course",
            "habits" to "habit", "memos" to "memo").forEach { (table, entity) ->
            simpleTable(table, entity)
        }

        // pomodoro_contributions：uuid 就是同步键（pc1-...），结算时已写好；触发器只在 uuid 为空时兜底
        simpleTable("pomodoro_contributions", "pomodoro_contribution")

        // F06 课表设置：单例行，业务列 UPDATE（不改 hlc）时排 outbox；uuid 固定 main，不随机回填。
        simpleTable("timetable_settings", "timetable")

        // F08 主题色：同样的单例模式。
        simpleTable("appearance_settings", "appearance")

        // subtasks：自带 uuid
        sql += "CREATE TRIGGER IF NOT EXISTS `trg_subtasks_insert` AFTER INSERT ON `subtasks` " +
            "WHEN $notApplying BEGIN " +
            "UPDATE `subtasks` SET `uuid` = lower(hex(randomblob(16))), " +
            "`taskUuid` = COALESCE(NULLIF(`taskUuid`, ''), " +
            "(SELECT `uuid` FROM `tasks` WHERE `tasks`.`id` = `subtasks`.`taskId`), '') " +
            "WHERE `id` = NEW.`id` AND `uuid` = ''; " +
            "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
            "SELECT 'subtask', `uuid`, 'upsert', $now FROM `subtasks` WHERE `id` = NEW.`id`; END"
        sql += "CREATE TRIGGER IF NOT EXISTS `trg_subtasks_update` AFTER UPDATE ON `subtasks` " +
            "WHEN $notApplying AND OLD.`uuid` <> '' AND NEW.`uuid` <> '' AND NEW.`hlc` = OLD.`hlc` BEGIN " +
            "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
            "VALUES ('subtask', NEW.`uuid`, 'upsert', $now); END"
        sql += "CREATE TRIGGER IF NOT EXISTS `trg_subtasks_delete` AFTER DELETE ON `subtasks` " +
            "WHEN $notApplying AND OLD.`uuid` <> '' BEGIN " +
            "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
            "VALUES ('subtask', OLD.`uuid`, 'delete', $now); END"

        // habit_logs：没有 id 主键，用 (habitId, epochDay) 定位
        sql += "CREATE TRIGGER IF NOT EXISTS `trg_habit_logs_insert` AFTER INSERT ON `habit_logs` " +
            "WHEN $notApplying BEGIN " +
            "UPDATE `habit_logs` SET `uuid` = lower(hex(randomblob(16))), " +
            "`habitUuid` = COALESCE(NULLIF(`habitUuid`, ''), " +
            "(SELECT `uuid` FROM `habits` WHERE `habits`.`id` = `habit_logs`.`habitId`), '') " +
            "WHERE `habitId` = NEW.`habitId` AND `epochDay` = NEW.`epochDay`; " +
            "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
            "SELECT 'habit_log', `habitUuid` || '@' || `epochDay`, 'upsert', $now " +
            "FROM `habit_logs` WHERE `habitId` = NEW.`habitId` AND `epochDay` = NEW.`epochDay`; END"
        sql += "CREATE TRIGGER IF NOT EXISTS `trg_habit_logs_delete` AFTER DELETE ON `habit_logs` " +
            "WHEN $notApplying AND OLD.`habitUuid` <> '' BEGIN " +
            "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
            "VALUES ('habit_log', OLD.`habitUuid` || '@' || OLD.`epochDay`, 'delete', $now); END"

        // task_occurrences：同 habit_logs 的合成 id，但行会被更新（状态变化），所以额外要有 update 触发器。
        sql += "CREATE TRIGGER IF NOT EXISTS `trg_task_occurrences_insert` AFTER INSERT ON `task_occurrences` " +
            "WHEN $notApplying BEGIN " +
            "UPDATE `task_occurrences` SET `taskUuid` = COALESCE(NULLIF(`taskUuid`, ''), " +
            "(SELECT `uuid` FROM `tasks` WHERE `tasks`.`id` = `task_occurrences`.`taskId`), '') " +
            "WHERE `id` = NEW.`id` AND `taskUuid` = ''; " +
            "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
            "SELECT 'task_occurrence', `taskUuid` || '@' || `epochDay`, 'upsert', $now " +
            "FROM `task_occurrences` WHERE `id` = NEW.`id`; END"
        sql += "CREATE TRIGGER IF NOT EXISTS `trg_task_occurrences_update` AFTER UPDATE ON `task_occurrences` " +
            "WHEN $notApplying AND OLD.`taskUuid` <> '' AND NEW.`taskUuid` <> '' AND NEW.`hlc` = OLD.`hlc` BEGIN " +
            // 日期被改（同一行换了 epochDay）时，旧合成 id 要发删除，否则对端会留下孤儿
            "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
            "SELECT 'task_occurrence', OLD.`taskUuid` || '@' || OLD.`epochDay`, 'delete', $now " +
            "WHERE NEW.`epochDay` <> OLD.`epochDay`; " +
            "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
            "VALUES ('task_occurrence', NEW.`taskUuid` || '@' || NEW.`epochDay`, 'upsert', $now); END"
        sql += "CREATE TRIGGER IF NOT EXISTS `trg_task_occurrences_delete` AFTER DELETE ON `task_occurrences` " +
            "WHEN $notApplying AND OLD.`taskUuid` <> '' BEGIN " +
            "INSERT INTO `sync_outbox` (`entity`,`rowKey`,`op`,`createdAt`) " +
            "VALUES ('task_occurrence', OLD.`taskUuid` || '@' || OLD.`epochDay`, 'delete', $now); END"

        return sql
    }
}
