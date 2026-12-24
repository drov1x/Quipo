package app.quipo.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.sync.engine.SyncManager
import app.quipo.sync.lan.ResourceResult
import app.quipo.sync.lan.WhiteNoiseCapability
import app.quipo.sync.lan.WhiteNoiseManifest
import app.quipo.sync.lan.WhiteNoiseResourceClient
import app.quipo.sync.lan.WhiteNoiseScene
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「发送到手机」弹窗：把电脑白噪音库里的场景（音轨 + 封面）发送到已配对的手机。
 *
 * 与 [WhiteNoiseResourceDialog]（手机侧管理）分开：这里只做 PC → 手机一个方向。
 * 网络/哈希/校验都在 [Dispatchers.IO] 上跑；同一时间只允许一个批量任务，
 * 进度通过线程安全的 [SendSendBatchProgressHolder] 轮询回 Compose 状态。
 */
@Composable
fun WhiteNoiseSendDialog(
    manager: SyncManager,
    dataDir: File,
    initialSceneNames: List<String>,
    onClose: () -> Unit,
    onOpenSync: () -> Unit = {},
    onBusyChange: (Boolean) -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val client: WhiteNoiseResourceClient? = remember(manager) {
        runCatching { manager.whiteNoiseClient() }.getOrNull()
    }
    val localRoot = remember(dataDir) { File(dataDir, "whitenoise") }

    var syncStatus by remember { mutableStateOf<SyncManager.Status?>(null) }
    var peers by remember { mutableStateOf<List<SyncManager.PeerView>>(emptyList()) }
    var peerId by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }

    var probe by remember { mutableStateOf<SendProbe>(SendProbe.Loading) }
    var manifest by remember { mutableStateOf<WhiteNoiseManifest?>(null) }
    var remoteScenes by remember { mutableStateOf<List<WhiteNoiseScene>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }

    var localScenes by remember { mutableStateOf<List<NoiseScene>>(emptyList()) }
    var localScenesLoaded by remember { mutableStateOf(false) }
    var covers by remember { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }
    val coverCache = remember { mutableMapOf<String, ImageBitmap>() }
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var selectionInitialized by remember { mutableStateOf(false) }

    var busy by remember { mutableStateOf(false) }
    var taskLabel by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var messageError by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<BatchProgress?>(null) }
    var counters by remember { mutableStateOf(BatchCounters()) }
    var failureHint by remember { mutableStateOf("") }
    val progressHolder = remember { SendSendBatchProgressHolder() }

    // 待确认的发送计划绑定目标手机：切手机即清空，执行前再核对一次。
    var pending by remember { mutableStateOf(PeerScopedPending<SendPlan, Unit, Unit>()) }

    val primary = MaterialTheme.colorScheme.primary
    val errorColor = MaterialTheme.colorScheme.error
    val limits = manifest?.let {
        ResourceLimits(
            audioExtensions = it.audioExtensions.map { ext -> ext.lowercase(Locale.US) }.toSet(),
            coverExtensions = it.coverExtensions.map { ext -> ext.lowercase(Locale.US) }.toSet(),
            maxAudioBytes = it.maxAudioBytes,
            maxCoverBytes = it.maxCoverBytes
        )
    }
    val phoneReady = probe is SendProbe.Ready && limits != null

    // 主窗口的全局 Esc 处理靠 onBusyChange 决定是否拦下关闭；卸载时务必复位。
    DisposableEffect(Unit) {
        onDispose { onBusyChange(false) }
    }

    // 进度轮询：网络线程只写 holder，这里每 120ms 取一次快照。
    LaunchedEffect(busy) {
        while (busy) {
            progress = progressHolder.snapshot()
            delay(120)
        }
    }

    LaunchedEffect(localRoot) {
        val loaded = withContext(Dispatchers.IO) { loadNoiseScenes(localRoot) }
        localScenes = loaded
        // 初始选中必须在电脑场景读完后再算；否则会用空列表把 initialSceneNames 过滤光。
        if (!selectionInitialized) {
            selectionInitialized = true
            val existing = loaded.map { it.name }.toSet()
            selected = initialSceneNames.filter { it in existing }.toSet()
        }
        localScenesLoaded = true
    }

    // 封面解码在 IO；按「路径 + mtime + 大小」缓存，列表刷新不必重解码。
    LaunchedEffect(localScenes) {
        covers = withContext(Dispatchers.IO) {
            buildMap {
                localScenes.forEach { scene ->
                    val file = scene.cover ?: return@forEach
                    val key = "${file.absolutePath}|${file.lastModified()}|${file.length()}"
                    val bitmap = coverCache[key] ?: loadCover(file)?.also { coverCache[key] = it }
                    if (bitmap != null) put(scene.id, bitmap)
                }
            }
        }
    }

    LaunchedEffect(Unit) {
        runCatching { withContext(Dispatchers.IO) { manager.status() } }
            .onSuccess { status ->
                syncStatus = status
                peers = status.peers
                if (peerId == null || status.peers.none { it.deviceId == peerId }) {
                    peerId = status.peers.firstOrNull()?.deviceId
                }
                if (status.peers.isEmpty()) loading = false
            }
    }

    LaunchedEffect(peerId) {
        val hadPending = pending.uploads != null
        val previousPeer = pending.peerId
        pending = pending.onPeerSelected(peerId)
        if (hadPending && previousPeer != peerId) {
            message = "已切换目标手机：未执行的确认已取消"
            messageError = false
        }
    }

    suspend fun probeAndLoad(id: String) {
        val c = client
        loading = true
        probe = SendProbe.Loading
        manifest = null
        remoteScenes = emptyList()
        if (c == null) {
            probe = SendProbe.Failed("资源客户端未初始化：请重启应用后再试")
            loading = false
            return
        }
        val probeResult = withContext(Dispatchers.IO) { c.probe(id) }
        val capability = probeResult.data
        if (!probeResult.ok || capability == null) {
            probe = SendProbe.Failed(
                resourceErrorText(probeResult.errorCode, probeResult.httpStatus, probeResult.message)
            )
            loading = false
            return
        }
        if (capability.resourceApi != 1 || "whitenoise" !in capability.resources) {
            probe = SendProbe.Unsupported(capability.name.ifBlank { id })
            loading = false
            return
        }
        probe = SendProbe.Ready(capability)
        if (peerId != id) return

        val manifestResult = withContext(Dispatchers.IO) { c.manifest(id) }
        val m = manifestResult.data
        if (!manifestResult.ok || m == null) {
            probe = SendProbe.Failed(
                "读取手机清单失败：${
                    resourceErrorText(manifestResult.errorCode, manifestResult.httpStatus, manifestResult.message)
                }"
            )
            loading = false
            return
        }
        manifest = m

        val listResult = withContext(Dispatchers.IO) { c.list(id) }
        val list = listResult.data
        if (!listResult.ok || list == null) {
            probe = SendProbe.Failed(
                "读取手机白噪音列表失败：${
                    resourceErrorText(listResult.errorCode, listResult.httpStatus, listResult.message)
                }"
            )
            loading = false
            return
        }
        if (peerId != id) return
        remoteScenes = list
        loading = false
    }

    LaunchedEffect(peerId, refreshKey) {
        val id = peerId ?: return@LaunchedEffect
        try {
            probeAndLoad(id)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            probe = SendProbe.Failed("加载失败：${t.javaClass.simpleName}: ${t.message ?: "未知错误"}")
            loading = false
        }
    }

    // ---------------- 批量任务 ----------------

    fun setBusy(value: Boolean) {
        busy = value
        onBusyChange(value)
    }

    fun startBatch(
        label: String,
        ops: List<SendSendBatchOp>,
        preSkipped: Int = 0,
        completionSuffix: String = "",
        after: () -> Unit = {}
    ) {
        if (busy) {
            message = "已有任务在进行，请等它结束"
            messageError = false
            return
        }
        if (ops.isEmpty() && preSkipped == 0) {
            message = "$label：没有需要处理的文件"
            messageError = false
            return
        }
        setBusy(true)
        taskLabel = label
        counters = BatchCounters(skipped = preSkipped)
        failureHint = ""
        progress = null
        message = "正在$label…"
        messageError = false
        scope.launch {
            var c = BatchCounters(skipped = preSkipped)
            var firstError = ""
            try {
                for ((index, op) in ops.withIndex()) {
                    progressHolder.begin(index, ops.size, op.label)
                    val result = withContext(Dispatchers.IO) {
                        runCatching { op.execute(progressHolder::bytes) }.getOrElse { e ->
                            ResourceResult<Unit>(
                                ok = false,
                                message = "${e.javaClass.simpleName}: ${e.message ?: "未知错误"}"
                            )
                        }
                    }
                    when {
                        result.ok -> c = c.plusOk()
                        else -> {
                            c = c.plusFailed()
                            if (firstError.isEmpty()) {
                                firstError =
                                    resourceErrorText(result.errorCode, result.httpStatus, result.message)
                            }
                        }
                    }
                    counters = c
                    progress = progressHolder.snapshot()
                }
                message = buildString {
                    append("「").append(label).append("」完成：").append(summarizeCounters(c))
                    if (firstError.isNotEmpty()) append("；首个错误：").append(firstError)
                    if (completionSuffix.isNotEmpty()) append("；").append(completionSuffix)
                }
                messageError = c.failed > 0
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                message = "「$label」失败：${t.javaClass.simpleName}: ${t.message ?: "未知错误"}"
                messageError = true
            } finally {
                progress = null
                setBusy(false)
                counters = c
                failureHint = firstError
            }
            if (isActive) after()
        }
    }

    /**
     * 传输结束后静默重读一次手机列表：不打扰当前提示与选择，只为让「失败项重试」
     * 能按 SHA 跳过已成功的文件（计划依赖最新远端列表）。
     */
    fun refreshRemoteQuietly() {
        val c = client ?: return
        val id = peerId ?: return
        scope.launch {
            val result = withContext(Dispatchers.IO) { c.list(id) }
            val list = result.data
            if (result.ok && list != null && peerId == id && !busy) {
                remoteScenes = list
            }
        }
    }

    fun startSend(plan: SendPlan, expectedPeerId: String? = null) {
        if (expectedPeerId != null && expectedPeerId != peerId) {
            message = "目标手机已切换，已取消这次发送；请重新选择。"
            messageError = false
            return
        }
        val pid = peerId ?: return
        val c = client ?: return
        val skipped = plan.items.count { it.action == UploadAction.SKIP }
        val ops = plan.items.filter { it.action != UploadAction.SKIP }.map { item ->
            SendSendBatchOp("${item.scene} / ${item.file.name}") { onProgress ->
                if (item.cover) {
                    c.putCover(pid, item.scene, item.file, fileExtensionOf(item.file.name), onProgress)
                } else {
                    c.putTrack(
                        pid,
                        item.scene,
                        item.file.name,
                        item.file,
                        overwrite = item.action == UploadAction.OVERWRITE,
                        onProgress = onProgress
                    )
                }
            }
        }
        startBatch(
            "发送到手机",
            ops,
            preSkipped = skipped,
            completionSuffix = if (ops.isEmpty()) {
                ""
            } else {
                "失败项可重新选择同一批再试，已成功的会按同 SHA 跳过"
            },
            after = { refreshRemoteQuietly() }
        )
    }

    /**
     * 校验本地文件、算 SHA、与手机现有列表对比，得到发送计划。
     * 不合法/超限的文件只提示并跳过；同名不同内容先交给用户确认。
     */
    fun prepareSend() {
        val pid = peerId ?: return
        if (busy) {
            message = "已有任务在进行，请等它结束"
            messageError = false
            return
        }
        if (pending.uploads != null) {
            message = "请先处理上面的覆盖确认"
            messageError = false
            return
        }
        val l = limits ?: run {
            message = "手机清单尚未加载"
            messageError = true
            return
        }
        val scenesToSend = localScenes.filter { it.id in selected }
        if (scenesToSend.isEmpty()) {
            message = "请先选择要发送的场景"
            messageError = true
            return
        }
        val remote = remoteScenes
        setBusy(true)
        taskLabel = "校验本地文件"
        message = "正在校验本地文件…"
        messageError = false
        progress = null
        scope.launch {
            try {
                val plan = withContext(Dispatchers.IO) { planSend(pid, scenesToSend, l, remote) }
                setBusy(false)
                if (pid != peerId) return@launch
                if (plan.items.isEmpty()) {
                    message = "没有可发送的文件" + if (plan.problems.isNotEmpty()) {
                        "：${plan.problems.take(5).joinToString("；")}"
                    } else {
                        ""
                    }
                    messageError = true
                    return@launch
                }
                val overwrite = plan.items.count { it.action == UploadAction.OVERWRITE }
                if (plan.items.all { it.action == UploadAction.SKIP }) {
                    message = "没有需要发送的文件（手机上已有相同内容）" +
                        if (plan.problems.isNotEmpty()) {
                            "；另有 ${plan.problems.size} 个跳过：${plan.problems.take(3).joinToString("；")}"
                        } else {
                            ""
                        }
                    messageError = false
                    return@launch
                }
                val skippedNote = if (plan.problems.isNotEmpty()) {
                    "已跳过 ${plan.problems.size} 个文件：${plan.problems.take(3).joinToString("；")}"
                } else {
                    ""
                }
                if (overwrite > 0) {
                    pending = pending.copy(peerId = pid, uploads = plan)
                    message = listOfNotNull(
                        skippedNote.takeIf { it.isNotEmpty() },
                        "有 $overwrite 项同名但内容不同，需要确认"
                    ).joinToString("；")
                    messageError = false
                } else {
                    if (skippedNote.isNotEmpty()) message = skippedNote
                    startSend(plan, expectedPeerId = pid)
                }
            } catch (e: CancellationException) {
                setBusy(false)
                throw e
            } catch (t: Throwable) {
                setBusy(false)
                message = "准备发送失败：${t.javaClass.simpleName}: ${t.message ?: "未知错误"}"
                messageError = true
            }
        }
    }

    // ---------------- 守卫 ----------------

    val closeGuard: () -> Unit = {
        if (busy) {
            message = "正在发送，请等当前任务结束（不支持中途取消）"
            messageError = false
        } else {
            onClose()
        }
    }

    val openSyncGuard: () -> Unit = {
        if (busy) {
            message = "正在发送，请等当前任务结束再打开同步设置"
            messageError = false
        } else {
            onOpenSync()
        }
    }

    fun toggleScene(id: String) {
        if (busy || pending.uploads != null) {
            message = if (busy) "正在发送，请等当前任务结束" else "请先处理上面的覆盖确认"
            messageError = false
            return
        }
        selected = if (id in selected) selected - id else selected + id
    }

    // ---------------- 派生显示 ----------------

    val selectedScenes = localScenes.filter { it.id in selected }
    val selectedTracks = selectedScenes.sumOf { it.tracks.size }
    val selectedBytes = selectedScenes.sumOf { scene ->
        scene.tracks.sumOf { it.length() } + (scene.cover?.length() ?: 0L)
    }
    val allSelected = localScenes.isNotEmpty() && selected.size == localScenes.size
    val confirming = pending.uploads != null
    val sendEnabled = !busy && !confirming && selected.isNotEmpty() && phoneReady
    val closeFocus = remember { FocusRequester() }
    val sendFocus = remember { FocusRequester() }

    DialogScrim(closeGuard, firstFocus = closeFocus, lastFocus = sendFocus) {
        // 根 Box：确认卡作为底部 overlay 与主内容同层，绘制和命中坐标一致。
        Box(
            Modifier.widthIn(max = 600.dp).fillMaxWidth(0.92f).fillMaxHeight(0.86f)
        ) {
            Column(
                Modifier.fillMaxSize()
                    .clip(RoundedCornerShape(24.dp))
                    .background(Ink.surface)
                    .border(1.dp, Ink.outline, RoundedCornerShape(24.dp))
            ) {
                // 标题
                Row(
                    Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, top = 18.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("发送到手机", style = AppType.title, color = Ink.ink)
                        Text(
                            "把电脑上的场景发送到手机；不会删除电脑上的文件。",
                            style = AppType.micro,
                            color = Ink.faint
                        )
                    }
                    Box(
                        Modifier.size(30.dp).clip(RoundedCornerShape(9.dp))
                            .focusRequester(closeFocus)
                            .clickable(onClick = closeGuard),
                        contentAlignment = Alignment.Center
                    ) { Text("✕", style = AppType.meta, color = Ink.muted) }
                }

                // 目标手机
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("目标手机", style = AppType.label, color = Ink.faint)
                    Spacer(Modifier.width(10.dp))
                    if (peers.isEmpty()) {
                        Text("还没有已配对的手机", style = AppType.meta, color = Ink.muted)
                    } else {
                        Row(
                            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            peers.forEach { peer ->
                                ToggleChip(
                                    peer.name.ifBlank { peer.deviceId },
                                    peer.deviceId == peerId,
                                    primary
                                ) {
                                    if (busy) {
                                        message = "正在发送，请等当前任务结束"
                                        messageError = false
                                    } else if (pending.uploads != null) {
                                        message = "请先处理上面的覆盖确认"
                                        messageError = false
                                    } else if (peer.deviceId != peerId) {
                                        peerId = peer.deviceId
                                        message = ""
                                    }
                                }
                            }
                        }
                    }
                    if (peers.isEmpty()) Spacer(Modifier.weight(1f))
                    ResourceButton(
                        "刷新",
                        false,
                        enabled = !busy && pending.uploads == null && peerId != null
                    ) { refreshKey++ }
                }

                // 连接状态
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape).background(
                            when (probe) {
                                is SendProbe.Ready -> Ink.success
                                is SendProbe.Failed -> errorColor
                                is SendProbe.Unsupported -> Ink.warning
                                SendProbe.Loading -> Ink.faint
                            }
                        )
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = when (val p = probe) {
                            SendProbe.Loading -> if (loading) "正在连接手机…" else "等待选择手机"
                            is SendProbe.Ready -> p.capability.name +
                                (p.capability.address?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                            is SendProbe.Unsupported -> "手机端版本过旧，请升级后再发送"
                            is SendProbe.Failed -> p.text
                        },
                        style = AppType.micro,
                        color = if (probe is SendProbe.Failed) errorColor else Ink.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (syncStatus?.enabled == false) {
                    Text(
                        "同步已关闭：仍可手动发送，但不会自动同步；若连接失败，请确认手机端同步服务已开启。",
                        style = AppType.micro,
                        color = Ink.warning,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
                    )
                }

                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline.copy(alpha = 0.55f)))

                // 主体：唯一滚动容器
                LazyColumn(
                    Modifier.weight(1f).fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    when {
                        peers.isEmpty() -> item {
                            GuideCard(
                                title = "还没有已配对的手机",
                                body = "先到「同步 → 配对设备」配对手机，并确保手机和电脑在同一 Wi-Fi、手机端同步服务正在运行。",
                                action = "打开同步设置",
                                onAction = { openSyncGuard() }
                            )
                        }
                        probe is SendProbe.Unsupported -> item {
                            GuideCard(
                                title = "手机端版本过旧",
                                body = "手机上的 Quipo 还不支持白噪音资源接口，请升级手机端后重试。",
                                action = "重试",
                                onAction = { refreshKey++ }
                            )
                        }
                        probe is SendProbe.Failed -> item {
                            GuideCard(
                                title = "连接手机失败",
                                body = (probe as SendProbe.Failed).text,
                                action = "重试",
                                onAction = { refreshKey++ }
                            )
                        }
                        probe is SendProbe.Loading && loading -> item {
                            LoadingCard("正在读取手机资源…")
                        }
                        !localScenesLoaded -> item {
                            LoadingCard("正在读取电脑上的白噪音…")
                        }
                        localScenes.isEmpty() -> item {
                            GuideCard(
                                title = "电脑上还没有白噪音场景",
                                body = "请先在电脑白噪音库新建场景，再回来发送。",
                                action = "返回白噪音库",
                                onAction = { closeGuard() }
                            )
                        }
                        else -> {
                            item {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "已选 ${selectedScenes.size} 个场景 · $selectedTracks 首 · 共 ${formatBytes(selectedBytes)}",
                                        style = AppType.micro,
                                        color = Ink.faint,
                                        modifier = Modifier.weight(1f)
                                    )
                                    Text(
                                        if (allSelected) "取消全选" else "全选",
                                        style = AppType.micro,
                                        color = if (busy || pending.uploads != null) Ink.faint else primary,
                                        modifier = Modifier.clickable(enabled = !busy && pending.uploads == null) {
                                            if (busy) {
                                                message = "正在发送，请等当前任务结束"
                                                messageError = false
                                            } else if (pending.uploads != null) {
                                                message = "请先处理上面的覆盖确认"
                                                messageError = false
                                            } else {
                                                selected = if (allSelected) {
                                                    emptySet()
                                                } else {
                                                    localScenes.map { it.id }.toSet()
                                                }
                                            }
                                        }
                                    )
                                }
                            }
                            items(localScenes, key = { it.id }) { scene ->
                                SendSceneRow(
                                    scene = scene,
                                    cover = covers[scene.id],
                                    checked = scene.id in selected,
                                    enabled = !busy && pending.uploads == null,
                                    onToggle = { toggleScene(scene.id) }
                                )
                            }
                        }
                    }
                    item { Spacer(Modifier.height(4.dp)) }
                }

                // 进度
                if (busy || counters.done > 0 || failureHint.isNotEmpty()) {
                    Box(Modifier.padding(horizontal = 20.dp)) {
                        ProgressCard(
                            title = taskLabel.ifBlank { "任务" },
                            progress = progress,
                            counters = counters,
                            failureHint = failureHint,
                            busy = busy
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                }

                // 底部
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        message,
                        style = AppType.micro,
                        color = if (messageError) errorColor else Ink.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(10.dp))
                    ResourceButton("返回白噪音库", false) { closeGuard() }
                    Spacer(Modifier.width(6.dp))
                ResourceButton(
                    "发送到手机",
                    true,
                    enabled = sendEnabled,
                    modifier = Modifier.focusRequester(sendFocus)
                ) { prepareSend() }
                }
            }

            // 覆盖确认卡：与主内容同层，BottomCenter。
            pending.uploads?.let { plan ->
                Box(
                    Modifier.align(Alignment.BottomCenter)
                        .padding(start = 20.dp, end = 20.dp, bottom = 64.dp)
                        .widthIn(max = 560.dp)
                ) {
                    SendConfirmCard(
                        plan = plan,
                        onOverwrite = {
                            val expectedPeer = pending.peerId
                            pending = pending.copy(uploads = null)
                            startSend(plan, expectedPeer)
                        },
                        onSkip = {
                            val expectedPeer = pending.peerId
                            val items = plan.items.map {
                                if (it.action == UploadAction.OVERWRITE) it.copy(action = UploadAction.SKIP) else it
                            }
                            pending = pending.copy(uploads = null)
                            startSend(plan.copy(items = items), expectedPeer)
                        },
                        onCancel = {
                            pending = pending.copy(uploads = null)
                            message = ""
                            messageError = false
                        }
                    )
                }
            }
        }
    }
}

