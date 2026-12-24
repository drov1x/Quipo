package app.quipo.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale

/**
 * 「手机白噪音资源」的纯逻辑：清单校验、Windows 文件名清洗、上传计划、下载落点、
 * 错误码文案、进度汇总。
 *
 * 这里刻意不依赖 Compose，也不发网络请求，方便单测；UI 与网络调用在
 * [WhiteNoiseResourceDialog] 里。协议口径见 ToA.md。
 */

/**
 * PC 本地真正能解码的音频扩展名：wav 由 JDK 自带，mp3 靠 mp3spi，flac 靠 jflac。
 * 没有解码 SPI 的格式（ogg/m4a/aac/opus）仍可管理和同步到手机，但不能冒充可试听。
 */
internal val PC_PLAYABLE_AUDIO_EXTS = setOf("mp3", "wav", "flac")

/** 两端资源协议里已知的音频扩展名；电脑不支持解码的也要能收下并发送给手机。 */
internal val PC_KNOWN_AUDIO_EXTS = PC_PLAYABLE_AUDIO_EXTS + setOf("ogg", "m4a", "aac", "opus")

/** PC 端能显示的封面扩展名。 */
internal val COVER_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

/** 手机/PC 路径段的最大 UTF-8 字节数（ToA §1.7）。 */
internal const val RESOURCE_SEGMENT_MAX_BYTES = 160

// ---------------- 路径段校验 ----------------

/** 校验一个场景名/文件名（解码后）能否作为资源路径段；返回错误文案，合法为 null。 */
fun validateResourceSegment(raw: String): String? = when {
    raw.isEmpty() -> "名称不能为空"
    raw == "." || raw == ".." -> "名称不能是 . 或 .."
    raw.any { it == '/' || it == '\\' } -> "名称不能包含 / 或 \\"
    raw.any { Character.isISOControl(it) } -> "名称不能包含控制字符"
    raw.toByteArray(Charsets.UTF_8).size > RESOURCE_SEGMENT_MAX_BYTES ->
        "名称过长（UTF-8 最多 $RESOURCE_SEGMENT_MAX_BYTES 字节）"
    else -> null
}

// ---------------- Windows 文件名清洗 ----------------

private val WINDOWS_ILLEGAL = setOf('<', '>', ':', '"', '/', '\\', '|', '?', '*')
private val WINDOWS_RESERVED = buildSet {
    addAll(listOf("CON", "PRN", "AUX", "NUL"))
    for (i in 1..9) {
        add("COM$i")
        add("LPT$i")
    }
}

/** 清洗结果：[name] 为 null 表示无法得到合法文件名，[reason] 给出中文原因。 */
data class SanitizedFileName(
    val name: String?,
    val changed: Boolean,
    val reason: String? = null
)

/** 是否是 Windows 保留设备名（大小写不敏感；带扩展名也算，例如 CON.mp3）。 */
fun isWindowsReservedName(name: String): Boolean {
    val base = name.substringBefore('.').trim().uppercase(Locale.US)
    return base in WINDOWS_RESERVED
}

/**
 * 把手机上的文件名映射成 Windows 可用文件名：
 * 非法字符/控制字符换成 `_`，去掉尾随的点和空格，保留扩展名，保留名加前缀 `_`。
 * 不静默截断超长名称：超过 160 UTF-8 字节时拒绝并提示（手机端本身也是这个上限）。
 */
