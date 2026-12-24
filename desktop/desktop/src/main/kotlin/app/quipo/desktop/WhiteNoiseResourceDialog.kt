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
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.quipo.sync.engine.SyncManager
import app.quipo.sync.lan.ResourceResult
import app.quipo.sync.lan.WhiteNoiseCapability
import app.quipo.sync.lan.WhiteNoiseResourceClient
import app.quipo.sync.lan.WhiteNoiseScene
import app.quipo.sync.lan.WhiteNoiseTrack
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「手机白噪音」弹窗：只管理手机侧的内容。
 *
 * 选择已配对的手机，查看手机上的场景/音轨/封面，导入到电脑、删除手机资源；
 * 新建/编辑电脑场景在电脑白噪音库里，这里只提供「从电脑发送」的入口。
 *
 * 所有网络操作在 [Dispatchers.IO] 上跑，同一时间只允许一个批量任务；
 * 进度从线程安全的 [BatchProgressHolder] 轮询回 Compose 状态。
 */
@Composable
fun WhiteNoiseResourceDialog(
    manager: SyncManager,
    dataDir: File,
    onClose: () -> Unit,
    onNoiseChanged: () -> Unit,
    onBusyChange: (Boolean) -> Unit = {},
    onOpenSync: () -> Unit = {},
    onSendFromPc: () -> Unit = {}
) {
    val scope = rememberCoroutineScope()
    val client: WhiteNoiseResourceClient? = remember(manager) {
        runCatching { manager.whiteNoiseClient() }.getOrNull()
    }
    // 「导入到电脑」的落点仍是 <数据目录>\whitenoise\<场景>\，与手机端目录约定一致。
    val localRoot = remember(dataDir) { File(dataDir, "whitenoise") }

    var syncStatus by remember { mutableStateOf<SyncManager.Status?>(null) }
    var peers by remember { mutableStateOf<List<SyncManager.PeerView>>(emptyList()) }
    var peerId by remember { mutableStateOf<String?>(null) }
    var refreshKey by remember { mutableIntStateOf(0) }

    var probe by remember { mutableStateOf<PhoneProbe>(PhoneProbe.Loading) }
    var scenes by remember { mutableStateOf<List<WhiteNoiseScene>>(emptyList()) }
    var covers by remember { mutableStateOf<Map<String, ImageBitmap>>(emptyMap()) }
    // 封面按「场景名 + SHA/文件名」缓存：批量操作后刷新列表不必重新拉同一张图。
    val coverCache = remember { mutableMapOf<String, ImageBitmap>() }
    var loading by remember { mutableStateOf(true) }

    var busy by remember { mutableStateOf(false) }
    var taskLabel by remember { mutableStateOf("") }
    var message by remember { mutableStateOf("") }
    var messageError by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<BatchProgress?>(null) }
    var counters by remember { mutableStateOf(BatchCounters()) }
    var failureHint by remember { mutableStateOf("") }
    val progressHolder = remember { BatchProgressHolder() }

    // 展开详情的场景：默认收起，避免每个场景都铺一排音轨/封面按钮。
    var expandedScenes by remember { mutableStateOf<Set<String>>(emptySet()) }

    // 待确认状态统一带上目标手机：切手机时清空，执行前再核对一次。
    var pending by remember {
        mutableStateOf(PeerScopedPending<Unit, List<DownloadPlan>, ConfirmAction>())
    }

    val primary = MaterialTheme.colorScheme.primary
    val errorColor = MaterialTheme.colorScheme.error

    // 让主窗口的全局 Esc 处理知道当前是否在传输，忙时不关闭弹窗。
    DisposableEffect(Unit) {
        onDispose { onBusyChange(false) }
    }

    // 进度轮询：网络线程只写 holder，这里每 120ms 取一次快照，避免跨线程改 Compose 状态。
    LaunchedEffect(busy) {
        while (busy) {
            progress = progressHolder.snapshot()
            delay(120)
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
        val hadPending = pending.downloads != null || pending.confirm != null
        val previousPeer = pending.peerId
        pending = pending.onPeerSelected(peerId)
        if (hadPending && previousPeer != peerId) {
            message = "已切换目标手机：未执行的确认已取消"
            messageError = false
        }
        if (previousPeer != peerId) expandedScenes = emptySet()
    }

    suspend fun loadCovers(id: String, list: List<WhiteNoiseScene>) {
        val c = client ?: return
        val temp = withContext(Dispatchers.IO) {
            runCatching { Files.createTempDirectory("sm-wn-cover").toFile() }.getOrNull()
        } ?: return
        try {
            list.forEachIndexed { index, scene ->
                if (peerId != id) return
                if (scene.cover.source == "none") return@forEachIndexed
                val cacheKey = "$id|${scene.name}|${scene.cover.sha256 ?: scene.cover.name ?: scene.cover.source}"
                coverCache[cacheKey]?.let {
                    covers = covers + (scene.name to it)
                    return@forEachIndexed
                }
                val dest = File(temp, "cover-$index")
                val r = withContext(Dispatchers.IO) { c.getCover(id, scene.name, dest) }
                if (r.ok && dest.isFile) {
                    val bitmap = withContext(Dispatchers.IO) {
                        runCatching {
                            org.jetbrains.skia.Image.makeFromEncoded(dest.readBytes()).toComposeImageBitmap()
                        }.getOrNull()
                    }
                    if (bitmap != null && peerId == id) {
                        coverCache[cacheKey] = bitmap
                        if (coverCache.size > 64) {
                            coverCache.keys.firstOrNull()?.let { coverCache.remove(it) }
                        }
                        covers = covers + (scene.name to bitmap)
                    }
                }
                dest.delete()
            }
        } finally {
            withContext(Dispatchers.IO) { temp.deleteRecursively() }
        }
    }

    suspend fun probeAndLoad(id: String) {
        val c = client
        loading = true
        probe = PhoneProbe.Loading
        scenes = emptyList()
        covers = emptyMap()
        if (c == null) {
            probe = PhoneProbe.Failed("资源客户端未初始化：请重启应用后再试")
            loading = false
            return
        }
        val probeResult = withContext(Dispatchers.IO) { c.probe(id) }
        val capability = probeResult.data
        if (!probeResult.ok || capability == null) {
            probe = PhoneProbe.Failed(
                resourceErrorText(probeResult.errorCode, probeResult.httpStatus, probeResult.message)
            )
            loading = false
            return
        }
        if (capability.resourceApi != 1 || "whitenoise" !in capability.resources) {
            probe = PhoneProbe.Unsupported(capability.name.ifBlank { id })
            loading = false
            return
        }
        probe = PhoneProbe.Ready(capability)
        if (peerId != id) return

        val listResult = withContext(Dispatchers.IO) { c.list(id) }
        val list = listResult.data
        if (!listResult.ok || list == null) {
            probe = PhoneProbe.Failed("读取手机白噪音列表失败：${
                resourceErrorText(listResult.errorCode, listResult.httpStatus, listResult.message)
            }")
            loading = false
            return
        }
        if (peerId != id) return
        scenes = list
        loading = false
        loadCovers(id, list)
    }

    LaunchedEffect(peerId, refreshKey) {
        val id = peerId ?: return@LaunchedEffect
        try {
            probeAndLoad(id)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            probe = PhoneProbe.Failed("加载失败：${t.javaClass.simpleName}: ${t.message ?: "未知错误"}")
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
        ops: List<BatchOp>,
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
                        op.goneIsOk && result.httpStatus == 404 -> c = c.plusSkipped()
                        else -> {
                            c = c.plusFailed()
                            if (firstError.isEmpty()) {
                                firstError = resourceErrorText(result.errorCode, result.httpStatus, result.message)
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

    fun startDownloads(
        plans: List<DownloadPlan>,
        overwrite: Boolean,
        expectedPeerId: String? = null
    ) {
        if (expectedPeerId != null && expectedPeerId != peerId) {
            message = "目标手机已切换，已取消这次导入；请重新选择。"
            messageError = false
            return
        }
        val pid = peerId ?: return
        val c = client ?: return
        val skipped = plans.count {
            it.action == DownloadAction.SAME ||
                (it.action == DownloadAction.CONFLICT && !overwrite)
        }
        val ops = plans.mapNotNull { plan ->
            when (plan.action) {
                DownloadAction.NEW -> plan
                DownloadAction.CONFLICT -> if (overwrite) plan else null
                else -> null
            }
        }.map { plan ->
            val item = plan.item
            BatchOp(item.label) { onProgress ->
                if (item.cover) {
                    downloadCover(c, pid, item, plan, onProgress)
                } else {
                    downloadTrack(c, pid, item, plan, onProgress)
                }
            }
        }
        val unplayable = plans.count { plan ->
            (plan.action == DownloadAction.NEW ||
                (plan.action == DownloadAction.CONFLICT && overwrite)) &&
                !plan.item.cover &&
                !pcCanPreview(plan.item.track?.name ?: "")
        }
        startBatch(
            "导入到电脑",
            ops,
            preSkipped = skipped,
            completionSuffix = if (unplayable > 0) {
                "$unplayable 个音频已导入到电脑，但 PC 暂不支持试听（opus/m4a/aac 等）"
            } else {
                ""
            }
        ) {
            onNoiseChanged()
            refreshKey++
        }
    }

    fun prepareDownloads(items: List<DownloadItem>) {
        val pid = peerId ?: return
        if (busy) {
            message = "已有任务在进行，请等它结束"
            return
        }
        setBusy(true)
        taskLabel = "检查电脑上的同名文件"
        message = "正在检查电脑上的同名文件…"
        messageError = false
        scope.launch {
            try {
                val plans = withContext(Dispatchers.IO) {
                    items.map { planDownloadItem(localRoot, it) }
                }
                setBusy(false)
                if (pid != peerId) return@launch
                val invalid = plans.filter { it.action == DownloadAction.INVALID }
                val usable = plans.filter { it.action != DownloadAction.INVALID }
                if (invalid.isNotEmpty()) {
                    message = "已跳过：${invalid.take(3).joinToString("；") { "${it.item.label}（${it.note ?: "名称不合法"}）" }}"
                    messageError = false
                }
                val conflicts = usable.filter { it.action == DownloadAction.CONFLICT }
                if (conflicts.isNotEmpty()) {
                    pending = pending.copy(
                        peerId = pid,
                        downloads = usable,
                        confirm = null,
                        overwrite = false
                    )
                } else if (usable.isNotEmpty()) {
                    startDownloads(usable, overwrite = false, expectedPeerId = pid)
                } else if (invalid.isEmpty()) {
                    message = "没有可导入到电脑的文件"
                }
            } catch (e: CancellationException) {
                setBusy(false)
                throw e
            } catch (t: Throwable) {
                setBusy(false)
                message = "检查电脑上的同名文件失败：${t.javaClass.simpleName}: ${t.message ?: "未知错误"}"
                messageError = true
            }
        }
    }

    // ---------------- 删除 ----------------

    fun executeDelete(action: ConfirmAction, expectedPeerId: String? = null) {
        if (expectedPeerId != null && expectedPeerId != peerId) {
            message = "目标手机已切换，已取消这次删除；请重新确认。"
            messageError = false
            return
        }
        val pid = peerId ?: return
        val c = client ?: return
        val op = when (action) {
            is ConfirmAction.DeleteTrack -> BatchOp("删除 ${action.scene} / ${action.track}", goneIsOk = true) {
                c.deleteTrack(pid, action.scene, action.track)
            }
            is ConfirmAction.DeleteCover -> BatchOp("删除 ${action.scene} 的封面", goneIsOk = true) {
                c.deleteCover(pid, action.scene)
            }
            is ConfirmAction.DeleteScene -> BatchOp("删除场景 ${action.scene}", goneIsOk = true) {
                c.deleteScene(pid, action.scene)
            }
        }
        startBatch("删除", listOf(op)) { refreshKey++ }
    }

    // ---------------- 关闭 ----------------

    val closeGuard: () -> Unit = {
        if (busy) {
            message = "正在传输，请等当前任务结束（v1 不支持中途取消）"
            messageError = false
        } else {
            onClose()
        }
    }

    // 打开同步设置也是「离开本弹窗」：传输中必须和关闭按钮一样被拦下，
    // 否则后台批次继续跑、重开弹窗还能再起一批。
    val openSyncGuard: () -> Unit = {
        if (busy) {
            message = "正在传输，请等当前任务结束再打开同步设置"
            messageError = false
        } else {
            onOpenSync()
        }
    }

    val managementReady = probe is PhoneProbe.Ready
    // 确认卡开着时禁用背景操作，避免覆盖 pending 或叠出第二张卡。
    val confirming = pending.downloads != null || pending.confirm != null
    val closeFocus = remember { FocusRequester() }
    val lastCloseFocus = remember { FocusRequester() }

    DialogScrim(closeGuard, firstFocus = closeFocus, lastFocus = lastCloseFocus) {
        // 整个弹窗是 Box：确认卡作为底部 overlay，与主体同层，
        // 避免「绘制位置」与「命中区域」错位。
        Box(
            Modifier.widthIn(max = 760.dp).fillMaxWidth(0.94f).fillMaxHeight(0.88f)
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
                        Text("手机白噪音", style = AppType.title, color = Ink.ink)
                        Text(
                            "查看和管理手机上的场景；不会自动同步。",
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
                    Box(Modifier.weight(1f)) {
                        if (peers.isEmpty()) {
                            Text("还没有已配对的手机", style = AppType.meta, color = Ink.muted)
                        } else {
                            Row(
                                Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                peers.forEach { peer ->
                                    ToggleChip(
                                        peer.name.ifBlank { peer.deviceId },
                                        peer.deviceId == peerId,
                                        primary
                                    ) {
                                        if (!busy && !confirming && peer.deviceId != peerId) {
                                            peerId = peer.deviceId
                                            message = ""
                                        }
                                    }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    ResourceButton("刷新", false, enabled = !busy && !confirming && peerId != null) { refreshKey++ }
                    Spacer(Modifier.width(6.dp))
                    ResourceButton("同步设置", false, enabled = !busy && !confirming) { openSyncGuard() }
                }

                // 状态
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        Modifier.size(7.dp).clip(CircleShape).background(
                            when (probe) {
                                is PhoneProbe.Ready -> Ink.success
                                is PhoneProbe.Failed -> errorColor
                                is PhoneProbe.Unsupported -> Ink.warning
                                PhoneProbe.Loading -> Ink.faint
                            }
                        )
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = when (val p = probe) {
                            PhoneProbe.Loading -> if (loading) "正在连接手机…" else "等待选择手机"
                            is PhoneProbe.Ready -> "${p.capability.name} · ${p.capability.deviceId}" +
                                (p.capability.address?.takeIf { it.isNotBlank() }?.let { " · $it" } ?: "")
                            is PhoneProbe.Unsupported -> "${p.name}：手机端版本过旧，请升级"
                            is PhoneProbe.Failed -> p.text
                        },
                        style = AppType.micro,
                        color = if (probe is PhoneProbe.Failed) errorColor else Ink.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (syncStatus?.enabled == false) {
                    Text(
                        "同步已关闭：仍可手动导入/删除手机素材，但不会自动同步；若连接失败，请确认手机端同步服务已开启。",
                        style = AppType.micro,
                        color = Ink.warning,
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp)
                    )
                }

                Spacer(Modifier.height(8.dp))
                Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline.copy(alpha = 0.55f)))

                // 列表标题行
                Row(
                    Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("手机上的白噪音", style = AppType.section, color = Ink.ink)
                    Spacer(Modifier.width(8.dp))
                    Text("${scenes.size} 个场景", style = AppType.micro, color = Ink.faint)
                    Spacer(Modifier.weight(1f))
                    ResourceButton("从电脑发送", true, enabled = !busy && !confirming) { onSendFromPc() }
                }

                // 主体：唯一一个滚动容器
                Box(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 24.dp)) {
                    when {
                        peers.isEmpty() -> GuideCard(
                            title = "还没有已配对的手机",
                            body = "先到「同步 → 配对设备」配对手机，并确保手机和电脑在同一 Wi-Fi、手机端同步服务正在运行。",
                            action = "打开同步设置",
                            actionEnabled = !busy,
                            onAction = { openSyncGuard() }
                        )
                        probe is PhoneProbe.Unsupported -> GuideCard(
                            title = "手机端版本过旧",
                            body = "手机上的 Quipo 还不支持白噪音资源接口，请升级手机端后重试。",
                            action = "重试",
                            actionEnabled = !busy,
                            onAction = { refreshKey++ }
                        )
                        probe is PhoneProbe.Failed -> GuideCard(
                            title = "连接手机失败",
                            body = (probe as PhoneProbe.Failed).text,
                            action = "重试",
                            actionEnabled = !busy,
                            onAction = { refreshKey++ }
                        )
                        loading -> LoadingCard("正在读取手机资源…")
                        scenes.isEmpty() -> GuideCard(
                            title = "手机上还没有白噪音",
                            body = "可以从电脑发送场景到手机，或直接在手机端添加。",
                            action = "从电脑发送",
                            actionEnabled = !busy,
                            onAction = { onSendFromPc() },
                            secondary = "刷新",
                            onSecondary = { refreshKey++ }
                        )
                        else -> LazyColumn(
                            Modifier.fillMaxSize(),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(scenes, key = { it.name }) { scene ->
                                PhoneSceneCard(
                                    scene = scene,
                                    cover = covers[scene.name],
                                    enabled = managementReady && !busy && !confirming,
                                    expanded = scene.name in expandedScenes,
                                    onToggleDetails = {
                                        expandedScenes = if (scene.name in expandedScenes) {
                                            expandedScenes - scene.name
                                        } else {
                                            expandedScenes + scene.name
                                        }
                                    },
                                    onImportScene = {
                                        prepareDownloads(sceneDownloadItems(scene))
                                    },
                                    onSaveTrack = { track ->
                                        prepareDownloads(listOf(trackDownloadItem(scene, track)))
                                    },
                                    onDeleteTrack = { track ->
                                        pending = pending.copy(
                                            peerId = peerId,
                                            downloads = null,
                                            confirm = ConfirmAction.DeleteTrack(scene.name, track.name)
                                        )
                                    },
                                    onSaveCover = {
                                        prepareDownloads(listOf(coverDownloadItem(scene)))
                                    },
                                    onDeleteCover = {
                                        pending = pending.copy(
                                            peerId = peerId,
                                            downloads = null,
                                            confirm = ConfirmAction.DeleteCover(scene.name)
                                        )
                                    },
                                    onDeleteScene = {
                                        pending = pending.copy(
                                            peerId = peerId,
                                            downloads = null,
                                            confirm = ConfirmAction.DeleteScene(
                                                scene.name,
                                                scene.tracks.size,
                                                scene.cover.source == "local"
                                            )
                                        )
                                    }
                                )
                            }
                        }
                    }
                }

                // 进度 / 失败提示
                if (busy || counters.done > 0 || failureHint.isNotEmpty()) {
                    Box(Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 8.dp)) {
                        ProgressCard(
                            title = taskLabel.ifBlank { "任务" },
                            progress = progress,
                            counters = counters,
                            failureHint = failureHint,
                            busy = busy
                        )
                    }
                }

                // 底部
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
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
    ResourceButton(
        "关闭",
        false,
        modifier = Modifier.focusRequester(lastCloseFocus)
    ) { closeGuard() }
                }
            }

            // 底部 overlay：绘制与命中都在同一层，不受列表测量影响。
            Column(
                Modifier.align(Alignment.BottomCenter)
                    .padding(start = 24.dp, end = 24.dp, bottom = 70.dp)
                    .widthIn(max = 620.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                pending.downloads?.let { plans ->
                    DownloadConfirmCard(
                        plans = plans,
                        enabled = !busy,
                        onImport = { overwrite ->
                            val expectedPeer = pending.peerId
                            pending = pending.copy(downloads = null)
                            startDownloads(plans, overwrite, expectedPeer)
                        },
                        onCancel = { pending = pending.copy(downloads = null) }
                    )
                }
                pending.confirm?.let { action ->
                    ConfirmCard(
                        title = when (action) {
                            is ConfirmAction.DeleteTrack -> "删除音轨「${action.track}」？"
                            is ConfirmAction.DeleteCover -> "删除封面「${action.scene}」？"
                            is ConfirmAction.DeleteScene -> "删除场景「${action.scene}」？"
                        },
                        body = when (action) {
                            is ConfirmAction.DeleteTrack ->
                                "只删除手机上的这一条音轨；场景和封面保留。"
                            is ConfirmAction.DeleteCover ->
                                "只删除手机上的上传封面；APK 内置封面不受影响。"
                            is ConfirmAction.DeleteScene -> if (action.trackCount == 0 && !action.hasLocalCover) {
                                "将删除手机上的这个场景（APK 内置封面不受影响）。"
                            } else {
                                buildString {
                                    append("将同时删除 ")
                                    if (action.trackCount > 0) append("${action.trackCount} 条音轨")
                                    if (action.trackCount > 0 && action.hasLocalCover) append("和")
                                    if (action.hasLocalCover) append("手机上的上传封面")
                                    append("（APK 内置封面不受影响）。")
                                }
                            }
                        },
                        confirmText = "删除",
                        enabled = !busy,
                        onConfirm = {
                            val expectedPeer = pending.peerId
                            pending = pending.copy(confirm = null)
                            executeDelete(action, expectedPeer)
                        },
                        onCancel = { pending = pending.copy(confirm = null) }
                    )
                }
            }
        }
    }
}

// ---------------- 数据与任务 ----------------

private sealed interface PhoneProbe {
    data object Loading : PhoneProbe
    data class Ready(val capability: WhiteNoiseCapability) : PhoneProbe
    data class Unsupported(val name: String) : PhoneProbe
    data class Failed(val text: String) : PhoneProbe
}

private data class DownloadItem(
    val scene: String,
    val track: WhiteNoiseTrack?,
    val cover: Boolean,
    val remoteSha256: String?,
    val remoteSize: Long,
    val label: String
)

private data class DownloadPlan(
    val item: DownloadItem,
    val sceneDir: File?,
    val target: File?,
    val action: DownloadAction,
    val note: String? = null
)

private sealed interface ConfirmAction {
    data class DeleteTrack(val scene: String, val track: String) : ConfirmAction
    data class DeleteCover(val scene: String) : ConfirmAction
    data class DeleteScene(val scene: String, val trackCount: Int, val hasLocalCover: Boolean) : ConfirmAction
}

private class BatchOp(
    val label: String,
    val goneIsOk: Boolean = false,
    val execute: (onProgress: (Long, Long) -> Unit) -> ResourceResult<*>
)

/** 网络线程写、UI 线程读的进度快照；字段都是 volatile，读取不会阻塞上传。 */
private class BatchProgressHolder {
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

private fun trackDownloadItem(scene: WhiteNoiseScene, track: WhiteNoiseTrack) = DownloadItem(
    scene = scene.name,
    track = track,
    cover = false,
    remoteSha256 = track.sha256,
    remoteSize = track.size,
    label = "${scene.name} / ${track.name}"
)

private fun coverDownloadItem(scene: WhiteNoiseScene) = DownloadItem(
    scene = scene.name,
    track = null,
    cover = true,
    remoteSha256 = scene.cover.sha256,
    remoteSize = 0L,
    label = "${scene.name} / 封面"
)

private fun sceneDownloadItems(scene: WhiteNoiseScene): List<DownloadItem> =
    scene.tracks.map { trackDownloadItem(scene, it) } +
        if (scene.cover.source == "none") emptyList() else listOf(coverDownloadItem(scene))

/** 不访问网络：只检查本地落点/已有文件，决定新建、跳过还是冲突。 */
private fun planDownloadItem(root: File, item: DownloadItem): DownloadPlan {
    if (item.cover) {
        val dirMapping = mapLocalTarget(root, item.scene, "cover.tmp")
        if (dirMapping is TargetMapping.Rejected) {
            return DownloadPlan(item, null, null, DownloadAction.INVALID, dirMapping.reason)
        }
        val sceneDir = (dirMapping as TargetMapping.Ok).target.sceneDir
        val existingCover = sceneDir.takeIf { it.isDirectory }
            ?.listFiles()
            ?.firstOrNull { it.isFile && fileExtensionOf(it.name) in COVER_EXTENSIONS }
        val existing = existingCover?.let { localExistingOf(it) }
        val action = planDownload(item.remoteSha256, item.remoteSize, existing)
        return DownloadPlan(item, sceneDir, existingCover, action)
    }

    val track = item.track
        ?: return DownloadPlan(item, null, null, DownloadAction.INVALID, "音轨信息缺失")
    val mapping = mapLocalTarget(root, item.scene, track.name)
    if (mapping is TargetMapping.Rejected) {
        return DownloadPlan(item, null, null, DownloadAction.INVALID, mapping.reason)
    }
    val mapped = (mapping as TargetMapping.Ok).target
    val existingFile = findExistingIgnoreCase(mapped.sceneDir, mapped.fileName)
    val existing = existingFile?.let { localExistingOf(it) }
    val action = planDownload(track.sha256, track.size, existing)
    return DownloadPlan(item, mapped.sceneDir, existingFile ?: mapped.file, action)
}

private fun downloadTrack(
    client: WhiteNoiseResourceClient,
    peerId: String,
    item: DownloadItem,
    plan: DownloadPlan,
    onProgress: (Long, Long) -> Unit
): ResourceResult<*> {
    val track = item.track ?: return ResourceResult<Unit>(ok = false, message = "音轨信息缺失")
    val target = plan.target ?: return ResourceResult<Unit>(ok = false, message = "本地落点无效")
    target.parentFile?.mkdirs()
    val temp = File(target.parentFile, ".${target.name}.part-${System.nanoTime()}")
    return try {
        val result = client.getTrack(peerId, item.scene, track.name, temp, onProgress)
        val data = result.data
        if (!result.ok || data == null) {
            temp.delete()
            return result
        }
        if (data.size != track.size || !data.sha256.equals(track.sha256, ignoreCase = true)) {
            temp.delete()
            return ResourceResult<Unit>(
                ok = false,
                message = "保存校验失败：大小/SHA 与手机列表不一致"
            )
        }
        val placeError = placeDownloadedFile(
            temp,
            target,
            overwrite = plan.action == DownloadAction.CONFLICT
        )
        if (placeError != null) {
            temp.delete()
            ResourceResult<Unit>(ok = false, message = placeError)
        } else {
            result
        }
    } catch (t: Throwable) {
        temp.delete()
        ResourceResult<Unit>(ok = false, message = "${t.javaClass.simpleName}: ${t.message ?: "保存失败"}")
    }
}

private fun downloadCover(
    client: WhiteNoiseResourceClient,
    peerId: String,
    item: DownloadItem,
    plan: DownloadPlan,
    onProgress: (Long, Long) -> Unit
): ResourceResult<*> {
    val sceneDir = plan.sceneDir
        ?: return ResourceResult<Unit>(ok = false, message = "本地场景目录无效")
    sceneDir.mkdirs()
    val temp = File(sceneDir, ".cover.part-${System.nanoTime()}")
    return try {
        val result = client.getCover(peerId, item.scene, temp, onProgress)
        if (!result.ok || !temp.isFile) {
            temp.delete()
            return result
        }
        val ext = detectImageExtension(readHead(temp))
            ?: run {
                temp.delete()
                return ResourceResult<Unit>(ok = false, message = "无法识别封面格式（只支持 jpg/png/webp）")
            }
        // 始终用实际内容对应的扩展名，不能沿用旧封面的文件名（旧 cover.png 可能装的是 JPEG）。
        val target = coverTargetFile(sceneDir, ext)
        val placeError = placeDownloadedFile(
            temp,
            target,
            overwrite = plan.action == DownloadAction.CONFLICT
        )
        if (placeError != null) {
            temp.delete()
            ResourceResult<Unit>(ok = false, message = placeError)
        } else {
            // 成功后清掉同目录其它封面，避免 loadNoiseScenes 还取到旧图。
            removeOtherCoverFiles(sceneDir, target)
            result
        }
    } catch (t: Throwable) {
        temp.delete()
        ResourceResult<Unit>(ok = false, message = "${t.javaClass.simpleName}: ${t.message ?: "保存失败"}")
    }
}

// ---------------- 小部件 ----------------

/** 次要文字动作：不占按钮底色，避免与主按钮争抢视觉重心。 */
@Composable
private fun TextAction(
    text: String,
    enabled: Boolean = true,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        Modifier.clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            style = AppType.meta,
            color = when {
                !enabled -> Ink.faint
                danger -> MaterialTheme.colorScheme.error
                else -> Ink.muted
            }
        )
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
private fun MiniButton(
    text: String,
    enabled: Boolean = true,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        Modifier.clip(RoundedCornerShape(8.dp))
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
private fun GuideCard(
    title: String,
    body: String,
    action: String? = null,
    actionEnabled: Boolean = true,
    onAction: (() -> Unit)? = null,
    secondary: String? = null,
    onSecondary: (() -> Unit)? = null
) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .padding(16.dp)
    ) {
        Text(title, style = AppType.section, color = Ink.ink)
        Spacer(Modifier.height(4.dp))
        Text(body, style = AppType.meta, color = Ink.muted)
        if ((action != null && onAction != null) || (secondary != null && onSecondary != null)) {
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (action != null && onAction != null) {
                    ResourceButton(action, true, actionEnabled, onClick = onAction)
                }
                if (secondary != null && onSecondary != null) {
                    ResourceButton(secondary, false, actionEnabled, onClick = onSecondary)
                }
            }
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
private fun PhoneSceneCard(
    scene: WhiteNoiseScene,
    cover: ImageBitmap?,
    enabled: Boolean,
    expanded: Boolean,
    onToggleDetails: () -> Unit,
    onImportScene: () -> Unit,
    onSaveTrack: (WhiteNoiseTrack) -> Unit,
    onDeleteTrack: (WhiteNoiseTrack) -> Unit,
    onSaveCover: () -> Unit,
    onDeleteCover: () -> Unit,
    onDeleteScene: () -> Unit
) {
    val totalSize = scene.tracks.sumOf { it.size }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .padding(12.dp)
    ) {
        // 信息在左、操作在右并垂直居中；主按钮固定在整组最右侧作锚点，
        // 「详情 / 删除场景」弱化为文字按钮，避免右下角大小按钮堆叠导致重心偏移。
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(56.dp).clip(RoundedCornerShape(12.dp))
                    .background(Ink.surfaceHover),
                contentAlignment = Alignment.Center
            ) {
                if (cover != null) {
                    Image(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else {
                    Text("♪", style = AppType.section, color = Ink.faint)
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    scene.name,
                    style = AppType.body,
                    color = Ink.ink,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    "${scene.tracks.size} 首 · ${formatBytes(totalSize)} · ${coverSourceLabel(scene.cover.source)}",
                    style = AppType.micro,
                    color = Ink.faint
                )
            }
            Spacer(Modifier.width(10.dp))
            TextAction(if (expanded) "收起" else "详情", enabled, onClick = onToggleDetails)
            Spacer(Modifier.width(2.dp))
            TextAction("删除场景", enabled, danger = true, onClick = onDeleteScene)
            Spacer(Modifier.width(8.dp))
            ResourceButton("导入到电脑", true, enabled, onClick = onImportScene)
        }

        if (expanded) {
            Spacer(Modifier.height(8.dp))
            Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline.copy(alpha = 0.55f)))
            Spacer(Modifier.height(6.dp))
            scene.tracks.forEach { track ->
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        track.name,
                        style = AppType.meta,
                        color = Ink.ink,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        formatBytes(track.size),
                        style = AppType.micro,
                        color = Ink.faint,
                        modifier = Modifier.width(60.dp)
                    )
                    Spacer(Modifier.width(5.dp))
                    MiniButton("保存音轨", enabled) { onSaveTrack(track) }
                    Spacer(Modifier.width(5.dp))
                    MiniButton("删除音轨", enabled, danger = true) { onDeleteTrack(track) }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "封面：${coverSourceLabel(scene.cover.source)}" +
                        (scene.cover.name?.let { " · $it" } ?: ""),
                    style = AppType.micro,
                    color = Ink.faint,
                    modifier = Modifier.weight(1f)
                )
                MiniButton("保存封面", enabled && scene.cover.source != "none") { onSaveCover() }
                if (scene.cover.source == "local") {
                    Spacer(Modifier.width(5.dp))
                    MiniButton("删除封面", enabled, danger = true) { onDeleteCover() }
                }
            }
            if (scene.tracks.any { !pcCanPreview(it.name) }) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "PC 暂不支持试听的格式（opus/m4a/aac 等）可保存，但播放列表可能不显示",
                    style = AppType.micro,
                    color = Ink.warning
                )
            }
        }
    }
}