// ---------------- 数据与计划 ----------------

private sealed interface SendProbe {
    data object Loading : SendProbe
    data class Ready(val capability: WhiteNoiseCapability) : SendProbe
    data class Unsupported(val name: String) : SendProbe
    data class Failed(val text: String) : SendProbe
}

private data class SendItem(
    val scene: String,
    val file: File,
    val cover: Boolean,
    val sha256: String,
    val action: UploadAction
)

private data class SendPlan(
    val peerId: String,
    val items: List<SendItem>,
    val problems: List<String>
)

private class SendSendBatchOp(
    val label: String,
    val execute: (onProgress: (Long, Long) -> Unit) -> ResourceResult<*>
)

/** 网络线程写、UI 线程读的进度快照；字段都是 volatile，读取不会阻塞上传。 */
private class SendSendBatchProgressHolder {
    @Volatile private var index = 0
    @Volatile private var total = 0
    @Volatile private var label = ""
    @Volatile private var done = 0L
    @Volatile private var size = 0L

    fun begin(i: Int, t: Int, l: String) {
        index = i
        total = t
        label = l
        done = 0L
        size = 0L
    }

    fun bytes(doneBytes: Long, totalBytes: Long) {
        done = doneBytes
        size = totalBytes
    }

    fun snapshot(): BatchProgress =
        BatchProgress(index, total, label, FileProgress(done, size))
}