fun sanitizeWindowsFileName(raw: String): SanitizedFileName {
    val original = raw
    var name = raw.trimEnd { it == ' ' || it == '.' }
    if (name.isEmpty()) return SanitizedFileName(null, false, "文件名为空")

    var keptChars = 0
    val cleaned = buildString {
        for (ch in name) {
            when {
                ch in WINDOWS_ILLEGAL || Character.isISOControl(ch) -> append('_')
                else -> {
                    append(ch)
                    keptChars++
                }
            }
        }
    }.trimEnd { it == ' ' || it == '.' }

    if (cleaned.isEmpty() || keptChars == 0) {
        return SanitizedFileName(null, true, "文件名全是非法字符")
    }
    if (cleaned == "." || cleaned == "..") return SanitizedFileName(null, true, "文件名不能是 . 或 ..")

    name = cleaned
    var changed = name != original

    // 保留名对「基名」生效：CON、CON.mp3、com1.txt 都不行。
    if (isWindowsReservedName(name)) {
        name = "_$name"
        changed = true
    }

    if (name.toByteArray(Charsets.UTF_8).size > RESOURCE_SEGMENT_MAX_BYTES) {
        return SanitizedFileName(
            null,
            changed,
            "名称过长（UTF-8 最多 $RESOURCE_SEGMENT_MAX_BYTES 字节）"
        )
    }
    return SanitizedFileName(name, changed, null)
}

/** 用扩展名归类远程文件/封面；返回小写扩展名。 */
fun fileExtensionOf(name: String): String {
    val dot = name.lastIndexOf('.')
    return if (dot <= 0 || dot == name.lastIndex) "" else name.substring(dot + 1).lowercase(Locale.US)
}

/** PC 本地能不能试听这个文件（opus/m4a/aac 等可能下载成功但放不了）。 */
fun pcCanPreview(fileName: String): Boolean = fileExtensionOf(fileName) in PC_PLAYABLE_AUDIO_EXTS

// ---------------- manifest 校验 ----------------

/** 手机端 manifest 的有效上限；UI 从 [app.quipo.sync.lan.WhiteNoiseManifest] 映射过来。 */
data class ResourceLimits(
    val audioExtensions: Set<String>,
    val coverExtensions: Set<String>,
    val maxAudioBytes: Long,
    val maxCoverBytes: Long
)

private fun validateCandidate(
    file: File,
    kind: String,
    extensions: Set<String>,
    maxBytes: Long
): String? {
    if (!file.isFile) return "文件不存在：${file.name}"
    val ext = fileExtensionOf(file.name)
    if (ext.isEmpty()) return "「${file.name}」没有扩展名，跳过"
    if (ext !in extensions) {
        return "「${file.name}」格式 .$ext 手机端不支持（支持：${extensions.sorted().joinToString("/")}）"
    }
    val size = file.length()
    if (size <= 0L) return "「${file.name}」是空文件，跳过"
    if (maxBytes > 0 && size > maxBytes) {
        return "「${file.name}」${formatBytes(size)} 超过手机端单${kind}上限 ${formatBytes(maxBytes)}"
    }
    return null
}

/** 上传前按 manifest 预检音频；返回错误文案，合法为 null。 */
fun validateAudioCandidate(file: File, limits: ResourceLimits): String? =
    validateCandidate(file, "文件", limits.audioExtensions, limits.maxAudioBytes)

/** 上传前按 manifest 预检封面；返回错误文案，合法为 null。 */
fun validateCoverCandidate(file: File, limits: ResourceLimits): String? =
    validateCandidate(file, "封面", limits.coverExtensions, limits.maxCoverBytes)

/**
 * 封面 PUT 的路径段是 `{scene}.{ext}`；ToA 规定单段 UTF-8 ≤160 字节。
 * 返回错误文案，合法为 null。
 */
fun validateCoverPutName(scene: String, extension: String): String? {
    val ext = extension.trim().trimStart('.').lowercase(Locale.US)
    if (ext.isEmpty()) return "封面扩展名不能为空"
    val segment = "$scene.$ext"
    if (segment.toByteArray(Charsets.UTF_8).size > RESOURCE_SEGMENT_MAX_BYTES) {
        return "场景名 + 封面扩展名过长（UTF-8 最多 $RESOURCE_SEGMENT_MAX_BYTES 字节），请缩短场景名"
    }
    return null
}

// ---------------- 上传计划 ----------------

