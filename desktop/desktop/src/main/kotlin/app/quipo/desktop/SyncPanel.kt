package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ScrollState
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.quipo.core.Store
import app.quipo.sync.engine.SyncManager
import app.quipo.sync.engine.SyncScopes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 独立的「同步」设置页（参考 Android 的同步选项 / 配对设备两页）。
 *
 * 只通过 [SyncManager] 门面操作：开关、同步范围、共享目录、配对码、按地址配对、
 * 已配对设备、立即同步和最近结果都在这里；设置页本身不再散落 bundle 按钮。
 */
@Composable
fun SyncDialog(
    manager: SyncManager,
    store: Store,
    onChanged: () -> Unit,
    onClose: () -> Unit
) {
    var status by remember { mutableStateOf(manager.status().copy(pairCodeRemainingMs = 0)) }
    var tab by remember { mutableStateOf(0) }
    val optionsScroll = rememberScrollState()
    val pairingScroll = rememberScrollState()
    var message by remember { mutableStateOf("") }
    var sharedDirText by remember { mutableStateOf(status.sharedDir) }
    var deviceNameText by remember { mutableStateOf(status.deviceName) }
    var pairAddress by remember { mutableStateOf("") }
    var pairCodeInput by remember { mutableStateOf("") }
    var showBundleTools by remember { mutableStateOf(false) }
    var awaitingSync by remember { mutableStateOf(false) }
    var syncBaseAt by remember { mutableStateOf(0L) }
    var syncBaseErr by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        while (true) {
            // 状态读取放到 IO：manager.status() 会读 SQLite/peer 文件，不能阻塞 Compose UI 线程
            val s = withContext(Dispatchers.IO) { manager.status() }
            // 倒计时由配对页的局部 ticker 负责，这里不把会每 400ms 变化的 remaining 放进整页状态，
            // 否则整页（含滚动区）会每 400ms 重组一次，滚轮就会感觉发涩/不跟手。
            status = s.copy(pairCodeRemainingMs = 0)
            if (awaitingSync && !s.syncing) {
                // 同步线程可能很快跑完（两次轮询之间）：用最后同步时间/错误的变化判断已结束
                if (s.lastSyncAt != syncBaseAt || s.lastError != syncBaseErr) {
                    awaitingSync = false
                    if (message.startsWith("正在")) message = ""
                }
            }
            delay(500)
        }
    }

    val primary = MaterialTheme.colorScheme.primary
    val error = MaterialTheme.colorScheme.error
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    fun refreshStatus() {
        status = manager.status().copy(pairCodeRemainingMs = 0)
    }

    fun triggerSync(waitingText: String = "正在同步…") {
        if (!status.enabled) {
            message = "同步已关闭，请先启用"
            return
        }
        syncBaseAt = status.lastSyncAt
        syncBaseErr = status.lastError
        awaitingSync = true
        message = waitingText
        manager.triggerSync()
    }

    val closeFocus = remember { FocusRequester() }
    val syncFocus = remember { FocusRequester() }
    DialogScrim(onClose, firstFocus = closeFocus, lastFocus = syncFocus) {
        Column(
            Modifier.width(780.dp).fillMaxHeight(0.92f)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(24.dp))
                // 滚轮在弹窗任意位置都滚当前页；步长比系统默认小，页面只溢出一点时不会一滚到底
                .wheelScroll(if (tab == 0) optionsScroll else pairingScroll)
        ) {
            // 标题 + 页签
            Row(
                Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, top = 18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("同步", style = AppType.title, color = Ink.ink)
                Spacer(Modifier.width(18.dp))
                ToggleChip("同步选项", tab == 0, primary) { tab = 0 }
                Spacer(Modifier.width(8.dp))
                ToggleChip("配对设备", tab == 1, primary) { tab = 1 }
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.size(30.dp).clip(RoundedCornerShape(9.dp))
                        .focusRequester(closeFocus)
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center
                ) { Text("✕", style = AppType.meta, color = Ink.muted) }
            }

            // 状态条
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier.size(7.dp).clip(CircleShape)
                        .background(
                            when {
                                !status.enabled -> Ink.faint
                                status.lastError.isNotBlank() -> error
                                status.serverRunning || status.enabled -> primary
                                else -> Ink.faint
                            }
                        )
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    "${status.deviceName} · ${status.deviceId}" +
                        if (status.serverRunning) " · 局域网 :${status.port}" + if (status.mdnsRunning) " · mDNS" else ""
                        else " · 局域网未监听",
                    style = AppType.micro,
                    color = Ink.muted
                )
                Spacer(Modifier.weight(1f))
                Text(
                    when {
                        !status.enabled -> "同步已关闭"
                        status.syncing -> "同步中…"
                        status.lastSyncAt > 0 -> "上次 ${timeFormat.format(Date(status.lastSyncAt))}"
                        else -> "尚未同步"
                    },
                    style = AppType.micro,
                    color = Ink.faint
                )
            }

            // 内容
            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    Modifier.fillMaxSize().verticalScroll(if (tab == 0) optionsScroll else pairingScroll, enabled = false)
                        .padding(horizontal = 24.dp, vertical = 6.dp)
                ) {
                    if (tab == 0) {
                        SyncOptionsTab(
                            manager = manager,
                            status = status,
                            sharedDirText = sharedDirText,
                            onSharedDirText = { sharedDirText = it },
                            showBundleTools = showBundleTools,
                            onToggleBundleTools = { showBundleTools = !showBundleTools },
                            store = store,
                            onChanged = onChanged,
                            onStatus = {
                                refreshStatus()
                                message = it
                            },
                            onMessage = { message = it }
                        )
                    } else {
                        PairingTab(
                            manager = manager,
                            status = status,
                            deviceNameText = deviceNameText,
                            onDeviceNameText = { deviceNameText = it },
                            pairAddress = pairAddress,
                            onPairAddress = { pairAddress = it },
                            pairCodeInput = pairCodeInput,
                            onPairCodeInput = { pairCodeInput = it },
                            onSync = { triggerSync("正在与已配对设备同步…") },
                            onStatus = {
                                refreshStatus()
                                message = it
                            }
                        )
                    }
                    Spacer(Modifier.height(14.dp))
                }
            }

            // 底部
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    message.ifBlank {
                        when {
                            status.lastError.isNotBlank() -> status.lastError
                            status.lastMessage.isNotBlank() -> "最近结果：${status.lastMessage}"
                            else -> ""
                        }
                    },
                    style = AppType.micro,
                    color = when {
                        message.startsWith("失败") || (message.isBlank() && status.lastError.isNotBlank()) -> error
                        else -> Ink.muted
                    },
                    maxLines = 2,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(10.dp))
                ActionButton("关闭", false, onClose)
                Spacer(Modifier.width(8.dp))
                ActionButton("立即同步", true, modifier = Modifier.focusRequester(syncFocus)) {
                    triggerSync()
                }
            }
        }
    }
}