/**
 * 纯阻塞逻辑（由 UI 在 IO 线程调用）：逐场景校验、算 SHA、与手机现有列表对比。
 * 不合法项只记入 [SendPlan.problems]，不阻止其它合法项。
 */
private fun planSend(
    peerId: String,
    scenes: List<NoiseScene>,
    limits: ResourceLimits,
    remoteScenes: List<WhiteNoiseScene>
): SendPlan {
    val items = mutableListOf<SendItem>()
    val problems = mutableListOf<String>()
    scenes.forEach { scene ->
        val sceneError = validateResourceSegment(scene.name)
        if (sceneError != null) {
            problems += "场景「${scene.name}」：$sceneError"
            return@forEach
        }
        val remoteScene = remoteScenes.firstOrNull { it.name == scene.name }

        scene.cover?.let { cover ->
            val error = validateCoverCandidate(cover, limits)
                ?: validateCoverPutName(scene.name, fileExtensionOf(cover.name))
            if (error != null) {
                problems += "「${scene.name}」封面：$error"
            } else {
                val sha = runCatching { sha256Of(cover) }.getOrNull()
                if (sha == null) {
                    problems += "「${cover.name}」读取失败，已跳过"
                } else {
                    val existing = remoteScene?.cover?.takeIf { it.source == "local" }?.sha256
                    items += SendItem(scene.name, cover, true, sha, planCoverUpload(sha, existing))
                }
            }
        }

        scene.tracks.forEach { track ->
            val nameError = validateResourceSegment(track.name)
            val error = nameError ?: validateAudioCandidate(track, limits)
            if (error != null) {
                problems += "「${scene.name}/${track.name}」：$error"
                return@forEach
            }
            val sha = runCatching { sha256Of(track) }.getOrNull()
            if (sha == null) {
                problems += "「${track.name}」读取失败，已跳过"
                return@forEach
            }
            val existing = remoteScene?.tracks
                ?.firstOrNull { it.name == track.name }
                ?.let { ExistingRemoteTrack(it.size, it.sha256) }
            items += SendItem(scene.name, track, false, sha, planTrackUpload(sha, existing))
        }
    }
    return SendPlan(peerId, items, problems)
}