enum class UploadAction { NEW, OVERWRITE, SKIP }

data class ExistingRemoteTrack(val size: Long, val sha256: String)

/**
 * 绑定了目标手机的待确认状态：切换手机后旧计划必须作废，
 * 执行前再用 [accepts] 核对一次，避免把 A 的删除计划发到 B。
 */
data class PeerBound<T>(val peerId: String, val value: T) {
    fun accepts(currentPeerId: String?): Boolean = currentPeerId != null && currentPeerId == peerId
}

/** 弹窗里所有「等待用户确认」的状态；切手机时一次性清空。 */
data class PeerScopedPending<U, D, C>(
    val peerId: String? = null,
    val uploads: U? = null,
    val downloads: D? = null,
    val confirm: C? = null,
    val overwrite: Boolean = false
) {
    /** 选择新手机：同一台保持不变，换了就清空全部待确认状态。 */
    fun onPeerSelected(selected: String?): PeerScopedPending<U, D, C> =
        if (selected == peerId) this else PeerScopedPending(peerId = selected)
}

/** 同名音轨：不存在 → 新建；同 SHA → 跳过；不同 SHA → 需要确认覆盖。 */
fun planTrackUpload(localSha256: String, existing: ExistingRemoteTrack?): UploadAction = when {
    existing == null -> UploadAction.NEW
    existing.sha256.equals(localSha256, ignoreCase = true) -> UploadAction.SKIP
    else -> UploadAction.OVERWRITE
}

/** 封面：没有本地封面 → 新建；同 SHA → 跳过；不同 SHA → 需要确认覆盖。 */
fun planCoverUpload(localSha256: String, existingLocalSha256: String?): UploadAction = when {
    existingLocalSha256.isNullOrBlank() -> UploadAction.NEW
    existingLocalSha256.equals(localSha256, ignoreCase = true) -> UploadAction.SKIP
    else -> UploadAction.OVERWRITE
}

// ---------------- 新建场景向导 ----------------

/** 场景名校验结果：错误、是否追加到已有场景、Windows 落盘提示。 */
data class NewSceneNameCheck(
    val name: String,
    val error: String?,
    val appendsToExisting: Boolean,
    val windowsHint: String?
)

/**
 * 校验「新建场景」的名字：手机端路径段规则（非空、非 . / ..、不含 / \ 控制字符、≤160 字节），
 * 并提示是否会追加到已有场景、保存到 Windows 时是否会被清洗。
 */
fun checkNewSceneName(raw: String, existingSceneNames: Set<String>): NewSceneNameCheck {
    val name = raw.trim()
    val error = if (name.isEmpty()) "请输入场景名" else validateResourceSegment(name)
    val sanitized = if (error == null) sanitizeWindowsFileName(name) else null
    return NewSceneNameCheck(
        name = name,
        error = error,
        appendsToExisting = error == null && name in existingSceneNames,
        windowsHint = sanitized
            ?.takeIf { it.changed && it.name != null }
            ?.let { "保存到电脑时，该名称会被 Windows 清洗为「${it.name}」" }
    )
}

/** 新建场景向导的汇总结果；[problems] 是给用户的提示，不阻止合法部分提交。 */
data class NewSceneCandidates(
    val name: String,
    val nameError: String?,
    val appendsToExisting: Boolean,
    val cover: File?,
    val songs: List<File>,
    val problems: List<String>,
    val totalBytes: Long
) {
    /** 名字合法且至少一首歌才允许提交。 */
    val canSubmit: Boolean get() = nameError == null && songs.isNotEmpty()
}

/**
 * 构造「新建场景」的上传候选：
 * - 封面和歌曲显式分开，不按扩展名猜；
 * - 封面/歌曲逐个按 manifest 校验，不合法的不进入待上传，只记入 [NewSceneCandidates.problems]；
 * - 歌曲去重（按绝对路径），至少 1 首。
 */