private fun coverSourceLabel(source: String): String = when (source) {
    "local" -> "手机本地封面"
    "asset" -> "内置封面"
    else -> "无封面"
}

@Composable
private fun DownloadConfirmCard(
    plans: List<DownloadPlan>,
    enabled: Boolean,
    onImport: (overwrite: Boolean) -> Unit,
    onCancel: () -> Unit
) {
    val conflicts = plans.filter { it.action == DownloadAction.CONFLICT }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .border(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
            .padding(14.dp)
    ) {
        Text("电脑已有 ${conflicts.size} 个同名文件", style = AppType.section, color = Ink.ink)
        Spacer(Modifier.height(4.dp))
        Text(
            conflicts.take(4).joinToString("、") { it.item.label } +
                if (conflicts.size > 4) " 等" else "",
            style = AppType.micro,
            color = Ink.muted,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "默认跳过，不会静默覆盖你的文件；如果这些场景正在播放，覆盖可能失败，请先停止播放。",
            style = AppType.micro,
            color = Ink.faint
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ResourceButton("覆盖并导入", true, enabled) { onImport(true) }
            ResourceButton("跳过重名并导入", false, enabled) { onImport(false) }
            ResourceButton("取消", false, enabled, onClick = onCancel)
        }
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
            .border(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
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
                        if (enabled) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.error.copy(alpha = 0.45f)
                        }
                    )
                    .clickable(enabled = enabled, onClick = onConfirm).padding(horizontal = 12.dp),
                contentAlignment = Alignment.Center
            ) { Text(confirmText, style = AppType.meta, color = Color.White) }
            ResourceButton("取消", false, enabled = enabled, onClick = onCancel)
        }
    }
}
