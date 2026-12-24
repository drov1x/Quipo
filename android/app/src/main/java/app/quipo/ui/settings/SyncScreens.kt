package app.quipo.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.runtime.rememberCoroutineScope
import app.quipo.data.SyncPrefs
import app.quipo.sync.LanSync
import app.quipo.sync.SyncEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import app.quipo.ui.theme.Space

/** 二级页：同步选项。 */
@Composable
fun SyncOptionsScreen(
    onBack: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var enabled by remember { mutableStateOf(SyncPrefs.enabled(context)) }
    var auto by remember { mutableStateOf(SyncPrefs.autoSync(context)) }
    var background by remember { mutableStateOf(SyncPrefs.backgroundSync(context)) }
    val scopeKeys = listOf(
        "tasks" to "日程与清单",
        "habits" to "习惯与打卡",
        "memos" to "备忘录",
        "courses" to "课表与课程"
    )
    var scopes by remember {
        mutableStateOf(scopeKeys.associate { it.first to SyncPrefs.scope(context, it.first) })
    }
    val scope = rememberCoroutineScope()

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
                text = "同步选项",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onBackground
            )
        }

        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState())
                .padding(
                    horizontal = if (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 720)
                        200.dp else Space.pageGutter
                )
        ) {
            SettingsGroup {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable {
                            enabled = !enabled
                            SyncPrefs.setEnabled(context, enabled)
                            // 立刻生效：开着就起服务/广播，关了就把服务停掉（以前只写偏好，进程内永不生效）
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    val lan = LanSync.shared(context)
                                    if (enabled) {
                                        lan.ensureServing()
                                    } else {
                                        lan.stopServer()
                                        lan.stopBroadcast()
                                    }
                                }
                            }
                        }
                        .padding(Space.m),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "启用同步",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "关闭后完全不参与任何交换",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = enabled, onCheckedChange = null)
                }

                Divider()

                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable(enabled = enabled) {
                            auto = !auto
                            SyncPrefs.setAutoSync(context, auto)
                        }
                        .padding(Space.m),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "自动同步",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "回到前台、每 5 分钟、Wi-Fi 变化时自动跑一次",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = auto && enabled, enabled = enabled, onCheckedChange = null)
                }

                Divider()

                Row(
                    Modifier
                        .fillMaxWidth()
                        // 依赖「启用同步 + 自动同步」：这两个关掉时后台常驻没有意义
                        .clickable(enabled = enabled && auto) {
                            background = !background
                            SyncPrefs.setBackgroundSync(context, background)
                        }
                        .padding(Space.m),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            text = "后台同步",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "常驻通知栏：App 退到后台后仍保持局域网监听并定期同步；" +
                                "关掉后只在打开 App 时同步",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = background && enabled && auto,
                        enabled = enabled && auto,
                        onCheckedChange = null
                    )
                }
            }

            SectionHeader("同步哪些内容")
            SettingsGroup {
                scopeKeys.forEachIndexed { index, (key, label) ->
                    if (index > 0) Divider()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = enabled) {
                                val on = scopes[key] != true
                                scopes = scopes + (key to on)
                                SyncPrefs.setScope(context, key, on)
                            }
                            .padding(Space.m),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        Switch(checked = scopes[key] == true, enabled = enabled, onCheckedChange = null)
                    }
                }
            }

            Spacer(Modifier.height(Space.m))
            var busy by remember { mutableStateOf(false) }
            var result by remember { mutableStateOf(SyncPrefs.lastSyncMessage(context)) }
            var shareDirPath by remember {
                mutableStateOf(SyncEngine.shareDir(context).absolutePath)
            }

            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(Space.m)) {
                    Text(
                        text = "共享目录",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(Space.xxs))
                    Text(
                        text = shareDirPath,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(Space.xxs))
                    Text(
                        text = "用 Syncthing / 网盘把这个目录同步到另一台设备，即可交换数据。也可以在此改成任意可写路径。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(Space.s))
                    OutlinedTextField(
                        value = shareDirPath,
                        onValueChange = {
                            shareDirPath = it
                            SyncPrefs.setSharePath(context, it)
                        },
                        singleLine = true,
                        label = { Text("目录路径") },
                        // 路径通常很长，窄屏用小一号字，能多看到一截
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            Spacer(Modifier.height(Space.s))

            Button(
                onClick = {
                    busy = true
                    scope.launch {
                        val r = withContext(Dispatchers.IO) {
                            runCatching { SyncEngine.of(context).syncNow(SyncEngine.shareDir(context)) }
                        }
                        result = r.fold(
                            onSuccess = { it.message },
                            onFailure = { "同步失败：${it.message}" }
                        )
                        SyncPrefs.setLastSyncMessage(context, result)
                        SyncPrefs.setLastSyncAt(context, System.currentTimeMillis())
                        busy = false
                    }
                },
                enabled = enabled && !busy,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (busy) "同步中…" else "立即同步")
            }

            Spacer(Modifier.height(Space.s))
            // 直连同步：模拟器在 NAT 后、或知道 PC 固定 IP 时用
            var manualAddress by remember { mutableStateOf("") }
            OutlinedTextField(
                value = manualAddress,
                onValueChange = { manualAddress = it.trim() },
                singleLine = true,
                label = { Text("直连地址（如 192.168.1.106:45871）") },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(Space.xs))
            OutlinedButton(
                onClick = {
                    busy = true
                    scope.launch {
                        val outcome = withContext(Dispatchers.IO) {
                            runCatching {
                                val (host, port) = LanSync.parseAddress(manualAddress)
                                    ?: error("地址格式不对，应该是 IP:端口")
                                val lan = LanSync.shared(context)
                                // 先问对方是谁，再用它自己的设备号找密钥；
                                // 以前是拿「第一台已配对设备」的密钥硬连，多设备时必然 401。
                                val peer = lan.probe(host, port)
                                    ?: error("连不上 $host:$port")
                                if (!peer.paired) {
                                    "这台设备（${peer.deviceId}）还没配对，先去「设置配对码」里配对"
                                } else {
                                    val r = lan.syncWithAddress(host, port, peer.deviceId)
                                    when {
                                        r.ok && r.applied == 0 -> "直连成功，但没有新数据"
                                        r.ok -> "直连成功，应用 ${r.applied} 条"
                                        else -> "直连失败：${r.message ?: "未知原因"}"
                                    }
                                }
                            }
                        }
                        result = outcome.getOrElse { "直连异常：${it.message}" }
                        SyncPrefs.setLastSyncMessage(context, result)
                        busy = false
                    }
                },
                enabled = enabled && !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("按地址同步") }

            Spacer(Modifier.height(Space.s))
            OutlinedButton(
                onClick = {
                    busy = true
                    scope.launch {
                        val stats = withContext(Dispatchers.IO) {
                            runCatching {
                                val lan = LanSync.shared(context)
                                lan.ensureServing()
                                val result = LanSync.syncAllPaired(context)
                                if (result.tried == 0) {
                                    "还没有已配对设备，先去「设置配对码」里配一台"
                                } else {
                                    "局域网：${result.ok}/${result.tried} 台连接成功，应用 ${result.applied} 条" +
                                        if (result.unpaired.isEmpty()) ""
                                        else "；${result.unpaired.size} 台需重新配对（旧配对已清除）"
                                }
                            }
                        }
                        result = stats.fold(onSuccess = { it }, onFailure = { "局域网同步失败：${it.message}" })
                        SyncPrefs.setLastSyncMessage(context, result)
                        busy = false
                    }
                },
                enabled = enabled && !busy,
                modifier = Modifier.fillMaxWidth()
            ) { Text("局域网同步（需先配对）") }

            Spacer(Modifier.height(Space.xs))
            Text(
                text = result.ifBlank { "还没有同步过" },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(Space.listBottom))
        }
    }
}