fun buildNewSceneCandidates(
    rawName: String,
    cover: File?,
    songs: List<File>,
    limits: ResourceLimits,
    existingSceneNames: Set<String>
): NewSceneCandidates {
    val check = checkNewSceneName(rawName, existingSceneNames)
    val problems = mutableListOf<String>()
    if (check.error != null) problems += check.error

    val validCover = cover?.let { file ->
        val error = validateCoverCandidate(file, limits)
            ?: validateCoverPutName(check.name, fileExtensionOf(file.name))
        if (error != null) {
            problems += error
            null
        } else {
            file
        }
    }

    val seenPaths = mutableSetOf<String>()
    val seenNames = mutableSetOf<String>()
    val validSongs = songs.filter { file ->
        if (!seenPaths.add(file.absolutePath)) return@filter false
        val nameKey = file.name.lowercase(Locale.US)
        if (nameKey in seenNames) {
            problems += "「${file.name}」在待上传列表里重名（不同目录同名），请移除或重命名后再上传"
            return@filter false
        }
        val error = validateAudioCandidate(file, limits)
        if (error != null) {
            problems += error
            false
        } else {
            seenNames += nameKey
            true
        }
    }
    if (validSongs.isEmpty()) problems += "至少选择 1 首歌曲"

    return NewSceneCandidates(
        name = check.name,
        nameError = check.error,
        appendsToExisting = check.appendsToExisting,
        cover = validCover,
        songs = validSongs,
        problems = problems,
        totalBytes = validSongs.sumOf { it.length() }
    )
}

// ---------------- 错误码文案 ----------------

/** 把核心客户端的 errorCode/httpStatus/message 翻成可操作的中文提示。 */
fun resourceErrorText(errorCode: String?, httpStatus: Int?, message: String?): String {
    val code = errorCode?.lowercase(Locale.US)
    if (code == "bad_auth") {
        return buildString {
            append(message?.takeIf { it.isNotBlank() } ?: "配对认证失败")
            append("；也可能是电脑/手机时间不准（相差超过 5 分钟）：请先校准时间，仍失败再重新配对")
        }
    }
    val known = when (code) {
        "unpaired" -> "手机未与本机配对：请到「同步 → 配对设备」重新配对"
        "conflict" -> "手机上已有同名但内容不同的文件：确认覆盖后再试"
        "too_large" -> "文件超过手机端大小上限（以手机清单为准）"
        "unsupported_media" -> "手机不支持这种文件格式"
        "no_space" -> "手机存储空间不足：清理后重试"
        "busy" -> "手机正在忙（播放或其它传输中）：稍后手动重试"
        "migration_pending" -> "手机正在迁移旧素材：稍后重试"
        "not_found" -> "手机上已不存在（可能已被删除）"
        "bad_hash" -> "传输校验失败：请重试"
        "missing_sha" -> message?.takeIf { it.isNotBlank() }
            ?.let { "保存被拒绝：$it（手机未提供 SHA-256 校验头）" }
            ?: "手机返回的文件缺少 SHA-256 校验头，已拒绝保存：请重试"
        "bad_request" -> "请求不合法：检查场景名/文件名"
        "unreachable" -> "连不上手机：确认手机和电脑在同一局域网，且手机端同步服务已开启"
        "peer_changed" -> "这个地址现在是另一台设备：请重新配对"
        null -> null
        else -> null
    }
    if (known != null) return known
    return when (httpStatus) {
        401 -> "手机未与本机配对或认证失败：请重新配对"
        404 -> "手机上已不存在（可能已被删除）"
        409 -> "手机上已有同名文件：确认覆盖后再试"
        413 -> "文件超过手机端大小上限"
        415 -> "手机不支持这种文件格式"
        503 -> "手机暂时不可用（忙或正在迁移）：稍后重试"
        507 -> "手机存储空间不足：清理后重试"
        else -> message?.takeIf { it.isNotBlank() }
            ?: if (httpStatus != null) "操作失败（HTTP $httpStatus）" else "连接失败：检查手机与电脑是否在同一局域网，且手机端同步服务已开启"
    }
}