@Composable
private fun SyncOptionsTab(
    manager: SyncManager,
    status: SyncManager.Status,
    sharedDirText: String,
    onSharedDirText: (String) -> Unit,
    showBundleTools: Boolean,
    onToggleBundleTools: () -> Unit,
    store: Store,
    onChanged: () -> Unit,
    onStatus: (String) -> Unit,
    onMessage: (String) -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary

    SectionTitle("同步开关")
    CardBox {
        SyncSwitchRow(
            title = "启用同步",
            subtitle = "关闭时不参与任何交换；开启后会写共享目录，并在所有网卡监听 45871（仅用于可信局域网）",
            checked = status.enabled,
            onChange = { on ->
                manager.setEnabled(on)
                onStatus(if (on) "同步已启用" else "同步已关闭")
            }
        )
        DividerLine()
        SyncSwitchRow(
            title = "自动同步",
            subtitle = "启动后约 1 秒先跑一轮，之后每 15 秒做一轮完整同步：共享目录 + 已配对设备",
            checked = status.autoSync,
            enabled = status.enabled,
            onChange = { on ->
                manager.setAutoSync(on)
                onStatus(if (on) "已开启自动同步" else "已关闭自动同步")
            }
        )
        DividerLine()
        SyncSwitchRow(
            title = "即时同步",
            subtitle = "本机改动约 0.7s、收到其它设备改动约 0.2s 后即时发送/转发给已配对设备（仅局域网，不读共享目录）；失败等下一轮/对端来拉",
            checked = status.instantSync,
            enabled = status.enabled && status.autoSync,
            onChange = { on ->
                manager.setInstantSync(on)
                onStatus(if (on) "已开启即时同步" else "已关闭即时同步")
            }
        )
        DividerLine()
        SyncSwitchRow(
            title = "局域网监听",
            subtitle = "允许手机通过局域网配对与同步（端口 45871）；关闭后仍可用共享目录",
            checked = status.lanEnabled,
            enabled = status.enabled,
            onChange = { on ->
                manager.setLanEnabled(on)
                onStatus(if (on) "局域网监听已开启" else "局域网监听已关闭")
            }
        )
    }

    SectionTitle("同步哪些内容")
    CardBox {
        ScopeRow("日程与清单", SyncScopes.TASKS, status, manager, onStatus)
        DividerLine()
        ScopeRow("习惯与打卡", SyncScopes.HABITS, status, manager, onStatus)
        DividerLine()
        ScopeRow("备忘录", SyncScopes.MEMOS, status, manager, onStatus)
        DividerLine()
        ScopeRow("课表与课程", SyncScopes.COURSES, status, manager, onStatus)
    }

    SectionTitle("共享目录")
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .padding(horizontal = 16.dp, vertical = 14.dp)
    ) {
        Text(
            "把这个目录用网盘 / 共享文件夹同步到另一台设备，双方就会交换 *\\.zip 包；目录里只认 .zip，忽略临时文件。",
            style = AppType.micro,
            color = Ink.muted
        )
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppTextField(
                value = sharedDirText,
                onValueChange = onSharedDirText,
                placeholder = "共享目录路径",
                modifier = Modifier.weight(1f),
                height = 40.dp,
                onEnter = {
                    manager.setSharedDir(sharedDirText)
                    onStatus("共享目录已更新")
                }
            )
            Spacer(Modifier.width(8.dp))
            ActionButton("选择…", false) {
                chooseDir()?.let { dir ->
                    onSharedDirText(dir.absolutePath)
                    manager.setSharedDir(dir.absolutePath)
                    onStatus("共享目录已更新：${dir.absolutePath}")
                }
            }
            Spacer(Modifier.width(6.dp))
            ActionButton("应用", false) {
                manager.setSharedDir(sharedDirText)
                onStatus("共享目录已更新")
            }
        }
        if (!status.enabled) {
            Spacer(Modifier.height(8.dp))
            Text("同步已关闭时不会读写这个目录。", style = AppType.micro, color = Ink.faint)
        }
    }

    Spacer(Modifier.height(16.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        ToggleChip("导入 / 导出 bundle（高级）", showBundleTools, primary) { onToggleBundleTools() }
        Spacer(Modifier.width(8.dp))
        Text("手工交换 / 救援用；日常用共享目录或局域网即可", style = AppType.micro, color = Ink.faint)
    }
    if (showBundleTools) {
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionButton("导入 bundle", false) {
                chooseFile(load = true)?.let { file ->
                    runCatching {
                        val r = store.importBundle(file)
                        onChanged()
                        manager.triggerSync()
                        onStatus("导入 ${file.name}：新增 ${r.recorded} 条，应用 ${r.applied} 条")
                    }.onFailure { onStatus("失败：${it.message}") }
                }
            }
            ActionButton("导出 bundle", false) {
                chooseFile(load = false)?.let { file ->
                    runCatching {
                        store.exportBundle(file)
                        onStatus("已导出 ${file.name}")
                    }.onFailure { onStatus("失败：${it.message}") }
                }
            }
        }
    }
}

