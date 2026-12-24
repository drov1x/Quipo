package app.quipo.data

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.db.SupportSQLiteDatabase
import app.quipo.domain.TimetableSettings
import app.quipo.domain.TimetableWire
import app.quipo.sync.Hlc
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 课表设置的持久化（F06）：
 *
 * - **主源**是同步私有表 `timetable_settings` 的单例行（`id = 1`、`uuid = 'main'`），
 *   它随 `timetable` 实体跨端同步（整行 HLC LWW，见 `tmp/F06-settings-sync-design.md`）；
 * - 旧的 SharedPreferences 文件只用于**一次性迁移**与降级回退副本，迁移后不再读写业务值；
 * - 保留原有公开 API（`load/save/registerListener/unregisterListener`），调用方无需改动。
 *
 * 页面、提醒、统计、小组件、AI 端口都读同一门面，避免"设置同步了但页面还读旧 Prefs"的双源。
 */
object TimetablePrefs {

    private const val FILE = "timetable"
    private const val KEY = "settings"
    private const val KEY_MIGRATED = "migrated"

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<SharedPreferences.OnSharedPreferenceChangeListener>()

    @Volatile
    private var cache: TimetableSettings? = null

    /** 缓存所属的数据库实例：测试重置数据库（新实例）后缓存必须失效，否则跨用例串数据。 */
    @Volatile
    private var cacheDb: SupportSQLiteDatabase? = null

    /**
     * 外部（同步/备份恢复）变更代际：只有 [onExternalChanged] 会递增。
     * 监听器据此区分"远端替换"与"本机保存/AI 写入"，用于设置页的一次性提示。
     */
    @Volatile
    var externalGeneration: Long = 0L
        private set

    // ---------------- 公开 API（与原实现一致） ----------------

    fun load(context: Context): TimetableSettings {
        val db = runCatching { db(context) }.getOrNull()
        cache?.let { if (db != null && cacheDb === db) return it }
        synchronized(lock) {
            cache?.let { if (db != null && cacheDb === db) return it }
            val loaded = runCatching { db?.let { readRow(it) }?.let { TimetableWire.fromWire(it) } }
                .getOrNull()
                ?: readLegacy(context)
                ?: TimetableSettings()
            val normalized = TimetableWire.normalize(loaded)
            cache = normalized
            cacheDb = db
            return normalized
        }
    }

    fun save(context: Context, settings: TimetableSettings) {
        // 新保存：明确拒绝而不是静默修复（读取/同步/备份旧数据走 normalize）
        // 旧行 >40 周时，只要没改总周数，允许保存其它字段（保留旧值）。
        val existingTotalWeeks = runCatching {
            (readRow(context)?.get("totalWeeks") as? Number)?.toInt()
        }.getOrNull()
        TimetableWire.writeError(settings, existingTotalWeeks)?.let { error ->
            throw IllegalArgumentException(error)
        }
        val normalized = TimetableWire.normalize(settings)
        // 数据库暂时不可用（测试里被关闭/降级）时不丢用户设置：退回旧 prefs 文件，仍通知监听器
        val written = runCatching { writeRow(context, normalized) }.isSuccess
        if (!written) writeLegacy(context, normalized)
        cache = normalized
        cacheDb = runCatching { db(context) }.getOrNull()
        notifyListeners()
    }

