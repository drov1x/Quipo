package app.quipo.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.awt.Desktop
import java.awt.Frame
import java.awt.Window
import java.io.File
import java.util.Locale
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import javax.swing.filechooser.FileNameExtensionFilter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「白噪音库」弹窗：管理电脑上的白噪音场景（新建/编辑/删除），并把场景发送到手机。
 *
 * 纯逻辑与文件 IO 在 [WhiteNoiseLibrary]；本文件只做界面与磁盘操作调度：
 * 所有阻塞 IO 都放在 [Dispatchers.IO]，UI 只持有不可变快照。
 */
@Composable
fun WhiteNoiseLibraryDialog(
    dataDir: File,
    onClose: () -> Unit,
    onNoiseChanged: () -> Unit,
    onSendToPhone: (List<String>) -> Unit,
    onOpenPhone: () -> Unit = {},
    onBusyChange: (Boolean) -> Unit = {},
    initialNewScene: Boolean = false
) {
    val scope = rememberCoroutineScope()
    val root = remember(dataDir) { File(dataDir, "whitenoise") }
    val primary = MaterialTheme.colorScheme.primary
    val errorColor = MaterialTheme.colorScheme.error

    var scenes by remember { mutableStateOf<List<LibraryScene>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var messageError by remember { mutableStateOf(false) }
    var deleteConfirm by remember { mutableStateOf<LibraryScene?>(null) }

    // 编辑器草稿（同弹窗切页，不叠第二个弹窗）
    var editorOpen by remember { mutableStateOf(false) }
    var editingOriginal by remember { mutableStateOf<String?>(null) }
    var name by remember { mutableStateOf("") }
    var nameTouched by remember { mutableStateOf(false) }
    var coverExisting by remember { mutableStateOf<File?>(null) }
    var coverPicked by remember { mutableStateOf<File?>(null) }
    var coverRemoved by remember { mutableStateOf(false) }
    var tracks by remember { mutableStateOf<List<DraftTrack>>(emptyList()) }
    var problems by remember { mutableStateOf<List<String>>(emptyList()) }
    var coverPathOpen by remember { mutableStateOf(false) }
    var coverPath by remember { mutableStateOf("") }
    var audioPathOpen by remember { mutableStateOf(false) }
    var audioPath by remember { mutableStateOf("") }

    LaunchedEffect(busy) { onBusyChange(busy) }
    DisposableEffect(Unit) {
        onDispose { onBusyChange(false) }
    }

    fun refresh(block: (List<LibraryScene>) -> Unit = {}) {
        scope.launch {
            val list = withContext(Dispatchers.IO) { loadPcLibraryScenes(root) }
            scenes = list
            loading = false
            block(list)
        }
    }

    // 首次打开：扫目录
    LaunchedEffect(root) { refresh() }

    fun requestClose() {
        if (busy) {
            message = "正在处理，请稍候"
            messageError = false
            return
        }
        onClose()
    }

    fun openEditor(scene: LibraryScene?) {
        if (busy) return
        editingOriginal = scene?.name
        name = scene?.name ?: ""
        nameTouched = false
        coverExisting = scene?.cover
        coverPicked = null
        coverRemoved = false
        tracks = scene?.tracks?.map { DraftTrack(it, existing = true, size = it.length()) } ?: emptyList()
        problems = emptyList()
        coverPathOpen = false
        coverPath = ""
        audioPathOpen = false
        audioPath = ""
        message = ""
        messageError = false
        editorOpen = true
    }

    fun showMessage(text: String, isError: Boolean) {
        message = text
        messageError = isError
    }

    fun addTracks(files: List<File>) {
        if (busy || files.isEmpty()) return
        val errors = mutableListOf<String>()
        val next = tracks.toMutableList()
        files.forEach { file ->
            val error = validatePcAudio(file)
            if (error != null) {
                errors += error
                return@forEach
            }
            if (next.any { it.file.name.equals(file.name, ignoreCase = true) }) {
                errors += "同名音频已存在：${file.name}"
                return@forEach
            }
            next += DraftTrack(file, existing = false, size = file.length())
        }
        tracks = next
        problems = errors
        if (errors.isNotEmpty()) showMessage(errors.first(), true) else if (messageError) showMessage("", false)
    }

    fun pickCover() {
        if (busy) return
        // 注意：JFileChooser 是模态 AWT 对话框，必须在点击回调里直接弹出，
        // 不能先 scope.launch 再在 Compose 协程里阻塞 EDT（嵌套事件循环会把
        // FlushCoroutineDispatcher 的 continuation 弄坏，触发 CoroutinesInternalError）。
        val picked = runCatching { chooseCoverFile(LIBRARY_COVER_EXTS) }
        picked.onFailure { showMessage("打开文件选择器失败：${it.message ?: it.javaClass.simpleName}", true) }
        picked.onSuccess { file ->
            if (file != null) {
                val error = validatePcCover(file)
                if (error != null) {
                    problems = listOf(error)
                    showMessage(error, true)
                } else {
                    coverPicked = file
                    coverRemoved = false
                    problems = emptyList()
                    if (messageError) showMessage("", false)
                }
            }
        }
    }

    fun pickAudio() {
        if (busy) return
        // 同上：先直接弹出系统文件框，返回后再用协程做校验/入草稿。
        val picked = runCatching { chooseAudioFiles(LIBRARY_AUDIO_EXTS) }
        picked.onFailure { showMessage("打开文件选择器失败：${it.message ?: it.javaClass.simpleName}", true) }
        picked.onSuccess { addTracks(it) }
    }

    fun useCoverPath() {
        if (busy) return
        val file = File(coverPath.trim())
        val error = validatePcCover(file)
        if (error != null) {
            showMessage(error, true)
        } else {
            coverPicked = file
            coverRemoved = false
            coverPathOpen = false
            coverPath = ""
            problems = emptyList()
            if (messageError) showMessage("", false)
        }
    }

    fun useAudioPath() {
        if (busy) return
        val file = File(audioPath.trim())
        if (audioPath.isBlank()) return
        addTracks(listOf(file))
        audioPathOpen = false
        audioPath = ""
    }

    fun save() {
        if (busy) return
        nameTouched = true
        val found = mutableListOf<String>()
        checkPcSceneName(name, scenes.map { it.name }, editingOriginal)?.let { found += it }
        if (tracks.isEmpty()) found += "至少添加 1 首音频"
        coverPicked?.let { file -> validatePcCover(file)?.let { found += it } }
        if (found.isNotEmpty()) {
            problems = found
            return
        }
        val action = when {
            coverPicked != null -> CoverAction.REPLACE
            coverRemoved -> CoverAction.REMOVE
            else -> CoverAction.KEEP
        }
        val keep = tracks.filter { it.existing }.map { it.file }
        val add = tracks.filter { !it.existing }.map { it.file }
        val original = editingOriginal
        val sceneName = name
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                savePcScene(
                    root = root,
                    name = sceneName,
                    originalName = original,
                    coverSource = coverPicked,
                    coverAction = action,
                    keepTracks = keep,
                    addTracks = add
                )
            }
            busy = false
            if (result.ok) {
                scenes = withContext(Dispatchers.IO) { loadPcLibraryScenes(root) }
                onNoiseChanged()
                editorOpen = false
                showMessage(result.message, false)
            } else {
                problems = listOf(result.message)
                showMessage(result.message, true)
            }
        }
    }

    fun deleteScene(scene: LibraryScene) {
        if (busy) return
        busy = true
        scope.launch {
            val error = withContext(Dispatchers.IO) { deletePcScene(root, scene.name) }
            scenes = withContext(Dispatchers.IO) { loadPcLibraryScenes(root) }
            busy = false
            deleteConfirm = null
            if (error == null) {
                showMessage("已删除场景「${scene.name}」", false)
                onNoiseChanged()
            } else {
                showMessage(error, true)
            }
        }
    }

    fun openFolder() {
        scope.launch {
            val error = withContext(Dispatchers.IO) { openLibraryFolder(root) }
            if (error != null) showMessage(error, true)
        }
    }

    LaunchedEffect(initialNewScene) {
        if (initialNewScene && !editorOpen) openEditor(null)
    }

    val nameError = if (nameTouched && editorOpen) {
        checkPcSceneName(name, scenes.map { it.name }, editingOriginal)
    } else {
        null
    }
    val previewCover = coverPicked ?: if (!coverRemoved) coverExisting else null
    val firstFocus = remember { FocusRequester() }
    val lastFocus = remember { FocusRequester() }

    DialogScrim(
        onClose = { requestClose() },
        firstFocus = firstFocus,
        lastFocus = lastFocus
    ) {
        Box(
            Modifier.widthIn(max = 900.dp).fillMaxWidth(0.94f).fillMaxHeight(0.9f)
        ) {
            Column(
                Modifier.fillMaxSize()
                    .clip(RoundedCornerShape(24.dp))
                    .background(Ink.surface)
                    .border(1.dp, Ink.outline, RoundedCornerShape(24.dp))
                    .padding(start = 24.dp, end = 16.dp, top = 18.dp, bottom = 16.dp)
            ) {
                if (editorOpen) {
                    // ---------------- 编辑器 ----------------
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        MiniButton(
                            "‹ 返回",
                            enabled = !busy,
                            modifier = Modifier.focusRequester(firstFocus)
                        ) { editorOpen = false }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            if (editingOriginal == null) "新建场景" else "编辑场景",
                            style = AppType.title,
                            color = Ink.ink
                        )
                        Spacer(Modifier.weight(1f))
                        CloseButton(onClick = { requestClose() })
                    }
                    Spacer(Modifier.height(14.dp))

                    Column(
                        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                    ) {
                        Text("场景名", style = AppType.label, color = Ink.faint)
                        Spacer(Modifier.height(6.dp))
                        AppTextField(
                            value = name,
                            onValueChange = {
                                name = it
                                nameTouched = true
                                if (problems.isNotEmpty()) problems = emptyList()
                            },
                            placeholder = "例如：雨 / 深夜咖啡馆",
                            modifier = Modifier.fillMaxWidth(),
                            onEnter = { save() }
                        )
                        if (nameError != null) {
                            Spacer(Modifier.height(4.dp))
                            Text(nameError, style = AppType.micro, color = errorColor)
                        }
                        Spacer(Modifier.height(18.dp))

                        Text("封面（可选）", style = AppType.section, color = Ink.ink)
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            CoverThumb(previewCover, width = 160.dp, height = 100.dp, corner = 12.dp)
                            Spacer(Modifier.width(14.dp))
                            Column {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    ResourceButton(
                                        if (previewCover != null) "更换图片…" else "选择图片…",
                                        primary = false,
                                        enabled = !busy
                                    ) { pickCover() }
                                    if (previewCover != null) {
                                        MiniButton("移除封面", enabled = !busy, danger = true) {
                                            coverPicked = null
                                            coverRemoved = true
                                        }
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Text("支持 jpg / png / webp", style = AppType.micro, color = Ink.faint)
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "粘贴路径…",
                                    style = AppType.micro,
                                    color = primary,
                                    modifier = Modifier.clickable { coverPathOpen = !coverPathOpen }
                                )
                            }
                        }
                        if (coverPathOpen) {
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                AppTextField(
                                    value = coverPath,
                                    onValueChange = { coverPath = it },
                                    placeholder = "C:\\图片\\cover.jpg",
                                    modifier = Modifier.weight(1f),
                                    height = 36.dp,
                                    onEnter = { useCoverPath() }
                                )
                                Spacer(Modifier.width(8.dp))
                                MiniButton("使用", enabled = !busy) { useCoverPath() }
                                Spacer(Modifier.width(6.dp))
                                MiniButton("取消") {
                                    coverPathOpen = false
                                    coverPath = ""
                                }
                            }
                        }
                        Spacer(Modifier.height(20.dp))

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("音频（至少 1 首）", style = AppType.section, color = Ink.ink)
                            Spacer(Modifier.weight(1f))
                            Text(
                                "粘贴路径…",
                                style = AppType.micro,
                                color = primary,
                                modifier = Modifier.clickable { audioPathOpen = !audioPathOpen }
                            )
                            Spacer(Modifier.width(10.dp))
                            ResourceButton("添加音频…", primary = false, enabled = !busy) { pickAudio() }
                        }
                        if (audioPathOpen) {
                            Spacer(Modifier.height(8.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                AppTextField(
                                    value = audioPath,
                                    onValueChange = { audioPath = it },
                                    placeholder = "C:\\音乐\\rain.mp3",
                                    modifier = Modifier.weight(1f),
                                    height = 36.dp,
                                    onEnter = { useAudioPath() }
                                )
                                Spacer(Modifier.width(8.dp))
                                MiniButton("添加", enabled = !busy) { useAudioPath() }
                                Spacer(Modifier.width(6.dp))
                                MiniButton("取消") {
                                    audioPathOpen = false
                                    audioPath = ""
                                }
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        if (tracks.isEmpty()) {
                            Text("还没有音频，至少添加 1 首。", style = AppType.meta, color = Ink.faint)
                            Spacer(Modifier.height(6.dp))
                        }
                        tracks.forEachIndexed { index, track ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                    .background(Ink.surfaceHigh)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    track.file.name,
                                    style = AppType.meta,
                                    color = Ink.ink,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(Modifier.width(10.dp))
                                Text(formatBytes(track.size), style = AppType.micro, color = Ink.faint)
                                Spacer(Modifier.width(10.dp))
                                MiniButton("移除", enabled = !busy, danger = true) {
                                    tracks = tracks.filterIndexed { i, _ -> i != index }
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "支持 mp3 / wav / ogg / flac / m4a / aac",
                            style = AppType.micro,
                            color = Ink.faint
                        )

                        if (problems.isNotEmpty()) {
                            Spacer(Modifier.height(14.dp))
                            Column(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                                    .background(errorColor.copy(alpha = 0.10f))
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                problems.forEach { problem ->
                                    Text(problem, style = AppType.micro, color = errorColor)
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            message,
                            style = AppType.micro,
                            color = if (messageError) errorColor else Ink.muted,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        MiniButton("取消", enabled = !busy) { editorOpen = false }
                        Spacer(Modifier.width(8.dp))
                        ResourceButton(
                            if (busy) "保存中…" else "保存",
                            primary = true,
                            enabled = !busy,
                            modifier = Modifier.focusRequester(lastFocus)
                        ) { save() }
                    }
                } else {
                    // ---------------- 列表 ----------------
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("白噪音库", style = AppType.title, color = Ink.ink)
                            Spacer(Modifier.height(3.dp))
                            Text(
                                "电脑上的白噪音场景。新建或修改后，可以发送到手机。",
                                style = AppType.micro,
                                color = Ink.faint
                            )
                        }
                        CloseButton(
                            onClick = { requestClose() },
                            modifier = Modifier.focusRequester(firstFocus)
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "电脑 · ${scenes.size} 个场景 · 共 ${scenes.sumOf { it.tracks.size }} 首音频",
                            style = AppType.micro,
                            color = Ink.faint,
                            modifier = Modifier.weight(1f)
                        )
                        MiniButton("打开文件夹", enabled = !busy) { openFolder() }
                        if (scenes.isNotEmpty()) {
                            Spacer(Modifier.width(8.dp))
                            ResourceButton("新建场景", primary = true, enabled = !busy) {
                                openEditor(null)
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))

                    when {
                        loading -> Box(
                            Modifier.weight(1f).fillMaxWidth(),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("正在读取电脑上的白噪音…", style = AppType.meta, color = Ink.faint)
                        }

                        scenes.isEmpty() -> EmptyLibrary(
                            modifier = Modifier.weight(1f),
                            enabled = !busy,
                            onCreate = { openEditor(null) },
                            onImport = { if (!busy) onOpenPhone() }
                        )

                        else -> LazyColumn(
                            Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(scenes, key = { it.id }) { scene ->
                                LibrarySceneRow(
                                    scene = scene,
                                    enabled = !busy,
                                    onSend = { onSendToPhone(listOf(scene.name)) },
                                    onEdit = { openEditor(scene) },
                                    onDelete = { deleteConfirm = scene }
                                )
                            }
                            item { Spacer(Modifier.height(4.dp)) }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            message,
                            style = AppType.micro,
                            color = if (messageError) errorColor else Ink.muted,
                            modifier = Modifier.weight(1f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        ResourceButton(
                            "关闭",
                            primary = false,
                            modifier = Modifier.focusRequester(lastFocus)
                        ) { requestClose() }
                    }
                }
            }

            // 底部 overlay 与根 Box 同层，避免点击命中到后面的列表。
            deleteConfirm?.let { scene ->
                Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(16.dp)) {
                    ConfirmCard(
                        title = "删除场景「${scene.name}」？",
                        body = buildString {
                            append("将从电脑删除该场景的 ${scene.tracks.size} 首音频、封面（如有）")
                            if (scene.otherFiles.isNotEmpty()) {
                                append("及其它 ${scene.otherFiles.size} 个文件")
                            }
                            append("，不可撤销。若正在播放会先停止。")
                        },
                        confirmText = "删除",
                        enabled = !busy,
                        onConfirm = { deleteScene(scene) },
                        onCancel = { deleteConfirm = null }
                    )
                }
            }
        }
    }
}

// ---------------- 列表小部件 ----------------

private data class DraftTrack(val file: File, val existing: Boolean, val size: Long)

@Composable
private fun CloseButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier.size(30.dp).clip(RoundedCornerShape(9.dp)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Glyph(GlyphIcon.CLOSE, Ink.muted, size = 14.dp)
    }
}

