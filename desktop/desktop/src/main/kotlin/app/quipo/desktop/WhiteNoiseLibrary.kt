package app.quipo.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID

/**
 * 电脑白噪音库的纯逻辑 + 阻塞文件 IO（不依赖 Compose）。
 *
 * 存储约定与安卓互通：`<数据目录>/whitenoise/<场景名>/`，目录名就是场景名，
 * 目录里的音频是音轨，`cover.<jpg|png|webp>` 是规范封面。
 * 所有函数都是阻塞的，UI 必须在 `Dispatchers.IO` 上调用；测试直接用临时目录。
 */

/** 电脑库管理的音频扩展名：包含手机能播、电脑只能转发的格式，避免同步链路丢文件。 */
internal val LIBRARY_AUDIO_EXTS: Set<String> = PC_KNOWN_AUDIO_EXTS

/** 电脑库封面扩展名（复用手机资源的同一口径）。 */
internal val LIBRARY_COVER_EXTS: Set<String> = COVER_EXTENSIONS

/** 场景名最长 UTF-8 字节数（对齐手机路径段上限）。 */
internal const val SCENE_NAME_MAX_BYTES = RESOURCE_SEGMENT_MAX_BYTES

private val SCENE_ILLEGAL_CHARS = setOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')

/** 电脑库里的一个场景（目录）。管理视图会显示所有合法目录，包括空目录。 */
data class LibraryScene(
    val id: String,
    val name: String,
    val dir: File,
    val tracks: List<File>,
    val cover: File?,
    val otherFiles: List<File>
) {
    val totalBytes: Long get() = tracks.sumOf { it.length() } + (cover?.length() ?: 0L)
}

/** 保存时对封面的处理方式。 */
enum class CoverAction { KEEP, REMOVE, REPLACE }

/** 保存结果：成功/失败都带一句中文信息，UI 直接展示。 */
data class PcSceneSaveResult(val ok: Boolean, val message: String) {
    companion object {
        fun success(message: String) = PcSceneSaveResult(true, message)
        fun failure(message: String) = PcSceneSaveResult(false, message)
    }
}

// ---------------- 扫描 ----------------

/** 选封面：`cover.*` 优先，否则图片按小写名 + 原名排序取第一个（结果确定）。 */
private fun pickCover(files: List<File>): File? {
    val images = files
        .filter { fileExtensionOf(it.name) in LIBRARY_COVER_EXTS }
        .sortedWith(compareBy({ it.name.lowercase(Locale.US) }, { it.name }))
    return images.firstOrNull { it.name.substringBefore('.').equals("cover", ignoreCase = true) }
        ?: images.firstOrNull()
}

/** 扫电脑库（管理视图）：跳过隐藏目录/符号链接，保留空场景，便于修复或删除。 */
fun loadPcLibraryScenes(root: File): List<LibraryScene> {
    if (!root.isDirectory) return emptyList()
    return root.listFiles()
        ?.filter {
            it.isDirectory && !it.name.startsWith(".") && !Files.isSymbolicLink(it.toPath())
        }
        ?.sortedWith(compareBy({ it.name.lowercase(Locale.US) }, { it.name }))
        ?.map { dir ->
            val files = dir.listFiles()?.filter { it.isFile } ?: emptyList()
            val tracks = files
                .filter { fileExtensionOf(it.name) in LIBRARY_AUDIO_EXTS }
                .sortedWith(compareBy({ it.name.lowercase(Locale.US) }, { it.name }))
            val cover = pickCover(files)
            val others = files.filter { it != cover && it !in tracks }
            LibraryScene(
                id = dir.name,
                name = dir.name,
                dir = dir,
                tracks = tracks,
                cover = cover,
                otherFiles = others
            )
        }
        ?: emptyList()
}