@Composable
private fun ScopeRow(
    title: String,
    scope: String,
    status: SyncManager.Status,
    manager: SyncManager,
    onStatus: (String) -> Unit
) {
    SyncSwitchRow(
        title = title,
        subtitle = null,
        checked = scope in status.scopes,
        enabled = status.enabled,
        onChange = { on ->
            manager.setScope(scope, on)
            onStatus("「$title」已${if (on) "加入" else "移出"}同步范围")
        }
    )
}

@Composable
private fun PairingTab(
    manager: SyncManager,
    status: SyncManager.Status,
    deviceNameText: String,
    onDeviceNameText: (String) -> Unit,
    pairAddress: String,
    onPairAddress: (String) -> Unit,
    pairCodeInput: String,
    onPairCodeInput: (String) -> Unit,
    onSync: () -> Unit,
    onStatus: (String) -> Unit
) {
    val primary = MaterialTheme.colorScheme.primary
    val error = MaterialTheme.colorScheme.error
    var pendingAddressConfirm by remember { mutableStateOf<Pair<String, String>?>(null) }

    SectionTitle("我的配对码")
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .padding(16.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("我的配对码", style = AppType.section, color = Ink.ink)
                Text("安卓端「配对设备 → 附近设备 / 按地址配对」时输入这 6 位数字", style = AppType.micro, color = Ink.faint)
            }
            ActionButton("生成", true) {
                val code = manager.generatePairCode()
                onStatus(if (code == null) "局域网监听未启动，无法生成配对码" else "已生成配对码，5 分钟内有效")
            }
        }
        Spacer(Modifier.height(14.dp))
        val code = status.pairCode
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            repeat(6) { index ->
                val ch = code?.getOrNull(index)?.toString() ?: "—"
                Box(
                    Modifier.width(46.dp).height(52.dp).clip(RoundedCornerShape(12.dp))
                        .background(Ink.surface)
                        .border(1.dp, if (code != null) primary.copy(alpha = 0.55f) else Ink.outline, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        ch,
                        style = AppType.title.copy(
                            fontSize = 26.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFeatureSettings = "tnum"
                        ),
                        color = if (code != null) primary else Ink.faint
                    )
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        val codeHint = when {
            !status.enabled -> "同步已关闭"
            !status.lanEnabled -> "局域网监听已关闭（到「同步选项」里打开）"
            !status.serverRunning -> "局域网监听未启动：${status.lastError.ifBlank { "端口可能被占用" }}"
            code == null -> "点「生成」获取新配对码（5 分钟有效）"
            else -> null
        }
        if (codeHint != null) {
            Text(
                codeHint,
                style = AppType.micro,
                color = if (!status.serverRunning && status.lanEnabled) error else Ink.muted
            )
        } else {
            PairCodeCountdown(
                expiresAt = status.pairCodeExpiresAt,
                color = if (!status.serverRunning && status.lanEnabled) error else Ink.muted
            )
        }
        Spacer(Modifier.height(12.dp))
        Text("本机地址", style = AppType.micro, color = Ink.faint)
        Spacer(Modifier.height(3.dp))
        if (status.addresses.isEmpty()) {
            Text("未检测到局域网 IPv4 地址", style = AppType.meta, color = Ink.muted)
        } else {
            status.addresses.forEach { addr ->
                Text(addr, style = AppType.body.copy(fontFeatureSettings = "tnum"), color = Ink.ink)
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            when {
                status.mdnsRunning ->
                    "已通过 mDNS 广播：dshsync-${status.deviceId}（Android 的「附近设备」应能搜到本机）；搜不到时可用下面的「按地址配对」。"
                status.enabled && status.lanEnabled && status.serverRunning ->
                    "mDNS 广播未启动${status.mdnsError.takeIf { it.isNotBlank() }?.let { "：$it" } ?: "（UDP 5353 可能被占用）"}；仍可用「按地址配对」。"
                else -> "打开局域网监听后，同一 Wi-Fi 下的 Android 应能在「附近设备」里看到本机；现在可用「按地址配对」。"
            },
            style = AppType.micro,
            color = Ink.faint
        )
    }

    SectionTitle("附近设备（同一 Wi-Fi 自动发现）")
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        val emptyText = when {
            !status.enabled -> "同步已关闭"
            !status.lanEnabled -> "局域网监听已关闭（到「同步选项」里打开）"
            !status.serverRunning -> "局域网监听未启动：${status.lastError.ifBlank { "端口可能被占用" }}"
            !status.mdnsRunning -> "mDNS 广播未启动${status.mdnsError.takeIf { it.isNotBlank() }?.let { "：$it" } ?: ""}；仍可使用「按地址配对」。"
            else -> null
        }
        if (emptyText != null) {
            Text(emptyText, style = AppType.meta, color = if (!status.mdnsRunning && status.serverRunning) error else Ink.muted)
        } else if (status.nearby.isEmpty()) {
            Text(
                "正在搜索同一 Wi-Fi 下的设备…\nAndroid 打开「配对设备」后，这里会出现它；PC 也已在 mDNS 里广播（dshsync-${status.deviceId}）。",
                style = AppType.meta,
                color = Ink.muted
            )
        } else {
            status.nearby.forEachIndexed { index, peer ->
                if (index > 0) DividerLine()
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(peer.name, style = AppType.body, color = Ink.ink)
                        Text(
                            "${peer.deviceId} · ${peer.address}",
                            style = AppType.micro.copy(fontFeatureSettings = "tnum"),
                            color = Ink.faint
                        )
                    }
                    ActionButton("填入地址", false) {
                        onPairAddress(peer.address)
                        onStatus("已填入 ${peer.name} 的地址，请输入对方的 6 位配对码后点「配对」")
                    }
                }
            }
        }
    }

    SectionTitle("按地址配对")
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .padding(16.dp)
    ) {
        Text(
            "填对方的「IP:端口」和它的配对码（例如手机屏幕上显示的地址与 6 位数字），配对成功后自动保存密钥并同步。",
            style = AppType.micro,
            color = Ink.muted
        )
        Spacer(Modifier.height(10.dp))
        AppTextField(
            value = pairAddress,
            onValueChange = onPairAddress,
            placeholder = "对方的 IP:端口，例如 192.168.1.20:45871",
            modifier = Modifier.fillMaxWidth(),
            height = 42.dp
        )
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppTextField(
                value = pairCodeInput,
                onValueChange = { onPairCodeInput(it.filter { ch -> ch.isDigit() }.take(6)) },
                placeholder = "对方的 6 位配对码",
                modifier = Modifier.weight(1f),
                height = 42.dp
            )
            Spacer(Modifier.width(8.dp))
            ActionButton("配对", true) {
                if (pairAddress.isBlank() || pairCodeInput.length != 6) {
                    onStatus("失败：请填对方的地址和 6 位配对码")
                } else {
                    val r = manager.pairWith(pairAddress, pairCodeInput)
                    if (r.ok) {
                        onPairAddress("")
                        onPairCodeInput("")
                        val paired = r.peer
                        onStatus("配对成功：${paired?.name?.ifBlank { paired.deviceId } ?: "已保存"}")
                    } else {
                        onStatus("失败：${r.message ?: r.errorCode ?: "配对未成功"}")
                    }
                }
            }
        }
    }

    SectionTitle("已配对设备")
    Text(
        "设备换了局域网地址后会自动恢复：同步失败时用 mDNS 发现的新地址做一次空数据认证探测，只有对方能用已配对密钥签名才会更新地址并继续同步。mDNS 本身不鉴权，所以认证失败时仍在这里提示，可手动确认。",
        style = AppType.micro,
        color = Ink.faint
    )
    Spacer(Modifier.height(6.dp))
    if (status.peers.isEmpty()) {
        Text("还没有配对设备；配对成功后这里会列出对方，可以点「同步」立即交换。", style = AppType.meta, color = Ink.faint)
    } else {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
                .padding(horizontal = 16.dp, vertical = 6.dp)
        ) {
            status.peers.forEachIndexed { index, peer ->
                if (index > 0) DividerLine()
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(peer.name, style = AppType.body, color = Ink.ink)
                        Text(
                            "${peer.deviceId} · ${peer.address}",
                            style = AppType.micro.copy(fontFeatureSettings = "tnum"),
                            color = Ink.faint
                        )
                        val hint = status.peerAddressHints.firstOrNull { it.deviceId == peer.deviceId }
                        if (hint != null) {
                            Spacer(Modifier.height(3.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "附近发现新地址 ${hint.address}（自动更新未成功，mDNS 未鉴权）",
                                    style = AppType.micro.copy(fontFeatureSettings = "tnum"),
                                    color = error
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    "使用新地址…",
                                    style = AppType.micro,
                                    color = primary,
                                    modifier = Modifier.clickable {
                                        pendingAddressConfirm = peer.deviceId to hint.address
                                    }
                                )
                            }
                        }
                    }
                    ActionButton("同步", false) {
                        onSync()
                    }
                    Spacer(Modifier.width(6.dp))
                    ActionButton("解除", false) {
                        manager.removePeer(peer.deviceId)
                        onStatus("已解除与 ${peer.name} 的配对")
                    }
                }
            }
        }
    }
    val pending = pendingAddressConfirm
    val pendingPeer = pending?.let { p -> status.peers.firstOrNull { it.deviceId == p.first } }
    if (pending != null && pendingPeer != null) {
        Spacer(Modifier.height(8.dp))
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
                .border(1.dp, error.copy(alpha = 0.5f), RoundedCornerShape(18.dp))
                .padding(16.dp)
        ) {
            Text("确认把「${pendingPeer.name}」的地址改为 ${pending.second}？", style = AppType.body, color = Ink.ink)
            Spacer(Modifier.height(4.dp))
            Text(
                "自动认证更新没有成功。该地址来自未鉴权的 mDNS 广播，只有确认这是你的设备才继续；切换后同步会把数据发往新地址。",
                style = AppType.micro,
                color = error
            )
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton("确认更新", true) {
                    val ok = manager.confirmPeerAddress(pending.first, pending.second)
                    if (ok) {
                        pendingAddressConfirm = null
                        onStatus("已将「${pendingPeer.name}」的地址更新为 ${pending.second}")
                    } else {
                        onStatus("失败：该地址当前不在 mDNS 发现列表里，请稍后重试或重新配对")
                    }
                }
                ActionButton("取消", false) { pendingAddressConfirm = null }
            }
        }
    }

    SectionTitle("本机名称")
    Row(verticalAlignment = Alignment.CenterVertically) {
        AppTextField(
            value = deviceNameText,
            onValueChange = onDeviceNameText,
            placeholder = "其他设备上显示的名字",
            modifier = Modifier.weight(1f),
            height = 40.dp,
            onEnter = {
                val name = manager.setDeviceName(deviceNameText)
                onDeviceNameText(name)
                onStatus("本机名称已改为 $name")
            }
        )
        Spacer(Modifier.width(8.dp))
        ActionButton("保存", false) {
            val name = manager.setDeviceName(deviceNameText)
            onDeviceNameText(name)
            onStatus("本机名称已改为 $name")
        }
    }
    Spacer(Modifier.height(6.dp))
    Text("设备号 ${status.deviceId}（固定标识，不随名称变化）", style = AppType.micro, color = Ink.faint)
}

