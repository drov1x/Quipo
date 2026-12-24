package app.quipo.data

import android.content.Context
import android.content.SharedPreferences
import androidx.sqlite.db.SupportSQLiteDatabase
import app.quipo.sync.Hlc
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 全局主题色的持久化（F08 最小外观同步）：
 *
 * - **主源**是同步私有表 `appearance_settings` 的单例行（`id = 1`、`uuid = 'main'`），
 *   随 `appearance` 实体跨端同步（整行 HLC LWW，见 `tmp/F08-appearance-sync-design.md`）；
 * - 旧的 `settings` SharedPreferences 里的 `base_color` 只用于**一次性迁移**与降级回退副本；
 * - 只有主题色走这里：theme_mode / card_glow / view_mode / dock_items / 其它偏好仍是本机 Prefs。
 *
 * 迁移规则（与 F06 `TimetablePrefs` 一致）：只有旧键**确有保存记录**时才建行并排 outbox；
 * 从未改过主题色的设备不主动发布默认值，避免默认 5 压掉另一台设备的真实选择。
 */
object AppearancePrefs {

    const val ID = "main"
    const val TABLE = "appearance_settings"
    const val SETTINGS_VERSION = 1
    const val DEFAULT_BASE_COLOR = 5
    const val MIN_BASE_COLOR = 0
    const val MAX_BASE_COLOR = 18

    private const val FILE = "settings"
    private const val KEY_BASE_COLOR = "base_color"
    private const val KEY_MIGRATED = "appearance_migrated"

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<SharedPreferences.OnSharedPreferenceChangeListener>()

    @Volatile
    private var cache: Int? = null

    /** 缓存所属的数据库实例：测试重置数据库（新实例）后缓存必须失效，否则跨用例串数据。 */
    @Volatile
    private var cacheDb: SupportSQLiteDatabase? = null

    // ---------------- 公开 API ----------------

    /** 当前主题色索引：同步行 → 旧 Prefs 回退 → 默认 5；任何来源都夹到 0..18。 */
    fun baseColor(context: Context): Int {
        val db = runCatching { db(context) }.getOrNull()
        cache?.let { if (db != null && cacheDb === db) return it }
        synchronized(lock) {
            cache?.let { if (db != null && cacheDb === db) return it }
            val fromRow = runCatching {
                db?.let { readRow(it) }?.let { row -> clamp((row["baseColor"] as? Number)?.toInt()) }
            }.getOrNull()
            val value = fromRow ?: clamp(legacyPrefs(context).getInt(KEY_BASE_COLOR, DEFAULT_BASE_COLOR))
            cache = value
            cacheDb = db
            return value
        }
    }

    /**
     * 保存主题色。越界直接拒绝（不静默改成默认值）。
     *
     * 数据库不可用时退回旧 Prefs，保证用户选择不丢；下次启动再迁移。
     */
    fun setBaseColor(context: Context, index: Int) {
        require(index in MIN_BASE_COLOR..MAX_BASE_COLOR) {
            "主题色索引越界：$index（应为 $MIN_BASE_COLOR..$MAX_BASE_COLOR）"
        }
        val written = runCatching { writeRow(context, index) }.isSuccess
        if (!written) legacyPrefs(context).edit().putInt(KEY_BASE_COLOR, index).apply()
        cache = index
        cacheDb = runCatching { db(context) }.getOrNull()
        notifyListeners()
    }

    /**
     * 监听主题色变化。
     *
     * 返回类型仍沿用 [SharedPreferences.OnSharedPreferenceChangeListener]（调用方/测试不改），
     * 内部是自己的监听表：主源已不是 SharedPreferences。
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

    /** 一次性把旧 Prefs 里的主题色迁进同步行（幂等）。 */
    fun ensureMigrated(context: Context) {
        synchronized(lock) {
            val prefs = legacyPrefs(context)
            if (prefs.getBoolean(KEY_MIGRATED, false)) return
            if (readRow(context) != null) {
                // 行已存在（例如用户先保存过）：旧文件不再是主源，记标记避免每次启动重复检查。
                prefs.edit().putBoolean(KEY_MIGRATED, true).commit()
                return
            }
            if (!prefs.contains(KEY_BASE_COLOR)) return
            val value = clamp(prefs.getInt(KEY_BASE_COLOR, DEFAULT_BASE_COLOR))
            val origin = SyncPrefs.deviceId(context)
            // 旧值没有自己的时间戳：用 prefs 文件的 mtime 当物理时间，别把历史值伪装成“今天”。
            val physical = prefsFile(context).lastModified().coerceAtLeast(0L)
            val hlc = Hlc.format(physical, 0, origin)
            insertRow(context, value, hlc, origin)
            prefs.edit().putBoolean(KEY_MIGRATED, true).commit()
            cache = null
        }
    }