@Composable
private fun EmptyLibrary(
    modifier: Modifier = Modifier,
    enabled: Boolean,
    onCreate: () -> Unit,
    onImport: () -> Unit
) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
            .border(1.dp, Ink.outline, RoundedCornerShape(18.dp))
            .padding(20.dp)
    ) {
        Text("还没有白噪音场景", style = AppType.section, color = Ink.ink)
        Spacer(Modifier.height(6.dp))
        Text(
            "新建一个场景，选择封面和音频；它会出现在番茄钟的白噪音栏，也可以发送到手机。",
            style = AppType.meta,
            color = Ink.muted
        )
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ResourceButton("新建场景", primary = true, enabled = enabled, onClick = onCreate)
            ResourceButton("从手机导入", primary = false, enabled = enabled, onClick = onImport)
        }
    }
}

@Composable
private fun LibrarySceneRow(
    scene: LibraryScene,
    enabled: Boolean,
    onSend: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CoverThumb(scene.cover, width = 88.dp, height = 66.dp, corner = 12.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                scene.name,
                style = AppType.body,
                color = Ink.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(3.dp))
            Text(
                "${scene.tracks.size} 首音频 · ${formatBytes(scene.totalBytes)}",
                style = AppType.micro,
                color = Ink.faint,
                maxLines = 1
            )
        }
        Spacer(Modifier.width(12.dp))
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            ResourceButton("发送到手机", primary = true, enabled = enabled, onClick = onSend)
            MiniButton("编辑", enabled = enabled, onClick = onEdit)
            MiniButton("删除", enabled = enabled, danger = true, onClick = onDelete)
        }
    }
}

