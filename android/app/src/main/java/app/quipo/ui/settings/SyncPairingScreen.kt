package app.quipo.ui.settings

import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlin.math.roundToInt
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.data.SyncPrefs
import app.quipo.sync.LanSync
import app.quipo.sync.SyncResult
import app.quipo.ui.theme.Space
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 配对页。
 *
 * 交互刻意做成"先发现、点设备、再输码"：
 * 配对码只负责确认身份，不需要用户先把码存起来——
 * 之前那种"先填码再点配对"的设计，码两分钟就过期，等于什么都没做。
 */
@Composable
fun SyncPairingScreen(
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val wide = LocalConfiguration.current.screenWidthDp >= 720

    var myCode by remember { mutableStateOf(SyncPrefs.currentPairCode(context)) }
    var remainSeconds by remember { mutableIntStateOf(0) }
    var scanning by remember { mutableStateOf(true) }
    var peers by remember { mutableStateOf<List<LanSync.Peer>>(emptyList()) }
    var statusText by remember { mutableStateOf("正在搜索…") }
    var sessionKey by remember { mutableIntStateOf(0) }
    var hint by remember { mutableStateOf<String?>(null) }
    var pairingPeer by remember { mutableStateOf<LanSync.Peer?>(null) }
    var manualAddress by remember { mutableStateOf("") }
    var manualCode by remember { mutableStateOf("") }
    var refreshTick by remember { mutableIntStateOf(0) }
    // 本机「能不能被连/被搜到」：以前失败是静默的，用户只能看到"搜不到"
    var servingText by remember { mutableStateOf<String?>(null) }
    // 全局「启用同步」总开关：没开时配对页仍可配对/手动同步，但不会自动同步，页面上要说明
    var syncEnabled by remember { mutableStateOf(SyncPrefs.enabled(context)) }
    val lan = remember { LanSync.shared(context) }

    /*
     * 配对页在前台期间持有局域网服务（即使全局「启用同步」没开）：监听端口 + 广播 mDNS。
     * 否则 4 秒定时循环会因总开关关闭而停掉服务，表现为「本机 UI 显示在广播，但对方搜不到、
     * 也连不回来」——A 能连 B、B 不能连 A 的常见来源。退出页面/退后台立刻释放。
     */
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        fun refreshServing() {
            val active = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            lan.setPairingHold(active)
            syncEnabled = SyncPrefs.enabled(context)
            if (!active) {
                servingText = null
                return
            }
            scope.launch {
                val status = withContext(Dispatchers.IO) { lan.ensureServing() }
                servingText = when {
                    status.problem != null -> status.problem
                    status.address != null -> "本机已在广播（${status.address}），对方应该能搜到"
                    else -> "本机已在广播，等待对方发现"
                }
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> refreshServing()
                Lifecycle.Event.ON_STOP -> {
                    lan.setPairingHold(false)
                    servingText = null
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            refreshServing()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            lan.setPairingHold(false)
        }
    }

    // 配对可能是对方发起的，本页必须自己轮询，否则会一直显示"没有配对设备"
    // 地址也放进 state：对方配对请求先落 secret 再落 addr，或 /sync 补学地址后，
    // 只轮询 secret 列表会因 List 内容不变而不重组，「同步」按钮会一直停在「待连接」。
    var pairedPeers by remember { mutableStateOf(readPairedPeers(context)) }
    LaunchedEffect(refreshTick) {
        while (true) {
            pairedPeers = readPairedPeers(context)
            delay(1500)
        }
    }

    // 配对码剩余时间
    LaunchedEffect(myCode) {
        while (true) {
            val left = SyncPrefs.pairCodeRemainingSeconds(context)
            remainSeconds = left
            if (left <= 0) {
                myCode = null
                break
            }
            delay(1000)
        }
    }

    // 页面一打开就持续搜索，离开时停止
    DisposableEffect(sessionKey) {
        val session = lan.DiscoverySession(
            onPeer = { peer ->
                peers = (peers.filter { it.deviceId != peer.deviceId } + peer)
                    .sortedBy { it.deviceId }
                scanning = false
                statusText = "找到 ${peers.size} 台设备"
            },
            onStatus = { statusText = it }
        )
        session.start()
        onDispose { session.stop() }
    }

    fun restartSearch() {
        peers = emptyList()
        scanning = true
        statusText = "正在搜索…"
        sessionKey++
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.s, end = Space.pageGutter, top = Space.pageTop),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Text(
                text = "配对设备",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (wide) 200.dp else Space.pageGutter)
        ) {
            // ---- 我的配对码 ----
            SettingsGroup {
                Column(Modifier.padding(Space.m)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = "我的配对码",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "对方配对时输入这 6 位数字",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Button(onClick = {
                            myCode = SyncPrefs.newPairCode(context)
                            hint = null
                        }) {
                            Text(if (myCode == null) "生成" else "换一个")
                        }
                    }
                    Spacer(Modifier.height(Space.m))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // 码本身用一组；没生成时画两组短横杠，组间距用手动 Spacer 控制，
                        // 避免"字间距 + 空格"把占位符拉得比真码还宽
                        val codeStyle = MaterialTheme.typography.displaySmall.copy(
                            fontSize = if (wide) 42.sp else 32.sp,
                            letterSpacing = if (wide) 4.sp else 2.sp
                        )
                        val codeColor = if (myCode == null) {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        } else {
                            MaterialTheme.colorScheme.primary
                        }
                        if (myCode == null) {
                            Text(text = "— — —", style = codeStyle, color = codeColor)
                            Spacer(Modifier.width(if (wide) 28.dp else 18.dp))
                            Text(text = "— — —", style = codeStyle, color = codeColor)
                        } else {
                            Text(
                                text = myCode!!.chunked(3).joinToString("  "),
                                style = codeStyle,
                                color = codeColor
                            )
                        }
                        Spacer(Modifier.width(Space.m))
                        if (myCode != null && remainSeconds > 0) {
                            Text(
                                text = "%d:%02d".format(remainSeconds / 60, remainSeconds % 60),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Spacer(Modifier.height(Space.xxs))
                    Text(
                        text = "本机 ${SyncPrefs.deviceId(context)} · ${SyncPrefs.deviceName(context)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // ---- 附近设备 ----
            SectionHeader("附近设备")
            SettingsGroup {
                Column(Modifier.padding(Space.m)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(onClick = { restartSearch() }) {
                            if (scanning) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                Spacer(Modifier.width(10.dp))
                            }
                            Text(if (scanning) "搜索中…" else "重新搜索")
                        }
                        Spacer(Modifier.width(Space.s))
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    servingText?.let {
                        Spacer(Modifier.height(Space.xxs))
                        Text(
                            text = it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!syncEnabled) {
                        Spacer(Modifier.height(Space.xxs))
                        Text(
                            text = "同步总开关未启用：仍可发现、配对和手动同步；要自动同步请返回上一页打开「启用同步」。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }

                    if (peers.isEmpty()) {
                        Spacer(Modifier.height(Space.s))
                        Text(
                            text = "一直没搜到？路由器可能开了 AP 隔离，或者对方没开同步。" +
                                "也可以直接用下面的「按地址配对」，不需要发现。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        peers.forEach { peer ->
                            Spacer(Modifier.height(Space.s))
                            PeerRow(
                                title = peer.deviceId,
                                subtitle = "${peer.host}:${peer.port}" +
                                    if (peer.paired) " · 已配对" else "",
                                actionLabel = if (peer.paired) "重新配对" else "配对",
                                onClick = {
                                    pairingPeer = peer
                                    manualCode = ""
                                }
                            )
                        }
                    }
                }
            }

            // ---- 手动地址 ----
            SectionHeader("按地址配对")
            SettingsGroup {
                Column(Modifier.padding(Space.m)) {
                    Text(
                        text = "模拟器、跨网段、或者搜不到设备时用。填对方的「IP:端口」，再输它的配对码。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(Space.s))
                    OutlinedTextField(
                        value = manualAddress,
                        onValueChange = { manualAddress = it.trim() },
                        singleLine = true,
                        label = { Text("IP:端口") },
                        placeholder = { Text("192.168.1.106:45871") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(Space.xs))
                    OutlinedTextField(
                        value = manualCode,
                        onValueChange = { manualCode = it.filter { c -> c.isDigit() }.take(6) },
                        singleLine = true,
                        label = { Text("对方的配对码") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(Space.s))
                    Button(
                        onClick = {
                            val host = manualAddress.substringBefore(":")
                            val port = manualAddress.substringAfter(":", "45871").toIntOrNull() ?: 45871
                            if (host.isBlank() || manualCode.length != 6) {
                                hint = "请填完整地址和 6 位配对码"
                                return@Button
                            }
                            pairingPeer = LanSync.Peer(
                                deviceId = "",
                                name = "手动地址",
                                host = host,
                                port = port,
                                paired = false
                            )
                        },
                        enabled = manualAddress.isNotBlank() && manualCode.length == 6
                    ) { Text("配对") }
                }
            }

            // ---- 已配对 ----
            if (pairedPeers.isNotEmpty()) {
                SectionHeader("已配对设备")
                Text(
                    text = "点一下同步 · 右滑可解除配对",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = Space.xs, bottom = Space.xxs)
                )
                SettingsGroup {
                    Column(Modifier.padding(Space.m)) {
                        pairedPeers.forEachIndexed { index, row ->
                            if (index > 0) Spacer(Modifier.height(Space.s))
                            val address = row.address
                            key(row.id) {
                            SwipeRemoveRow(onRemove = {
                                SyncPrefs.removePeer(context, row.id)
                                pairedPeers = readPairedPeers(context)
                                hint = "已解除与 ${row.id} 的配对"
                            }) {
                            PeerRow(
                                title = row.id,
                                subtitle = address ?: "对方发起 · 等它同步即可",
                                actionLabel = if (address == null) "待连接" else "同步",
                                enabled = address != null,
                                onClick = {
                                    if (address == null) return@PeerRow
                                hint = "同步中…"
                                scope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val (host, port) = LanSync.parseAddress(address)
                                                ?: return@runCatching null
                                            lan.syncWithAddress(host, port, row.id)
                                        }.getOrNull()
                                    }
                                        if (result == null) {
                                            hint = "同步失败：连不上对方"
                                            return@launch
                                        }
                                        hint = when {
                                            result.ok && result.applied == 0 -> "同步完成，没有新数据"
                                            result.ok -> "同步完成，应用 ${result.applied} 条"
                                            result.status == SyncResult.Status.UNPAIRED ||
                                                result.status == SyncResult.Status.PEER_CHANGED -> {
                                                // 旧配对已经没用，清掉并引导重新配对
                                                SyncPrefs.removePeer(context, row.id)
                                                pairedPeers = readPairedPeers(context)
                                                "${result.message}（已清除这条旧配对）"
                                            }

                                            else -> "同步失败：${result.message ?: "未知原因"}"
                                        }
                                    }
                                }
                            )
                            }
                            }
                        }
                    }
                }
            }

            hint?.let {
                Spacer(Modifier.height(Space.s))
                Text(
                    text = it,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(Modifier.height(Space.listBottom))
        }
    }

    // ---- 输码对话框 ----
    pairingPeer?.let { peer ->
        var inputCode by remember(peer) { mutableStateOf(manualCode) }
        var working by remember(peer) { mutableStateOf(false) }
        var error by remember(peer) { mutableStateOf<String?>(null) }

        AlertDialog(
            onDismissRequest = { if (!working) pairingPeer = null },
            title = { Text("输入对方的配对码") },
            text = {
                Column {
                    Text(
                        text = if (peer.deviceId.isBlank()) peer.host + ":" + peer.port else peer.deviceId,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(Space.s))
                    OutlinedTextField(
                        value = inputCode,
                        onValueChange = { inputCode = it.filter { c -> c.isDigit() }.take(6) },
                        singleLine = true,
                        label = { Text("6 位数字") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        isError = error != null,
                        modifier = Modifier.fillMaxWidth()
                    )
                    error?.let {
                        Spacer(Modifier.height(Space.xs))
                        Text(
                            text = it,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = inputCode.length == 6 && !working,
                    onClick = {
                        working = true
                        scope.launch {
                            val outcome = withContext(Dispatchers.IO) {
                                runCatching {
                                    lan.pairWithAddress(peer.host, peer.port, inputCode)
                                }
                            }
                            working = false
                            val result = outcome.getOrNull()
                            if (result != null) {
                                pairingPeer = null
                                manualCode = ""
                                refreshTick++
                                hint = "已和 ${result.first} 配对，正在同步…"
                                // 配对完立刻同一次，密钥对不上/地址不通马上就能看到
                                val synced = withContext(Dispatchers.IO) {
                                    runCatching {
                                        lan.syncWithAddress(peer.host, peer.port, result.first)
                                    }.getOrNull()
                                }
                                hint = when {
                                    synced == null -> "已配对，但同步连不上：检查两台设备是否在同一 Wi-Fi"
                                    synced.ok && synced.applied == 0 -> "已和 ${result.first} 配对，没有新数据"
                                    synced.ok -> "已和 ${result.first} 配对，同步了 ${synced.applied} 条"
                                    else -> "已配对，但同步失败：${synced.message}"
                                }
                            } else {
                                val reason = outcome.exceptionOrNull()?.message.orEmpty()
                                error = if (reason.isNotBlank()) "配对失败：$reason"
                                else "配对失败：连不上对方"
                            }
                        }
                    }
                ) { Text(if (working) "配对中…" else "配对") }
            },
            dismissButton = {
                TextButton(onClick = { pairingPeer = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun PeerRow(
    title: String,
    subtitle: String,
    actionLabel: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.width(12.dp))
            Text(
                text = actionLabel,
                style = MaterialTheme.typography.labelLarge,
                color = if (enabled) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * 右滑删除一行，和日程页的删除手势保持一致：
 * 拖动时露出红色「解除配对」，超过行宽 30% 松手即生效，不足则回弹。
 */
@Composable
private fun SwipeRemoveRow(
    modifier: Modifier = Modifier,
    onRemove: () -> Unit,
    content: @Composable () -> Unit
) {
    var offsetX by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val maxDrag = with(density) { 104.dp.toPx() }

    BoxWithConstraints(modifier) {
        // 行越宽 30% 越难达到；宽屏/平板上 30% 会超过 maxDrag（104dp），导致永远滑不到阈值，
        // 所以阈值同时受 maxDrag 约束，保证任何屏宽都能滑掉。
        val threshold = minOf(constraints.maxWidth * 0.3f, maxDrag * 0.7f)

        // 松手后平滑回弹；只能以 dragging 为 key，否则动画每帧重启
        LaunchedEffect(dragging) {
            if (!dragging && offsetX != 0f) {
                val anim = Animatable(offsetX)
                anim.animateTo(0f, tween(180)) { offsetX = value }
                offsetX = 0f
            }
        }

        if (offsetX > 1f) {
            Box(
                Modifier
                    .matchParentSize()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(start = Space.l),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    text = "解除配对",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }

        Box(
            Modifier
                .offset { IntOffset(offsetX.roundToInt(), 0) }
                .pointerInput(threshold) {
                    detectHorizontalDragGestures(
                        onDragStart = { dragging = true },
                        onDragEnd = {
                            if (offsetX > threshold) {
                                // 先归位再回调：即使这行因为列表刷新暂时还在，也不会保持被滑开的状态
                                offsetX = 0f
                                onRemove()
                            }
                            dragging = false
                        },
                        onDragCancel = { dragging = false },
                        onHorizontalDrag = { change, dragAmount ->
                            change.consume()
                            offsetX = (offsetX + dragAmount).coerceIn(0f, maxDrag)
                        }
                    )
                }
        ) { content() }
    }
}

/** 配对页展示的一行：设备号 + 保存的可达地址（地址可能稍后才由配对请求/同步补上）。 */
private data class PairedPeerUi(val id: String, val address: String?)

private fun readPairedPeers(context: Context): List<PairedPeerUi> =
    SyncPrefs.pairedPeers(context).map { id -> PairedPeerUi(id, SyncPrefs.peerAddress(context, id)) }