/** 现有场景名（目录名），用于重名校验。 */
fun existingPcSceneNames(root: File): List<String> =
    root.listFiles()
        ?.filter {
            it.isDirectory && !it.name.startsWith(".") && !Files.isSymbolicLink(it.toPath())
        }
        ?.map { it.name }
        ?.sortedWith(compareBy({ it.lowercase(Locale.US) }, { it }))
        ?: emptyList()

// ---------------- 命名 / 文件校验 ----------------

/**
 * 校验电脑场景名；返回中文错误，合法为 null。
 * 不做静默清洗：非法字符、前导点、保留名、超长、大小写不敏感重名都直接拒绝。
 * [originalName] 是编辑时的旧名（改名到自己、仅大小写改名都允许）。
 */
fun checkPcSceneName(
    raw: String,
    existingNames: Collection<String>,
    originalName: String? = null
): String? {
    val name = raw.trim()
    if (name.isEmpty()) return "请输入场景名"
    if (name == "." || name == "..") return "场景名不能是 . 或 .."
    if (name.startsWith(".")) return "场景名不能以 . 开头"
    if (name.endsWith(".")) return "场景名不能以 . 结尾"
    if (name.any { it in SCENE_ILLEGAL_CHARS || Character.isISOControl(it) }) {
        return "场景名不能包含 \\ / : * ? \" < > | 或控制字符"
    }
    if (isWindowsReservedName(name)) return "「$name」是 Windows 保留名，请换一个名字"
    if (name.toByteArray(Charsets.UTF_8).size > SCENE_NAME_MAX_BYTES) {
        return "场景名过长（UTF-8 最多 $SCENE_NAME_MAX_BYTES 字节），请缩短"
    }
    val collision = existingNames.firstOrNull { existing ->
        val isOriginal = originalName != null && existing.equals(originalName, ignoreCase = true)
        !isOriginal && existing.equals(name, ignoreCase = true)
    }
    if (collision != null) return "已有同名场景，请换一个名字"
    return null
}

/** 按文件头识别封面真实类型；返回 jpg/png/webp，不是支持的图片则为 null。 */
fun detectPcCoverExtension(file: File): String? =
    detectImageExtension(readHead(file))?.takeIf { it in LIBRARY_COVER_EXTS }

/** 校验封面：文件存在、非空、文件头是 jpg/png/webp。 */
fun validatePcCover(file: File): String? {
    if (!file.isFile) return "封面文件不存在：${file.name}"
    if (file.length() <= 0L) return "封面文件是空的：${file.name}"
    if (detectPcCoverExtension(file) == null) return "不支持的封面格式：只支持 jpg / png / webp"
    return null
}

/** 校验音频：文件存在、扩展名在支持集合、非空。 */
fun validatePcAudio(file: File): String? {
    if (!file.isFile) return "音频文件不存在：${file.name}"
    val ext = fileExtensionOf(file.name)
    if (ext.isEmpty()) return "「${file.name}」没有扩展名"
    if (ext !in LIBRARY_AUDIO_EXTS) {
        return "「${file.name}」格式不支持（支持：${LIBRARY_AUDIO_EXTS.sorted().joinToString(" / ")}）"
    }
    if (file.length() <= 0L) return "「${file.name}」是空文件"
    return null
}

// ---------------- 保存 ----------------

private fun randomSuffix(): String = UUID.randomUUID().toString().replace("-", "").take(8)

private fun copyInto(source: File, targetDir: File): File {
    val target = File(targetDir, source.name)
    if (source.canonicalFile == target.canonicalFile) return target
    if (target.exists()) throw IllegalStateException("目标已存在：${target.name}")
    source.inputStream().use { input ->
        target.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
    }
    if (target.length() != source.length()) {
        target.delete()
        throw IllegalStateException("复制不完整：${source.name}")
    }
    return target
}