// ---------------- 封面预览 ----------------

private val coverCache = object : LinkedHashMap<String, ImageBitmap>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean =
        size > 32
}

private fun coverKey(file: File): String =
    "${file.absolutePath}|${file.lastModified()}|${file.length()}"

@Composable
private fun rememberCoverBitmap(file: File?): ImageBitmap? {
    val key = file?.let { coverKey(it) }
    val cached = key?.let { synchronized(coverCache) { coverCache[it] } }
    val bitmap by produceState(initialValue = cached, key1 = key) {
        if (key == null || file == null) {
            value = null
            return@produceState
        }
        val hit = synchronized(coverCache) { coverCache[key] }
        if (hit != null) {
            value = hit
            return@produceState
        }
        // 换了封面文件时先清掉上一张预览，避免解码期间短暂显示旧图。
        value = null
        val loaded = withContext(Dispatchers.IO) { loadCover(file) }
        if (loaded != null) synchronized(coverCache) { coverCache[key] = loaded }
        value = loaded
    }
    return bitmap
}

@Composable
private fun CoverThumb(file: File?, width: Dp, height: Dp, corner: Dp) {
    val bitmap = rememberCoverBitmap(file)
    Box(
        Modifier.size(width = width, height = height)
            .clip(RoundedCornerShape(corner))
            .background(Ink.surface),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Text(
                if (width >= 140.dp) "未选择封面" else "无封面",
                style = AppType.micro,
                color = Ink.faint
            )
        }
    }
}