    /**
     * 监听设置变化。
     *
     * 返回类型仍沿用 [SharedPreferences.OnSharedPreferenceChangeListener]（调用方/测试不改），
     * 但内部是自己的监听表：主源已不是 SharedPreferences，不能依赖它的弱引用机制。
     */
    fun registerListener(
        context: Context,
        onChanged: () -> Unit
    ): SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> onChanged() }
        listeners += listener
        return listener
    }

    fun unregisterListener(
        context: Context,
        listener: SharedPreferences.OnSharedPreferenceChangeListener
    ) {
        listeners -= listener
    }

    // ---------------- 迁移与外部变更 ----------------

    /**
     * 一次性把旧 SharedPreferences 设置迁进同步表（幂等）。
     *
     * 只有旧 prefs **确有保存记录**时才建行并排 outbox；新装/从未改过设置的设备不主动发布默认值，
     * 避免默认 `semesterMonday` 压掉另一台设备的真实设置。旧 prefs 文件保留只读作降级副本。
     */
    fun ensureMigrated(context: Context) {
        synchronized(lock) {
            val prefs = legacyPrefs(context)
            if (prefs.getBoolean(KEY_MIGRATED, false)) return
            val raw = prefs.getString(KEY, null) ?: return
            val legacy = runCatching { parseLegacy(raw) }.getOrNull() ?: return
            if (readRow(context) == null) {
                val origin = SyncPrefs.deviceId(context)
                val physical = prefsFile(context).lastModified().coerceAtLeast(0L)
                val hlc = Hlc.format(physical, 0, origin)
                insertRow(context, TimetableWire.normalize(legacy), hlc, origin)
            }
            prefs.edit().putBoolean(KEY_MIGRATED, true).commit()
            cache = null
        }
    }

    /** 同步/备份恢复应用之后：重读行、刷新缓存并通知（页面/提醒/小组件据此刷新）。 */
    fun onExternalChanged(context: Context) {
        externalGeneration += 1
        synchronized(lock) {
            cache = null
            cache = load(context)
            cacheDb = db(context)
        }
        notifyListeners()
    }

    /**
     * 备份恢复用：在调用方的事务内直接写行（`applying=1` 时不排 outbox），不触发监听。
     * 调用方提交后须调 [onExternalChanged]。
     */
    fun writeRestoredRow(
        db: SupportSQLiteDatabase,
        settings: TimetableSettings,
        hlc: String?,
        origin: String?
    ) {
        val originText = origin ?: ""
        val hlcText = hlc ?: ""
        writeRowDirect(db, TimetableWire.normalize(settings), hlcText, originText)
        cache = null
    }

    /** 当前行（供备份导出带上 uuid/hlc/origin）。 */
    fun currentRowMeta(context: Context): Map<String, Any?> {
        val db = AppDatabase.get(context).openHelper.writableDatabase
        return db.query("SELECT `uuid`,`hlc`,`origin`,`settingsVersion` FROM `timetable_settings` WHERE `id` = 1 LIMIT 1")
            .use { c ->
                if (!c.moveToFirst()) emptyMap()
                else mapOf(
                    "uuid" to c.getString(0),
                    "hlc" to c.getString(1),
                    "origin" to c.getString(2),
                    "settingsVersion" to c.getInt(3)
                )
            }
    }

    /** 测试/降级用：清掉内存缓存。 */
    fun clearCache() {
        cache = null
        cacheDb = null
    }

    // ---------------- 内部：行读写 ----------------

    private fun db(context: Context): SupportSQLiteDatabase =
        AppDatabase.get(context).openHelper.writableDatabase

    private fun readRow(context: Context): Map<String, Any?>? = readRow(db(context))

    private fun readRow(db: SupportSQLiteDatabase): Map<String, Any?>? =
        db.query("SELECT * FROM `timetable_settings` WHERE `id` = 1 LIMIT 1").use { c ->
            if (!c.moveToFirst()) return null
            val map = LinkedHashMap<String, Any?>()
            for (i in 0 until c.columnCount) {
                val name = c.getColumnName(i)
                if (name == "id" || name == "uuid" || name == "hlc" || name == "origin") continue
                map[name] = when (c.getType(i)) {
                    android.database.Cursor.FIELD_TYPE_NULL -> null
                    android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                    android.database.Cursor.FIELD_TYPE_FLOAT -> c.getDouble(i)
                    else -> c.getString(i)
                }
            }
            map
        }

    private fun writeRow(context: Context, settings: TimetableSettings) {
        val db = db(context)
        val exists = db.query("SELECT 1 FROM `timetable_settings` WHERE `id` = 1 LIMIT 1")
            .use { it.moveToFirst() }
        if (exists) {
            updateRow(db, settings)
        } else {
            val origin = SyncPrefs.deviceId(context)
            val hlc = Hlc.format(System.currentTimeMillis(), 0, origin)
            insertRow(context, settings, hlc, origin)
        }
    }

    private fun businessValues(settings: TimetableSettings): Map<String, Any?> =
        TimetableWire.toWire(settings).filterKeys { it != "settingsVersion" } +
            ("settingsVersion" to TimetableWire.SETTINGS_VERSION)

    private fun updateRow(db: SupportSQLiteDatabase, settings: TimetableSettings) {
        val values = businessValues(settings)
        val columns = values.keys.joinToString(", ") { "`$it` = ?" }
        val args = values.values.map { it?.toString() ?: "" }.toTypedArray()
        db.execSQL("UPDATE `timetable_settings` SET $columns WHERE `id` = 1", args)
    }

    private fun insertRow(
        context: Context,
        settings: TimetableSettings,
        hlc: String,
        origin: String
    ) {
        insertRow(db(context), settings, hlc, origin)
    }

    private fun insertRow(
        db: SupportSQLiteDatabase,
        settings: TimetableSettings,
        hlc: String,
        origin: String
    ) {
        val values = LinkedHashMap<String, Any?>()
        values["id"] = 1
        values["uuid"] = TimetableWire.ID
        values["hlc"] = hlc
        values["origin"] = origin
        values.putAll(businessValues(settings))
        val names = values.keys.joinToString(", ") { "`$it`" }
        val marks = values.keys.joinToString(", ") { "?" }
        val args = values.values.map { it?.toString() ?: "" }.toTypedArray()
        db.execSQL("INSERT OR REPLACE INTO `timetable_settings` ($names) VALUES ($marks)", args)
    }

    private fun writeRowDirect(
        db: SupportSQLiteDatabase,
        settings: TimetableSettings,
        hlc: String,
        origin: String
    ) {
        val exists = db.query("SELECT 1 FROM `timetable_settings` WHERE `id` = 1 LIMIT 1")
            .use { it.moveToFirst() }
        if (exists) {
            val values = businessValues(settings)
            val columns = values.keys.joinToString(", ") { "`$it` = ?" }
            val args = values.values.map { it?.toString() ?: "" }.toTypedArray()
            db.execSQL("UPDATE `timetable_settings` SET $columns WHERE `id` = 1", args)
            if (hlc.isNotBlank()) {
                db.execSQL(
                    "UPDATE `timetable_settings` SET `hlc` = ?, `origin` = ? WHERE `id` = 1",
                    arrayOf(hlc, origin)
                )
            }
        } else {
            insertRow(db, settings, hlc, origin)
        }
    }

    private fun notifyListeners() {
        listeners.forEach { listener ->
            runCatching { listener.onSharedPreferenceChanged(null, null) }
        }
    }

    // ---------------- 内部：旧 SharedPreferences 兼容 ----------------

    private fun legacyPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun prefsFile(context: Context): java.io.File =
        java.io.File(context.applicationInfo.dataDir, "shared_prefs/$FILE.xml")

    private fun readLegacy(context: Context): TimetableSettings? {
        val raw = legacyPrefs(context).getString(KEY, null) ?: return null
        return runCatching { parseLegacy(raw) }.getOrNull()
    }

    /** 降级回退：数据库不可用时仍按旧格式保存（同步不会看到，但用户设置不丢）。 */
    private fun writeLegacy(context: Context, settings: TimetableSettings) {
        val raw = listOf(
            settings.semesterMonday.toEpochDay().toString(),
            settings.totalWeeks.toString(),
            if (settings.showWeekends) "1" else "0",
            settings.morningCount.toString(),
            settings.afternoonCount.toString(),
            settings.eveningCount.toString(),
            settings.periodMinutes.toString(),
            settings.breakMinutes.toString(),
            TimetableWire.encodePeriods(settings.periods),
            if (settings.showInactiveCourses) "1" else "0"
        ).joinToString("|")
        legacyPrefs(context).edit().putString(KEY, raw).apply()
    }

    /** 旧 `|` 分隔格式；只读，供迁移与降级回退。 */
    private fun parseLegacy(raw: String): TimetableSettings {
        val parts = raw.split('|')
        fun int(index: Int, fallback: Int) = parts.getOrNull(index)?.toIntOrNull() ?: fallback
        val morning = int(3, 4)
        val afternoon = int(4, 4)
        val evening = int(5, 3)
        val periodMinutes = int(6, 45)
        val breakMinutes = int(7, 5)
        val periods = TimetableWire.parsePeriods(parts.getOrNull(8))
            ?: TimetableSettings.generatePeriods(
                morning, afternoon, evening, periodMinutes, breakMinutes
            )
        return TimetableSettings(
            semesterMonday = java.time.LocalDate.ofEpochDay(parts.getOrNull(0)?.toLongOrNull() ?: 0L),
            totalWeeks = int(1, 20),
            showWeekends = parts.getOrNull(2) == "1",
            showInactiveCourses = parts.getOrNull(9)?.let { it == "1" } ?: true,
            morningCount = morning,
            afternoonCount = afternoon,
            eveningCount = evening,
            periodMinutes = periodMinutes,
            breakMinutes = breakMinutes,
            periods = periods
        )
    }
}
