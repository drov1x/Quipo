package app.quipo.domain

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * 白噪音场景。
 *
 * 资源约定（加资源时只按这个结构放文件即可，不需要改代码）：
 *
 * ```
 * app/src/main/assets/whitenoise/<场景名>.jpg        ← 封面，随 APK 打包
 * files/whitenoise/<场景名>/<音轨>.mp3                ← 音轨（内部目录，唯一真源）
 * files/whitenoise-covers/<场景名>.jpg                ← 本地封面，可写（资源接口上传）
 * ```
 *
 * `<场景名>` 同时是显示名和 id，文件夹名就是卡片上看到的文字。
 * 旧的外部私有目录 `Android/data/<包名>/files/whitenoise` 只做一次性迁移，
 * 迁移完成后不再参与列表/播放（见 [WhiteNoiseCatalog.ensureMigrated]）。
 */
data class WhiteNoiseScene(
    val id: String,
    val coverAsset: String?,
    val tracks: List<String>,
    /** 本地封面绝对路径（内部可写目录）；有值时 UI 优先加载它，其次 [coverAsset]。 */
    val coverFile: String? = null,
    /**
     * 本地封面内容版本（由文件 SHA-256 派生）。
     *
     * UI 缓存 key 会带上它：资源接口覆盖封面后即使大小/修改时间都没变（毫秒粒度），
     * 内容变了 key 也会变，不会命中旧图。没有本地封面时为 0。
     */
    val coverRevision: Long = 0L
) {
    val name: String get() = id
    val hasTracks: Boolean get() = tracks.isNotEmpty()
}

/** 场景封面的解析结果：本地封面优先，其次 APK 内置封面，都没有就是 none。 */
data class CoverInfo(
    /** 封面文件名（本地文件名或 assets 里的文件名）；没有封面时 null。 */
    val name: String?,
    /** "local" | "asset" | "none"。 */
    val source: String,
    /** 本地封面的 SHA-256；asset 可为 null，none 为 null。 */
    val sha256: String?,
    /** source=local 时的文件。 */
    val localFile: File?,
    /** source=asset 时的 assets 相对路径，例如 `whitenoise/雨.jpg`。 */
    val assetPath: String?
)

object WhiteNoiseCatalog {

    private const val TAG = "WhiteNoise"

    /** 内部音轨目录名（files/ 下）。 */
    private const val INTERNAL_DIR = "whitenoise"

    /** 本地封面目录名（files/ 下，可写）。 */
    private const val COVER_DIR = "whitenoise-covers"

    /** assets 里的封面目录。 */
    private const val ASSET_COVER_DIR = "whitenoise"

    /**
     * 旧外部目录一次性迁移完成标记。
     * 放在 filesDir 根下的独立文件：不在 `whitenoise/` 里（否则会被当成场景），
     * 也不跟场景目录混在一起。
     */
    private const val MIGRATION_MARKER = "whitenoise-migration-v1.done"

    val audioExtensions: Set<String> = setOf("mp3", "flac", "ogg", "m4a", "wav", "aac", "opus")

    /** 封面扩展名；顺序同时是本地封面/内置封面的固定优先级。 */
    val coverExtensions: List<String> = listOf("jpg", "jpeg", "png", "webp")

    private val migrationLock = Any()

    /** 音轨目录（内部唯一真源），不存在时创建。 */
    fun audioRoot(context: Context): File =
        File(context.filesDir, INTERNAL_DIR).also { it.mkdirs() }

    /** 本地封面根目录（可写），不存在时创建。 */
    fun coverRoot(context: Context): File =
        File(context.filesDir, COVER_DIR).also { it.mkdirs() }

    /** 旧位置：外部私有目录。迁移完成后不再参与列表/播放。 */
    fun externalRoot(context: Context): File? = context.getExternalFilesDir(INTERNAL_DIR)

    /** 迁移完成标记文件（独立于白噪音目录）。 */
    internal fun migrationMarker(context: Context): File = File(context.filesDir, MIGRATION_MARKER)

    fun isMigrated(context: Context): Boolean =
        runCatching { migrationMarker(context).isFile }.getOrDefault(false)

    /**
     * 把旧外部目录一次性迁移进内部目录；幂等、线程安全。
     *
     * - 逐个场景/音轨复制：先写 `.part`，校验长度后原子 rename；
     * - 同名文件以内部为准，不覆盖；外部源文件保留作备份，不删除；
     * - 外部目录为 null（外部存储暂不可用）时返回 false、不写标记，下次重试；
     *   外部目录不存在/为空则视为没有旧素材，可以完成；
     * - 所有文件都处理成功才写完成标记；失败返回 false、不写标记，下次调用重试。
     *
     * @return 迁移已完成（本次完成或之前已完成）时 true。
     */
    fun ensureMigrated(context: Context): Boolean =
        ensureMigrated(context, ::copyFileAtomically)