/** 把封面按真实类型写成 `cover.<ext>`；返回落盘文件。 */
private fun writeCover(targetDir: File, source: File): File {
    val ext = detectPcCoverExtension(source)
        ?: throw IllegalArgumentException("不支持的封面格式：只支持 jpg / png / webp")
    val target = coverTargetFile(targetDir, ext)
    if (source.canonicalFile != target.canonicalFile) {
        val temp = File(targetDir, ".tmp-cover.$ext")
        try {
            source.copyTo(temp, overwrite = true)
            Files.move(
                temp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        } finally {
            temp.delete()
        }
    }
    return target
}

private fun moveDir(source: File, target: File) {
    runCatching {
        Files.move(source.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }.recoverCatching {
        Files.move(source.toPath(), target.toPath())
    }.getOrThrow()
}

/**
 * 新建或编辑一个电脑场景（阻塞 IO）。
 *
 * - [originalName] 为 null 表示新建；否则是编辑现有目录（可改名）。
 * - [coverSource] + [coverAction] = REPLACE 时换封面；REMOVE 删封面；KEEP 不动。
 * - [keepTracks] 是编辑时保留的原音轨；[addTracks] 是新加入的音轨（保存时才复制）。
 * - 新建要求至少 1 首音频；编辑后也至少保留 1 首。
 *
 * 失败不会留下半成品（新建走隐藏临时目录，最后一次性 move）。
 */
fun savePcScene(
    root: File,
    name: String,
    originalName: String? = null,
    coverSource: File? = null,
    coverAction: CoverAction = CoverAction.KEEP,
    keepTracks: List<File> = emptyList(),
    addTracks: List<File> = emptyList()
): PcSceneSaveResult {
    if (!root.exists() && !root.mkdirs()) {
        return PcSceneSaveResult.failure("无法创建白噪音目录：${root.absolutePath}")
    }
    if (!root.isDirectory) return PcSceneSaveResult.failure("白噪音目录不可用：${root.absolutePath}")
    cleanupStaleTemp(root)

    val trimmed = name.trim()
    checkPcSceneName(trimmed, existingPcSceneNames(root), originalName)?.let {
        return PcSceneSaveResult.failure(it)
    }

    val editing = originalName != null
    var sceneDir = if (editing) File(root, originalName!!) else null
    if (editing) {
        if (sceneDir?.isDirectory != true) return PcSceneSaveResult.failure("场景不存在，可能已被删除")
        if (!sceneDir!!.name.equals(originalName, ignoreCase = true)) {
            return PcSceneSaveResult.failure("场景目录与名称不一致，请刷新后重试")
        }
    }

    if (coverAction == CoverAction.REPLACE) {
        if (coverSource == null) return PcSceneSaveResult.failure("请选择封面图片")
        validatePcCover(coverSource)?.let { return PcSceneSaveResult.failure(it) }
    }

    val kept = if (editing) keepTracks.distinctBy { it.absolutePath } else emptyList()
    kept.forEach { file ->
        if (!file.isFile) return PcSceneSaveResult.failure("音轨不存在：${file.name}")
        if (file.parentFile?.canonicalFile != sceneDir!!.canonicalFile) {
            return PcSceneSaveResult.failure("音轨不在场景目录里：${file.name}")
        }
    }
    val seenNames = kept.map { it.name.lowercase(Locale.US) }.toMutableSet()
    val added = mutableListOf<File>()
    addTracks.forEach { file ->
        validatePcAudio(file)?.let { return PcSceneSaveResult.failure(it) }
        val key = file.name.lowercase(Locale.US)
        if (!seenNames.add(key)) {
            return PcSceneSaveResult.failure("同名音频已存在：${file.name}（先移除旧音频再加）")
        }
        added += file
    }
    if (kept.size + added.size == 0) {
        return PcSceneSaveResult.failure("至少添加 1 首音频")
    }

    val coverToWrite = if (coverAction == CoverAction.REPLACE) coverSource else null
    return if (!editing) {
        createScene(root, trimmed, coverToWrite, added)
    } else {
        editScene(root, sceneDir!!, trimmed, coverToWrite, coverAction, kept, added)
    }
}

private fun createScene(
    root: File,
    name: String,
    coverSource: File?,
    tracks: List<File>
): PcSceneSaveResult {
    val target = File(root, name)
    if (target.exists()) return PcSceneSaveResult.failure("已有同名场景，请换一个名字")
    val temp = File(root, ".tmp-${randomSuffix()}")
    try {
        if (!temp.mkdirs()) return PcSceneSaveResult.failure("无法创建临时目录：${temp.name}")
        tracks.forEach { copyInto(it, temp) }
        coverSource?.let { writeCover(temp, it) }
        moveDir(temp, target)
        return PcSceneSaveResult.success("已创建场景「$name」")
    } catch (t: Throwable) {
        temp.deleteRecursively()
        target.takeIf { it.exists() && it.listFiles().isNullOrEmpty() }?.deleteRecursively()
        return PcSceneSaveResult.failure("创建场景失败：${t.message ?: t.javaClass.simpleName}")
    }
}

private fun editScene(
    root: File,
    sourceDir: File,
    name: String,
    coverSource: File?,
    coverAction: CoverAction,
    keepTracks: List<File>,
    addTracks: List<File>
): PcSceneSaveResult {
    val originalName = sourceDir.name
    val renaming = originalName != name
    val onlyCaseChange = originalName.equals(name, ignoreCase = true) && renaming
    if (renaming) {
        val target = File(root, name)
        // Windows 大小写不敏感：仅改大小写时 target.exists() 会是同一个目录。
        if (target.exists() && !onlyCaseChange) {
            return PcSceneSaveResult.failure("已有同名场景，请换一个名字")
        }
    }
    val keepNames = keepTracks.map { it.name.lowercase(Locale.US) }.toSet()
    val removedNames = (sourceDir.listFiles() ?: emptyArray()).filter {
        it.isFile && fileExtensionOf(it.name) in LIBRARY_AUDIO_EXTS &&
            it.name.lowercase(Locale.US) !in keepNames
    }.map { it.name }

    // 播放中先停：Windows 上打开的文件句柄会让改名/覆盖失败。
    if (renaming || addTracks.isNotEmpty() || removedNames.isNotEmpty() ||
        coverAction != CoverAction.KEEP
    ) {
        NoiseEngine.stopAndWait(originalName)
    }

    val addedKeys = addTracks.map { it.name.lowercase(Locale.US) }.toSet()
    // 先把所有要移除/替换的文件挪到同目录隐藏备份；任一步失败都按原样恢复，
    // 最后一步才做改名（唯一提交点），避免「目录已改名但界面还按旧名」。
    val replacedOld = removedNames.filter { it.lowercase(Locale.US) in addedKeys }
    val removedOthers = removedNames.filter { it.lowercase(Locale.US) !in addedKeys }
    val currentCover = sourceDir.listFiles()?.filter { it.isFile }?.let { pickCover(it) }
    val oldCoverFiles = mutableListOf<File>()
    if (coverAction == CoverAction.REPLACE || coverAction == CoverAction.REMOVE) {
        sourceDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val isCoverName = file.name.substringBefore('.').equals("cover", ignoreCase = true) &&
                fileExtensionOf(file.name) in LIBRARY_COVER_EXTS
            if (isCoverName || file == currentCover) oldCoverFiles += file
        }
    }
    val backups = mutableListOf<Pair<File, File>>()
    val copied = mutableListOf<File>()
    var newCover: File? = null
    fun backup(file: File, label: String) {
        if (!file.isFile) return
        val bak = File(sourceDir, ".tmp-old-${randomSuffix()}.bak")
        if (!file.renameTo(bak)) throw IllegalStateException("无法备份${label}：${file.name}")
        backups += file to bak
    }
    fun restoreAll() {
        copied.forEach { it.delete() }
        newCover?.takeIf { it.parentFile == sourceDir }?.delete()
        backups.asReversed().forEach { (original, bak) ->
            if (bak.isFile) {
                runCatching {
                    Files.move(bak.toPath(), original.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            }
        }
    }
    try {
        replacedOld.forEach { backup(File(sourceDir, it), "同名音频") }
        addTracks.forEach { copied += copyInto(it, sourceDir) }
        if (coverAction == CoverAction.REPLACE && coverSource != null) {
            oldCoverFiles.forEach { backup(it, "旧封面") }
            newCover = writeCover(sourceDir, coverSource)
        } else if (coverAction == CoverAction.REMOVE) {
            oldCoverFiles.forEach { backup(it, "旧封面") }
        }
        removedOthers.forEach { oldName -> backup(File(sourceDir, oldName), "旧音轨") }
        if (sourceDir.listFiles()?.count { it.isFile && fileExtensionOf(it.name) in LIBRARY_AUDIO_EXTS } == 0) {
            throw IllegalStateException("场景至少需要 1 首音频")
        }
    } catch (t: Throwable) {
        restoreAll()
        return PcSceneSaveResult.failure("保存失败：${t.message ?: t.javaClass.simpleName}")
    }

    var dir = sourceDir
    if (renaming) {
        val target = File(root, name)
        try {
            if (onlyCaseChange) {
                val temp = File(root, ".tmp-rename-${randomSuffix()}")
                moveDir(dir, temp)
                runCatching { moveDir(temp, target) }.onFailure { moveDir(temp, dir) }.getOrThrow()
            } else {
                moveDir(dir, target)
            }
            dir = target
        } catch (t: Throwable) {
            restoreAll()
            return PcSceneSaveResult.failure(
                "改名失败：${t.message ?: t.javaClass.simpleName}（文件可能正在播放或被占用）"
            )
        }
    }
    // 全部成功后才删备份（改名后备份随目录一起移动，按新目录定位）。
    backups.forEach { (_, bak) -> File(dir, bak.name).delete() }
    return PcSceneSaveResult.success("已保存「$name」")
}

// ---------------- 删除 ----------------

/**
 * 删除场景（阻塞 IO）。成功返回 null，失败返回中文错误。
 * 先移到隐藏 `.trash-` 目录再递归删，避免删一半留下残场景。
 */
fun deletePcScene(root: File, sceneName: String): String? {
    val dir = File(root, sceneName)
    if (!dir.isDirectory) return "场景不存在，可能已被删除"
    NoiseEngine.stopAndWait(sceneName)
    val trash = File(root, ".trash-${randomSuffix()}")
    val moved = runCatching {
        Files.move(dir.toPath(), trash.toPath(), StandardCopyOption.ATOMIC_MOVE)
    }.recoverCatching {
        Files.move(dir.toPath(), trash.toPath())
    }
    if (moved.isFailure) {
        return "删除场景失败：${moved.exceptionOrNull()?.message ?: "文件可能正在被占用"}"
    }
    return if (trash.deleteRecursively()) {
        null
    } else {
        "场景已移出，但清理失败：${trash.absolutePath}（可手动删除）"
    }
}

// ---------------- 临时文件 ----------------

/**
 * 清理电脑库里残留的隐藏临时目录/文件（`.tmp*`、`.trash*`、`*.tmp`）。
 * 只删超过 [maxAgeMs] 的，避免误删正在进行中的操作。
 */
fun cleanupStaleTemp(root: File, maxAgeMs: Long = 24 * 60 * 60 * 1000L): Int {
    if (!root.isDirectory) return 0
    val now = System.currentTimeMillis()
    var removed = 0
    root.listFiles()?.forEach { file ->
        val internal = file.name.startsWith(".tmp") || file.name.startsWith(".trash") ||
            file.name.endsWith(".tmp")
        if (internal && now - file.lastModified() > maxAgeMs && file.deleteRecursively()) {
            removed++
        }
    }
    return removed
}