// ---------------- 下载落点与计划 ----------------

/** 下载落点：场景目录 + 清洗后的文件名。 */
data class LocalTarget(
    val sceneDir: File,
    val file: File,
    val sceneName: String,
    val fileName: String,
    /** 场景名或文件名被清洗过（与手机上的名字不同）。 */
    val changed: Boolean
)

sealed interface TargetMapping {
    data class Ok(val target: LocalTarget) : TargetMapping
    data class Rejected(val reason: String) : TargetMapping
}

/** 把手机上的「场景/文件名」映射到 PC 本地白噪音库，处理 Windows 非法名。 */
fun mapLocalTarget(root: File, scene: String, remoteFileName: String): TargetMapping {
    val sceneSan = sanitizeWindowsFileName(scene)
    if (sceneSan.name == null) {
        return TargetMapping.Rejected("场景名无法保存到本机：${sceneSan.reason ?: "不合法"}")
    }
    val fileSan = sanitizeWindowsFileName(remoteFileName)
    if (fileSan.name == null) {
        return TargetMapping.Rejected("「$remoteFileName」无法保存到本机：${fileSan.reason ?: "不合法"}")
    }
    val sceneDir = File(root, sceneSan.name)
    return TargetMapping.Ok(
        LocalTarget(
            sceneDir = sceneDir,
            file = File(sceneDir, fileSan.name),
            sceneName = sceneSan.name,
            fileName = fileSan.name,
            changed = sceneSan.changed || fileSan.changed
        )
    )
}

/** 本地已有文件的摘要（[sha256] 读失败时为 null）。 */
data class LocalExisting(val size: Long, val sha256: String?)

enum class DownloadAction {
    /** 本地没有，直接下载。 */
    NEW,

    /** 本地已有同 SHA 文件，跳过。 */
    SAME,

    /** 本地有同名文件但内容不同（或无法确认），要先问用户。 */
    CONFLICT,

    /** 场景名/文件名无法映射到本地，跳过并提示。 */
    INVALID
}

fun planDownload(remoteSha256: String?, remoteSize: Long, existing: LocalExisting?): DownloadAction = when {
    existing == null -> DownloadAction.NEW
    remoteSha256 != null && existing.sha256 != null &&
        existing.sha256.equals(remoteSha256, ignoreCase = true) -> DownloadAction.SAME
    else -> DownloadAction.CONFLICT
}

/** 在目录里按大小写不敏感查找同名文件（Windows 文件系统本身不区分大小写）。 */
fun findExistingIgnoreCase(dir: File, name: String): File? {
    if (!dir.isDirectory) return null
    return dir.listFiles()?.firstOrNull { it.isFile && it.name.equals(name, ignoreCase = true) }
}

/** 封面统一落成 `cover.<ext>`，避免把 JPEG 字节写进旧的 cover.png。 */
fun coverTargetFile(sceneDir: File, extension: String): File =
    File(sceneDir, "cover.${extension.trim().trimStart('.').lowercase(Locale.US)}")

/** 新封面落盘后清掉同目录其它本地封面（保留 [keep]）；返回实际删除的文件。 */
fun removeOtherCoverFiles(sceneDir: File, keep: File): List<File> {
    val removed = mutableListOf<File>()
    sceneDir.listFiles()?.forEach { file ->
        if (file.isFile && file != keep &&
            fileExtensionOf(file.name) in COVER_EXTENSIONS && file.delete()
        ) {
            removed += file
        }
    }
    return removed
}

// ---------------- 封面类型探测 ----------------