// ---------------- 通用小部件 ----------------

@Composable
private fun ResourceButton(
    text: String,
    primary: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier.height(34.dp).clip(RoundedCornerShape(10.dp))
            .background(
                when {
                    !enabled -> Ink.surfaceHigh.copy(alpha = 0.5f)
                    primary -> MaterialTheme.colorScheme.primary
                    else -> Ink.surfaceHigh
                }
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 13.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            style = AppType.meta,
            color = when {
                !enabled -> Ink.faint
                primary -> Color.White
                else -> Ink.ink
            }
        )
    }
}

@Composable
private fun MiniButton(
    text: String,
    enabled: Boolean = true,
    danger: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    Box(
        modifier.clip(RoundedCornerShape(8.dp))
            .background(Ink.surfaceHigh.copy(alpha = if (enabled) 1f else 0.5f))
            .border(
                1.dp,
                if (danger) MaterialTheme.colorScheme.error.copy(alpha = 0.45f) else Ink.outline,
                RoundedCornerShape(8.dp)
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            style = AppType.micro,
            color = when {
                !enabled -> Ink.faint
                danger -> MaterialTheme.colorScheme.error
                else -> Ink.ink
            }
        )
    }
}

@Composable
private fun ConfirmCard(
    title: String,
    body: String,
    confirmText: String,
    enabled: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit
) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Ink.surfaceHigh)
            .border(
                1.dp,
                MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
                RoundedCornerShape(16.dp)
            )
            .padding(14.dp)
    ) {
        Text(title, style = AppType.body, color = Ink.ink)
        Spacer(Modifier.height(3.dp))
        Text(body, style = AppType.micro, color = Ink.muted)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier.height(32.dp).clip(RoundedCornerShape(9.dp))
                    .background(
                        if (enabled) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
                    )
                    .clickable(enabled = enabled, onClick = onConfirm)
                    .padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) { Text(confirmText, style = AppType.meta, color = Color.White) }
            ResourceButton("取消", false, enabled = enabled, onClick = onCancel)
        }
    }
}