// ---------------- 小部件 ----------------

@Composable
private fun SendSceneRow(
    scene: NoiseScene,
    cover: ImageBitmap?,
    checked: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit
) {
    val totalSize = scene.tracks.sumOf { it.length() }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Ink.surfaceHigh)
            .clickable(enabled = enabled, onClick = onToggle)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        CheckBox(checked, enabled, onToggle)
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier.width(44.dp).height(36.dp).clip(RoundedCornerShape(10.dp))
                .background(Ink.surfaceHover),
            contentAlignment = Alignment.Center
        ) {
            if (cover != null) {
                Image(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Text("♪", style = AppType.section, color = Ink.faint)
            }
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                scene.name,
                style = AppType.body,
                color = Ink.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                "${scene.tracks.size} 首 · ${formatBytes(totalSize)}",
                style = AppType.micro,
                color = Ink.faint
            )
        }
    }
}

@Composable
private fun SendConfirmCard(
    plan: SendPlan,
    onOverwrite: () -> Unit,
    onSkip: () -> Unit,
    onCancel: () -> Unit
) {
    val overwrite = plan.items.filter { it.action == UploadAction.OVERWRITE }
    val trackOverwrites = overwrite.filter { !it.cover }
    val coverOverwrites = overwrite.filter { it.cover }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .border(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
            .padding(14.dp)
    ) {
        Text("有 ${overwrite.size} 项同名但内容不同，需要确认", style = AppType.section, color = Ink.ink)
        Spacer(Modifier.height(4.dp))
        if (trackOverwrites.isNotEmpty()) {
            Text(
                "覆盖同名音轨（不可撤销）：" +
                    trackOverwrites.take(4).joinToString("、") { "${it.scene}/${it.file.name}" } +
                    if (trackOverwrites.size > 4) " 等" else "",
                style = AppType.micro,
                color = MaterialTheme.colorScheme.error,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (coverOverwrites.isNotEmpty()) {
            if (trackOverwrites.isNotEmpty()) Spacer(Modifier.height(3.dp))
            Text(
                "替换手机上的本地封面（${coverOverwrites.size} 张）：将用 " +
                    coverOverwrites.take(3).joinToString("、") { "「${it.file.name}」（${it.scene}）" } +
                    if (coverOverwrites.size > 3) " 等" else "" +
                    " 替换现有封面。",
                style = AppType.micro,
                color = MaterialTheme.colorScheme.error,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ResourceButton("覆盖并发送", true, onClick = onOverwrite)
            ResourceButton("跳过这些", false, onClick = onSkip)
            ResourceButton("取消", false, onClick = onCancel)
        }
    }
}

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
private fun GuideCard(
    title: String,
    body: String,
    action: String? = null,
    onAction: () -> Unit = {}
) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .padding(16.dp)
    ) {
        Text(title, style = AppType.section, color = Ink.ink)
        Spacer(Modifier.height(4.dp))
        Text(body, style = AppType.meta, color = Ink.muted)
        if (action != null) {
            Spacer(Modifier.height(10.dp))
            ResourceButton(action, true, onClick = onAction)
        }
    }
}

@Composable
private fun LoadingCard(text: String) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .padding(16.dp)
    ) {
        Text(text, style = AppType.meta, color = Ink.muted)
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun CheckBox(checked: Boolean, enabled: Boolean, onClick: () -> Unit = {}) {
    Box(
        Modifier.size(16.dp).clip(RoundedCornerShape(5.dp))
            .background(if (checked) MaterialTheme.colorScheme.primary else Ink.surface)
            .border(
                1.dp,
                if (checked) MaterialTheme.colorScheme.primary else Ink.outline,
                RoundedCornerShape(5.dp)
            )
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (checked) Text("✓", style = AppType.micro.copy(fontSize = 9.sp), color = Color.White)
    }
}

@Composable
private fun ProgressCard(
    title: String,
    progress: BatchProgress?,
    counters: BatchCounters,
    failureHint: String,
    busy: Boolean
) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Ink.surfaceHigh)
            .padding(14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = AppType.body, color = Ink.ink)
            Spacer(Modifier.weight(1f))
            Text(summarizeCounters(counters), style = AppType.micro, color = Ink.faint)
        }
        Spacer(Modifier.height(8.dp))
        if (progress != null) {
            val percent = (progress.overallFraction * 100).toInt()
            Text(
                "${progress.index + 1}/${progress.total} · ${progress.label} · $percent%",
                style = AppType.micro,
                color = Ink.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(5.dp))
            LinearProgressIndicator(
                progress = { progress.overallFraction },
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.primary
            )
            if (progress.file.totalBytes > 0) {
                Spacer(Modifier.height(3.dp))
                Text(
                    "${formatBytes(progress.file.doneBytes)} / ${formatBytes(progress.file.totalBytes)}",
                    style = AppType.micro,
                    color = Ink.faint
                )
            }
        } else if (busy) {
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary)
        }
        if (failureHint.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            Text(failureHint, style = AppType.micro, color = MaterialTheme.colorScheme.error)
        }
    }
}