    /** 测试用入口：可注入复制实现，模拟部分失败。 */
    internal fun ensureMigrated(context: Context, copyFile: (File, File) -> Boolean): Boolean =
        ensureMigrated(context, { externalRoot(context) }, copyFile)

    /**
     * 测试用入口：可注入外部目录（模拟外部存储不可用返回 null），
     * 并可注入复制实现模拟部分失败。
     */
    internal fun ensureMigrated(
        context: Context,
        legacyRoot: () -> File?,
        copyFile: (File, File) -> Boolean = ::copyFileAtomically
    ): Boolean {
        if (isMigrated(context)) return true
        synchronized(migrationLock) {
            if (isMigrated(context)) return true
            val legacy = runCatching { legacyRoot() }.getOrNull()
            if (legacy == null) {
                // 外部存储暂不可用（未挂载等）：不能当成“没有旧素材”，不写标记，下次重试。
                Log.w(TAG, "外部目录不可用：保留迁移标记状态，下次重试")
                return false
            }
            val migrated = runCatching {
                // 目录不存在或为空 = 没有旧素材可迁，可以算完成（区别于 null）。
                if (!legacy.exists() || !legacy.isDirectory) true
                else migrateLegacy(legacy, audioRoot(context), copyFile)
            }.getOrDefault(false)
            if (!migrated) {
                Log.w(TAG, "旧外部目录迁移未完成：保留外部文件，下次重试")
                return false
            }
            // 标记写失败也算未完成：文件已复制，下次会因目标已存在而快速跳过，再补标记。
            val marked = runCatching {
                migrationMarker(context).writeText("whitenoise migration v1\n")
                true
            }.getOrDefault(false)
            if (!marked) Log.w(TAG, "迁移完成标记写入失败，下次重试")
            return marked
        }
    }

    /**
     * 迁移旧外部目录下的音轨。
     *
     * 只处理外部根下的一级场景目录里的音频文件（与旧扫描口径一致）；
     * 空目录、非音频文件、`.part`/隐藏临时文件都跳过，不影响迁移结果。
     */
    internal fun migrateLegacy(
        legacyRoot: File,
        internalRoot: File,
        copyFile: (File, File) -> Boolean = ::copyFileAtomically
    ): Boolean {
        internalRoot.mkdirs()
        val scenes = runCatching { legacyRoot.listFiles().orEmpty() }
            .getOrDefault(emptyArray())
            .filter { it.isDirectory }
            .sortedBy { it.name }
        var allCopied = true
        scenes.forEach { sceneDir ->
            val tracks = runCatching { sceneDir.listFiles().orEmpty() }
                .getOrDefault(emptyArray())
                .filter { it.isFile && it.extension.lowercase() in audioExtensions }
                .sortedBy { it.name }
            if (tracks.isEmpty()) return@forEach
            val targetDir = File(internalRoot, sceneDir.name)
            tracks.forEach trackLoop@{ source ->
                val target = File(targetDir, source.name)
                if (target.exists()) {
                    // 内部已是真源：同名不覆盖
                    Log.i(TAG, "迁移跳过，内部已存在: ${target.absolutePath}")
                    return@trackLoop
                }
                if (!targetDir.exists() && !targetDir.mkdirs()) {
                    Log.w(TAG, "迁移失败，无法创建目录: ${targetDir.absolutePath}")
                    allCopied = false
                    return@trackLoop
                }
                val ok = runCatching { copyFile(source, target) }.getOrDefault(false)
                if (!ok) {
                    Log.w(TAG, "迁移失败: ${source.absolutePath}")
                    allCopied = false
                }
            }
        }
        return allCopied
    }