// ---------------- 小组件 ----------------

@Composable
private fun SectionTitle(text: String) {
    Spacer(Modifier.height(12.dp))
    Text(text, style = AppType.label, color = Ink.faint)
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun CardBox(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Ink.surfaceHigh)
            .padding(horizontal = 16.dp, vertical = 2.dp)
    ) { content() }
}

@Composable
private fun DividerLine() {
    Box(Modifier.fillMaxWidth().height(1.dp).background(Ink.outline.copy(alpha = 0.55f)))
}

@Composable
private fun SyncSwitchRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                title,
                style = AppType.body,
                color = if (enabled) Ink.ink else Ink.muted
            )
            if (!subtitle.isNullOrBlank()) {
                Spacer(Modifier.height(1.dp))
                Text(subtitle, style = AppType.micro, color = Ink.faint)
            }
        }
        SyncSwitch(checked = checked, enabled = enabled, onChange = onChange)
    }
}

@Composable
private fun SyncSwitch(checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val primary = MaterialTheme.colorScheme.primary
    Box(
        Modifier.width(46.dp).height(26.dp).clip(RoundedCornerShape(13.dp))
            .background(
                when {
                    !enabled -> Ink.outline.copy(alpha = 0.45f)
                    checked -> primary
                    else -> Ink.outline.copy(alpha = 0.7f)
                }
            )
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(3.dp),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart
    ) {
        Box(
            Modifier.size(20.dp).clip(CircleShape)
                .background(if (enabled) Color.White else Ink.faint.copy(alpha = 0.5f))
        )
    }
}