/** 根据文件头判断图片扩展名（下载封面时手机只返回字节，没有文件名）。 */
fun detectImageExtension(head: ByteArray): String? {
    fun at(i: Int): Int = head.getOrNull(i)?.toInt()?.and(0xFF) ?: -1
    return when {
        at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF -> "jpg"
        at(0) == 0x89 && at(1) == 0x50 && at(2) == 0x4E && at(3) == 0x47 -> "png"
        at(0) == 'R'.code && at(1) == 'I'.code && at(2) == 'F'.code && at(3) == 'F'.code &&
            at(8) == 'W'.code && at(9) == 'E'.code && at(10) == 'B'.code && at(11) == 'P'.code -> "webp"
        else -> null
    }
}

// ---------------- 进度与汇总 ----------------

data class BatchCounters(
    val ok: Int = 0,
    val skipped: Int = 0,
    val failed: Int = 0
) {
    val done: Int get() = ok + skipped + failed
}

fun BatchCounters.plusOk(): BatchCounters = copy(ok = ok + 1)
fun BatchCounters.plusSkipped(n: Int = 1): BatchCounters = copy(skipped = skipped + n)
fun BatchCounters.plusFailed(): BatchCounters = copy(failed = failed + 1)

fun summarizeCounters(counters: BatchCounters): String = buildString {
    append("成功 ${counters.ok}")
    if (counters.skipped > 0) append(" · 跳过 ${counters.skipped}")
    if (counters.failed > 0) append(" · 失败 ${counters.failed}")
}

data class FileProgress(val doneBytes: Long, val totalBytes: Long) {
    val fraction: Float
        get() = if (totalBytes <= 0L) 0f else (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
}

data class BatchProgress(
    val index: Int,
    val total: Int,
    val label: String,
    val file: FileProgress
) {
    val overallFraction: Float
        get() = if (total <= 0) 0f else ((index + file.fraction) / total).coerceIn(0f, 1f)
}

fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val units = listOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = -1
    while (value >= 1024.0 && unit < units.lastIndex) {
        value /= 1024.0
        unit++
    }
    val pattern = if (value >= 100.0) "%.0f %s" else "%.1f %s"
    return String.format(Locale.US, pattern, value, units[unit.coerceAtLeast(0)])
}

// ---------------- 文件 IO 小工具 ----------------

fun sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(256 * 1024)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

fun localExistingOf(file: File): LocalExisting? {
    if (!file.isFile) return null
    return LocalExisting(file.length(), runCatching { sha256Of(file) }.getOrNull())
}

/**
 * 把临时文件原子放到目标位置。`overwrite=false` 时目标已存在会失败（不静默覆盖用户文件）。
 * 返回错误文案，成功为 null。
 */
fun placeDownloadedFile(temp: File, target: File, overwrite: Boolean): String? = runCatching {
    target.parentFile?.mkdirs()
    // ATOMIC_MOVE 在目标已存在时的行为与平台相关（Windows 上可能直接替换），
    // 所以「不覆盖」必须先显式检查，绝不能依赖 move 的默认语义。
    if (!overwrite && target.exists()) {
        return "目标文件已存在：${target.name}"
    }
    val options = if (overwrite) {
        arrayOf(StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } else {
        arrayOf(StandardCopyOption.ATOMIC_MOVE)
    }
    runCatching { Files.move(temp.toPath(), target.toPath(), *options) }
        .recoverCatching {
            // 跨卷/文件系统不支持 ATOMIC_MOVE 时退化为普通移动；仍保留「不覆盖」语义。
            if (overwrite) {
                Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(temp.toPath(), target.toPath())
            }
        }.getOrThrow()
    null
}.getOrElse { "写入本地文件失败：${it.message ?: it.javaClass.simpleName}" }

/** 读文件头若干字节，用于封面类型探测。 */
fun readHead(file: File, count: Int = 16): ByteArray = runCatching {
    file.inputStream().use { input ->
        val buf = ByteArray(count)
        val read = input.read(buf)
        if (read <= 0) ByteArray(0) else buf.copyOf(read)
    }
}.getOrDefault(ByteArray(0))