    /** 复制到同目录 `.part`，长度一致后原子 rename；失败不留半文件。 */
    internal fun copyFileAtomically(source: File, target: File): Boolean {
        val dir = target.parentFile ?: return false
        if (!dir.exists() && !dir.mkdirs()) return false
        val part = File(dir, ".${target.name}.part")
        runCatching { if (part.exists()) part.delete() }
        var renamed = false
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(part).use { output -> input.copyTo(output) }
            }
            if (part.length() != source.length()) return false
            renamed = part.renameTo(target)
            return renamed
        } finally {
            if (!renamed) runCatching { part.delete() }
        }
    }

    /**
     * 扫描全部场景。
     *
     * 迁移完成后只读内部 `files/whitenoise`；迁移未完成（失败）时保留
     * 内部 + 旧外部合并，保证 App 还能播放旧素材（资源 API 此时返回 503）。
     * 以音轨目录下的一级子文件夹为准（没有音轨的场景不显示），
     * 场景内音轨按文件名排序、按绝对路径去重。
     */
    fun load(context: Context): List<WhiteNoiseScene> {
        val roots = if (isMigrated(context)) {
            listOf(audioRoot(context))
        } else {
            listOfNotNull(audioRoot(context), externalRoot(context))
        }
        val byScene = linkedMapOf<String, MutableList<String>>()

        roots.forEach { root ->
            runCatching { root.listFiles().orEmpty() }
                .getOrDefault(emptyArray())
                .filter { it.isDirectory }
                .sortedBy { it.name }
                .forEach { dir ->
                    val tracks = runCatching { dir.listFiles().orEmpty() }
                        .getOrDefault(emptyArray())
                        .filter { it.isFile && it.extension.lowercase() in audioExtensions }
                        .sortedBy { it.name }
                        .map { it.absolutePath }
                    if (tracks.isNotEmpty()) {
                        byScene.getOrPut(dir.name) { mutableListOf() }
                            .apply { tracks.forEach { p -> if (p !in this) add(p) } }
                    }
                }
        }

        // 全局按场景名排序：内部/外部两个 root 分别排序后合并，顺序也必须一致。
        return byScene.entries.sortedBy { it.key }.map { (id, tracks) ->
            val localCover = localCoverFile(context, id)
            WhiteNoiseScene(
                id = id,
                coverAsset = assetCoverPath(context, id),
                tracks = tracks,
                coverFile = localCover?.absolutePath,
                coverRevision = localCover?.let { coverRevision(it) } ?: 0L
            )
        }
    }

    /**
     * 本地封面内容版本：取 SHA-256 前 16 个 hex 位作为无符号 Long。
     * 内容不变时稳定；读失败为 0（此时 UI key 仍含 size/mtime）。
     */
    internal fun coverRevision(file: File): Long =
        sha256(file)
            ?.take(16)
            ?.let { runCatching { java.lang.Long.parseUnsignedLong(it, 16) }.getOrDefault(0L) }
            ?: 0L

    /**
     * 本地封面文件：按 [coverExtensions] 的固定优先级找；同扩展名多个时按文件名排序，
     * 保证结果确定。
     */
    fun localCoverFile(context: Context, scene: String): File? {
        if (scene.isEmpty()) return null
        val files = runCatching { coverRoot(context).listFiles().orEmpty() }
            .getOrDefault(emptyArray())
            .filter { it.isFile }
            .sortedBy { it.name }
        coverExtensions.forEach { ext ->
            files.firstOrNull { it.name.equals("$scene.$ext", ignoreCase = true) }
                ?.let { return it }
        }
        return null
    }

    /** APK 内置封面相对 assets 的路径（例如 `whitenoise/雨.jpg`），没有则 null。 */
    fun assetCoverPath(context: Context, scene: String): String? =
        assetCoverPath(scene) { assetExists(context, it) }

    /** 测试用：把 assets 是否存在抽成可注入的查找函数。 */
    internal fun assetCoverPath(scene: String, exists: (String) -> Boolean): String? {
        if (scene.isEmpty()) return null
        return coverExtensions
            .map { "$ASSET_COVER_DIR/$scene.$it" }
            .firstOrNull(exists)
    }

    /** 封面解析：本地优先，其次内置 assets，最后 none。 */
    fun coverInfo(context: Context, scene: String): CoverInfo =
        coverInfo(scene, localCoverFile(context, scene)) { assetExists(context, it) }

    /** 测试用：本地文件与 assets 查找都可注入（Robolectric 打不开中文名 assets）。 */
    internal fun coverInfo(
        scene: String,
        local: File?,
        assetExists: (String) -> Boolean
    ): CoverInfo {
        if (local != null) {
            return CoverInfo(
                name = local.name,
                source = "local",
                sha256 = sha256(local),
                localFile = local,
                assetPath = null
            )
        }
        val asset = assetCoverPath(scene, assetExists)
        if (asset != null) {
            return CoverInfo(
                name = asset.substringAfterLast('/'),
                source = "asset",
                sha256 = null,
                localFile = null,
                assetPath = asset
            )
        }
        return CoverInfo(
            name = null,
            source = "none",
            sha256 = null,
            localFile = null,
            assetPath = null
        )
    }

    /** 文件 SHA-256 小写 hex；读失败返回 null。 */
    internal fun sha256(file: File): String? = runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        digest.digest().joinToString("") { byte ->
            (byte.toInt() and 0xff).toString(16).padStart(2, '0')
        }
    }.getOrNull()

    private fun assetExists(context: Context, path: String): Boolean = runCatching {
        context.assets.open(path).close()
        true
    }.getOrDefault(false)
}