    /** 同步/备份恢复应用之后：重读行、刷新缓存并通知（页面/小组件据此刷新）。 */
    fun onExternalChanged(context: Context) {
        synchronized(lock) {
            cache = null
            cache = baseColor(context)
            cacheDb = runCatching { db(context) }.getOrNull()
        }
        notifyListeners()
    }

    /** 当前行元数据（供备份导出带 uuid/hlc/origin/settingsVersion/baseColor）；无行返回空。 */
    fun currentRowMeta(context: Context): Map<String, Any?> {
        val db = runCatching { db(context) }.getOrNull() ?: return emptyMap()
        return db.query(
            "SELECT `uuid`,`hlc`,`origin`,`settingsVersion`,`baseColor` FROM `$TABLE` WHERE `id` = 1 LIMIT 1"
        ).use { c ->
            if (!c.moveToFirst()) emptyMap()
            else mapOf(
                "uuid" to c.getString(0),
                "hlc" to c.getString(1),
                "origin" to c.getString(2),
                "settingsVersion" to c.getInt(3),
                "baseColor" to c.getInt(4)
            )
        }
    }

    /** 备份导出用：只有当前确有行时才返回；无行返回 null（不制造默认行）。 */
    fun currentBackup(context: Context): AppearanceBackup? {
        val meta = currentRowMeta(context)
        if (meta.isEmpty()) return null
        return AppearanceBackup(
            settingsVersion = (meta["settingsVersion"] as? Number)?.toInt() ?: SETTINGS_VERSION,
            baseColor = clamp((meta["baseColor"] as? Number)?.toInt()),
            uuid = (meta["uuid"] as? String)?.ifBlank { ID } ?: ID,
            hlc = meta["hlc"] as? String ?: "",
            origin = meta["origin"] as? String ?: ""
        )
    }

    /**
     * 备份恢复用：在调用方的事务内直接写行（`applying=1` 时不排 outbox），不触发监听。
     * 调用方提交后须调 [onExternalChanged]。
     */
    fun writeRestoredRow(
        db: SupportSQLiteDatabase,
        settingsVersion: Int,
        baseColor: Int,
        hlc: String?,
        origin: String?
    ) {
        require(baseColor in MIN_BASE_COLOR..MAX_BASE_COLOR) { "备份主题色越界：$baseColor" }
        val version = settingsVersion.coerceAtLeast(1)
        val hlcText = hlc ?: ""
        val originText = origin ?: ""
        val exists = db.query("SELECT 1 FROM `$TABLE` WHERE `id` = 1 LIMIT 1").use { it.moveToFirst() }
        if (exists) {
            db.execSQL(
                "UPDATE `$TABLE` SET `settingsVersion` = ?, `baseColor` = ? WHERE `id` = 1",
                arrayOf<Any?>(version, baseColor)
            )
            if (hlcText.isNotBlank()) {
                db.execSQL(
                    "UPDATE `$TABLE` SET `hlc` = ?, `origin` = ? WHERE `id` = 1",
                    arrayOf(hlcText, originText)
                )
            }
        } else {
            db.execSQL(
                "INSERT OR REPLACE INTO `$TABLE` (`id`,`uuid`,`hlc`,`origin`,`settingsVersion`,`baseColor`) " +
                    "VALUES (1, ?, ?, ?, ?, ?)",
                arrayOf<Any?>(ID, hlcText, originText, version, baseColor)
            )
        }
        cache = null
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
        db.query("SELECT * FROM `$TABLE` WHERE `id` = 1 LIMIT 1").use { c ->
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

    private fun writeRow(context: Context, index: Int) {
        val db = db(context)
        val exists = db.query("SELECT 1 FROM `$TABLE` WHERE `id` = 1 LIMIT 1").use { it.moveToFirst() }
        if (exists) {
            db.execSQL(
                "UPDATE `$TABLE` SET `baseColor` = ?, `settingsVersion` = ? WHERE `id` = 1",
                arrayOf<Any?>(index, SETTINGS_VERSION)
            )
        } else {
            val origin = SyncPrefs.deviceId(context)
            insertRow(context, index, Hlc.format(System.currentTimeMillis(), 0, origin), origin)
        }
    }

    private fun insertRow(context: Context, index: Int, hlc: String, origin: String) {
        insertRow(db(context), index, hlc, origin)
    }

    private fun insertRow(db: SupportSQLiteDatabase, index: Int, hlc: String, origin: String) {
        db.execSQL(
            "INSERT OR REPLACE INTO `$TABLE` (`id`,`uuid`,`hlc`,`origin`,`settingsVersion`,`baseColor`) " +
                "VALUES (1, ?, ?, ?, ?, ?)",
            arrayOf<Any?>(ID, hlc, origin, SETTINGS_VERSION, index)
        )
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

    private fun clamp(value: Int?): Int =
        (value ?: DEFAULT_BASE_COLOR).coerceIn(MIN_BASE_COLOR, MAX_BASE_COLOR)
}