// ---------------- 文件选择 / 打开文件夹 ----------------

/** 在 AWT 事件线程上执行；不在 EDT 时切过去（Swing 文件框必须在 EDT 弹出）。 */
private fun <T> onEdt(block: () -> T): T {
    if (SwingUtilities.isEventDispatchThread()) return block()
    var outcome: Result<T>? = null
    SwingUtilities.invokeAndWait { outcome = runCatching(block) }
    return outcome!!.getOrThrow()
}

/** 当前可见的 AWT 顶层窗口（ComposeWindow 就是 JFrame），作为 chooser 的 owner。 */
private fun visibleOwnerFrame(): Frame? =
    Window.getWindows().filterIsInstance<Frame>().firstOrNull { it.isVisible }

private fun chooseCoverFile(extensions: Set<String>): File? = onEdt {
    val chooser = JFileChooser()
    chooser.dialogTitle = "选择封面"
    chooser.isMultiSelectionEnabled = false
    chooser.fileFilter = FileNameExtensionFilter(
        "图片 (${extensions.sorted().joinToString(" / ") { it.uppercase(Locale.US) }})",
        *extensions.toTypedArray()
    )
    if (chooser.showOpenDialog(visibleOwnerFrame()) == JFileChooser.APPROVE_OPTION) {
        chooser.selectedFile
    } else {
        null
    }
}

private fun chooseAudioFiles(extensions: Set<String>): List<File> = onEdt {
    val chooser = JFileChooser()
    chooser.dialogTitle = "选择音频"
    chooser.isMultiSelectionEnabled = true
    chooser.fileFilter = FileNameExtensionFilter(
        "音频 (${extensions.sorted().joinToString(" / ") { it.uppercase(Locale.US) }})",
        *extensions.toTypedArray()
    )
    if (chooser.showOpenDialog(visibleOwnerFrame()) == JFileChooser.APPROVE_OPTION) {
        chooser.selectedFiles.toList()
    } else {
        emptyList()
    }
}

private fun openLibraryFolder(dir: File): String? {
    return try {
        if (!dir.exists() && !dir.mkdirs()) return "无法创建目录：${dir.absolutePath}"
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
            Desktop.getDesktop().open(dir)
        } else {
            ProcessBuilder("explorer.exe", dir.absolutePath).start()
        }
        null
    } catch (t: Throwable) {
        "打开文件夹失败：${t.message ?: t.javaClass.simpleName}"
    }
}