private fun formatRemaining(ms: Long): String {
    val total = (ms.coerceAtLeast(0L) / 1000L)
    return "%d:%02d".format(total / 60, total % 60)
}

/**
 * 配对码倒计时只在这个小叶子节点里每 250ms 重组一次，不带着整页（和滚动区）一起重组。
 */
@Composable
private fun PairCodeCountdown(expiresAt: Long?, color: Color) {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expiresAt) {
        while (true) {
            now = System.currentTimeMillis()
            delay(250)
        }
    }
    val remaining = ((expiresAt ?: 0L) - now).coerceAtLeast(0L)
    val text = if (remaining > 0L) "剩余 ${formatRemaining(remaining)}；过期后重新生成" else "配对码已过期，请重新生成"
    Text(text, style = AppType.micro, color = color)
}

/**
 * 自定义滚轮：Compose Desktop 默认一格滚 64dp 左右，配对页只溢出不到一屏，一格就容易到底，
 * 看起来“不跟手”；这里改成每格约 40dp 的细步长，并在弹窗任意位置都滚当前页。
 * 滚动容器本身用 `verticalScroll(state, enabled = false)`，滚动位置仍由 ScrollState 驱动。
 */
private fun Modifier.wheelScroll(state: ScrollState, step: Dp = 40.dp): Modifier = pointerInput(state) {
    val stepPx = step.toPx()
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            if (event.type == PointerEventType.Scroll) {
                val dy = event.changes.firstOrNull()?.scrollDelta?.y ?: 0f
                if (dy != 0f) {
                    state.dispatchRawDelta(dy * stepPx)
                    event.changes.forEach { it.consume() }
                }
            }
        }
    }
}
