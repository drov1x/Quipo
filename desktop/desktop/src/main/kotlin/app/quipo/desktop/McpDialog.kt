package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.unit.dp
import app.quipo.mcp.host.McpAuditEntry
import app.quipo.mcp.host.McpHost
import app.quipo.mcp.host.McpModes
import app.quipo.mcp.host.McpSettings
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * AI 连接（MCP）设置弹窗。
 *
 * 默认开启、默认读写；权限只提供「只读 / 读写（删除需确认）」两档，旧 `full` 设置按读写显示。
 * 还包含 token 管理、客户端配置复制和最近审计；端口只展示，不在此编辑
 * （默认端口被占用时宿主会自动回退）。
 *
 * [onBeforeDisableOrReadOnly] 在关闭服务、切到只读或重置 token 之前调用：桌面用它取消
 * 待确认删除并清空删除队列。[onResetIdempotency] 在权限模式变化或 token 重置后调用：
 * 桌面用它清空创建类工具的幂等缓存。[onAccessRestored] 在重新开启服务或切回读写后调用：
 * 桌面用它解除删除确认控制器的取消状态。
 */
@Composable
fun McpDialog(
    host: McpHost,
    onClose: () -> Unit,
    onBeforeDisableOrReadOnly: () -> Unit = {},
    onResetIdempotency: () -> Unit = {},
    onAccessRestored: () -> Unit = {}
) {
    val primary = MaterialTheme.colorScheme.primary
    val errorColor = MaterialTheme.colorScheme.error
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }

    var status by remember { mutableStateOf(host.status()) }
    var settings by remember { mutableStateOf(host.settings()) }
    var maskedToken by remember { mutableStateOf(host.tokenMasked()) }
    var revealedToken by remember { mutableStateOf<String?>(null) }
    var audit by remember { mutableStateOf<List<McpAuditEntry>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    var messageIsError by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }

    fun note(text: String, isError: Boolean = false) {
        message = text
        messageIsError = isError
    }

    fun refreshAudit() {
        audit = runCatching { host.recentAudit(20) }.getOrElse {
            note("读取审计失败：${it.message ?: "未知错误"}", true)
            emptyList()
        }
    }

    fun refreshAll() {
        runCatching { status = host.status() }
        runCatching { settings = host.settings() }
        runCatching { maskedToken = host.tokenMasked() }
        refreshAudit()
    }

    fun applySettings(next: McpSettings, successMessage: String) {
        val result = runCatching { host.updateSettings(next) }.getOrElse { Result.failure(it) }
        result.fold(
            onSuccess = {
                settings = it
                status = runCatching { host.status() }.getOrDefault(status)
                maskedToken = runCatching { host.tokenMasked() }.getOrDefault(maskedToken)
                note(successMessage)
            },
            onFailure = {
                settings = runCatching { host.settings() }.getOrDefault(settings)
                status = runCatching { host.status() }.getOrDefault(status)
                note("设置失败：${it.message ?: "未知错误"}", true)
            }
        )
    }

    fun selectMode(mode: String) {
        if (settings.mode == mode) return
        if (mode == McpModes.READ_ONLY) onBeforeDisableOrReadOnly()
        applySettings(
            settings.copy(mode = mode),
            if (mode == McpModes.READ_ONLY) "已切换为只读（AI 不能写入）" else "已切换为读写（删除需确认）"
        )
        onResetIdempotency()
        if (mode != McpModes.READ_ONLY) onAccessRestored()
    }

    LaunchedEffect(Unit) {
        audit = withContext(Dispatchers.IO) {
            runCatching { host.recentAudit(20) }.getOrDefault(emptyList())
        }
    }

    val closeFocus = remember { FocusRequester() }
    val lastCloseFocus = remember { FocusRequester() }
    DialogScrim(onClose, firstFocus = closeFocus, lastFocus = lastCloseFocus) {
        Column(
            Modifier.width(700.dp).heightIn(max = 720.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(Ink.surface).border(1.dp, Ink.outline, RoundedCornerShape(24.dp))
                .padding(24.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("AI 连接（MCP）", style = AppType.title, color = Ink.ink)
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.size(30.dp).clip(RoundedCornerShape(9.dp))
                        .focusRequester(closeFocus)
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center
                ) { Glyph(GlyphIcon.CLOSE, Ink.muted, size = 14.dp) }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "MCP 默认开启（仅本机回环）。读写模式下 AI 可直接修改任务/备忘；删除必须是两步流程并在桌面确认。",
                style = AppType.micro, color = Ink.faint
            )

            // ---------------- 状态 ----------------
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(7.dp).clip(CircleShape)
                        .background(if (status.running) Ink.success else Ink.faint)
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    if (status.running) "MCP 运行中" else "MCP 已停用",
                    style = AppType.meta, color = Ink.ink
                )
                Spacer(Modifier.weight(1f))
                Text("工具 ${status.toolCount} 个", style = AppType.micro, color = Ink.muted)
            }
            Spacer(Modifier.height(4.dp))
            Text(
                "监听端点：${status.endpointUrl ?: "未监听（启用后只监听 127.0.0.1）"}",
                style = AppType.micro, color = Ink.muted
            )
            Text("数据目录：${status.dataDir}", style = AppType.micro, color = Ink.faint)
            status.dataDirError?.let {
                Text("数据目录不可用：$it", style = AppType.micro, color = errorColor)
            }
            status.lastError?.takeIf { it != status.dataDirError }?.let {
                Text("最近错误：$it", style = AppType.micro, color = errorColor)
            }

            // ---------------- 启用 ----------------
            Spacer(Modifier.height(18.dp))
            SectionLabel("服务")
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("启用 MCP 服务", style = AppType.body, color = Ink.ink)
                    Text(
                        "仅监听回环地址；关闭后停止监听并删除端点文件。",
                        style = AppType.micro, color = Ink.faint
                    )
                }
                ToggleChip("开", settings.enabled, primary) {
                    if (!settings.enabled) {
                        applySettings(settings.copy(enabled = true), "MCP 已启用")
                        onAccessRestored()
                    }
                }
                Spacer(Modifier.width(6.dp))
                ToggleChip("关", !settings.enabled, primary) {
                    if (settings.enabled) {
                        onBeforeDisableOrReadOnly()
                        applySettings(settings.copy(enabled = false), "MCP 已关闭")
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("AI 连接时自动拉起窗口", style = AppType.body, color = Ink.ink)
                    Text(
                        "主程序未运行时，stdio 桥会尝试在后台启动它（无托盘时会显示窗口）。",
                        style = AppType.micro, color = Ink.faint
                    )
                }
                ToggleChip("开", settings.autoStartGui, primary) {
                    applySettings(settings.copy(autoStartGui = true), "已开启自动拉起")
                }
                Spacer(Modifier.width(6.dp))
                ToggleChip("关", !settings.autoStartGui, primary) {
                    applySettings(settings.copy(autoStartGui = false), "已关闭自动拉起")
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "端口：${settings.port}（被占用时自动回退临时端口）",
                style = AppType.micro, color = Ink.faint
            )

            // ---------------- 权限模式 ----------------
            Spacer(Modifier.height(18.dp))
            SectionLabel("权限模式")
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                val readOnly = settings.mode == McpModes.READ_ONLY
                ToggleChip("只读", readOnly, primary) { selectMode(McpModes.READ_ONLY) }
                Spacer(Modifier.width(8.dp))
                ToggleChip("读写（删除需确认）", !readOnly, primary) { selectMode(McpModes.READ_WRITE) }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "读写为默认/推荐：可写与两步删除确认已开放；旧设置 full 按读写处理。",
                style = AppType.micro, color = Ink.faint
            )

            // ---------------- 安全提示 ----------------
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(Ink.surfaceHigh)
                    .border(1.dp, Ink.outline, RoundedCornerShape(12.dp))
                    .padding(12.dp)
            ) {
                Text(
                    "只读只限制 AI 写入本应用，不能阻止 AI 宿主把读取到的日程/备忘发送给模型或网络工具；" +
                        "读写模式下 AI 还能修改本机数据（删除必须在桌面弹窗确认）。" +
                        "不要同时启用不受信任的 MCP 工具/网页内容。",
                    style = AppType.micro, color = Ink.warning
                )
            }

            // ---------------- Token ----------------
            Spacer(Modifier.height(18.dp))
            SectionLabel("访问 Token")
            Spacer(Modifier.height(8.dp))
            Text(
                when {
                    revealedToken != null -> revealedToken.orEmpty()
                    maskedToken.isNotBlank() -> maskedToken
                    else -> "未生成（启用服务后自动生成）"
                },
                style = AppType.meta, color = Ink.muted
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionButton(if (revealedToken != null) "隐藏" else "显示", false) {
                    if (revealedToken != null) {
                        revealedToken = null
                    } else {
                        revealedToken = runCatching { host.token() }.getOrElse {
                            note("读取 Token 失败：${it.message ?: "未知错误"}", true)
                            null
                        }
                        if (revealedToken == null) note("还没有 Token，请先启用服务", true)
                    }
                }
                ActionButton("复制 Token", false) {
                    val token = revealedToken ?: runCatching { host.token() }.getOrNull()
                    if (token.isNullOrBlank()) {
                        note("还没有 Token，请先启用服务", true)
                    } else if (copyToClipboard(token)) {
                        note("已复制 Token。它等同访问密码，请勿粘贴到公开位置。")
                    } else {
                        note("复制失败（系统剪贴板不可用）", true)
                    }
                }
                ActionButton(if (confirmReset) "确认重置" else "重置 Token", false) {
                    if (!confirmReset) {
                        confirmReset = true
                        note("再次点击「确认重置」：旧 Token 会立即失效。")
                    } else {
                        confirmReset = false
                        onBeforeDisableOrReadOnly()
                        val result = runCatching { host.resetToken() }.getOrElse { Result.failure(it) }
                        result.fold(
                            onSuccess = {
                                revealedToken = null
                                maskedToken = runCatching { host.tokenMasked() }.getOrDefault(maskedToken)
                                onResetIdempotency()
                                note("Token 已重置；旧直连客户端/已连接的桥需要重连。")
                            },
                            onFailure = {
                                note("重置失败：${it.message ?: "未知错误"}", true)
                            }
                        )
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "Token 只给直连 HTTP 的客户端使用；stdio 桥自己读取，不需要粘贴 Token。",
                style = AppType.micro, color = Ink.faint
            )

            // ---------------- 客户端配置 ----------------
            Spacer(Modifier.height(18.dp))
            SectionLabel("AI 客户端配置")
            Spacer(Modifier.height(8.dp))
            val launcher = remember { resolveLauncherExe() }
            if (launcher == null) {
                Text(
                    "打包后可用；当前开发模式暂无稳定 stdio 启动器，不生成配置。",
                    style = AppType.micro, color = Ink.faint
                )
            } else {
                val stdioJson = remember(launcher) { mcpStdioJson(launcher) }
                val claudeCommand = remember(launcher) {
                    "claude mcp add quipo -- \"$launcher\" --mcp-stdio"
                }
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .background(Ink.surfaceHigh)
                        .border(1.dp, Ink.outline, RoundedCornerShape(10.dp))
                        .padding(10.dp)
                ) {
                    Text(stdioJson, style = AppType.micro, color = Ink.muted)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionButton("复制 JSON", false) {
                        if (copyToClipboard(stdioJson)) note("已复制 stdio JSON 配置。")
                        else note("复制失败（系统剪贴板不可用）", true)
                    }
                    ActionButton("复制 Claude Code 命令", false) {
                        if (copyToClipboard(claudeCommand)) note("已复制 Claude Code 命令。")
                        else note("复制失败（系统剪贴板不可用）", true)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "粘贴到宿主的 MCP 配置后重启宿主；关闭窗口到托盘不影响 MCP。",
                    style = AppType.micro, color = Ink.faint
                )
            }

            // ---------------- 审计 ----------------
            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SectionLabel("最近调用")
                Spacer(Modifier.weight(1f))
                ActionButton("刷新", false) {
                    refreshAll()
                    note("已刷新")
                }
                Spacer(Modifier.width(8.dp))
                ActionButton("清空审计", false) {
                    val result = runCatching { host.clearAudit() }.getOrElse { Result.failure(it) }
                    result.fold(
                        onSuccess = {
                            refreshAudit()
                            note("审计已清空")
                        },
                        onFailure = { note("清空失败：${it.message ?: "未知错误"}", true) }
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            if (audit.isEmpty()) {
                Text("暂无调用记录", style = AppType.micro, color = Ink.faint)
            } else {
                audit.asReversed().take(20).forEach { entry ->
                    AuditRow(entry, timeFormat, errorColor)
                }
            }

            // ---------------- 底部 ----------------
            Spacer(Modifier.height(20.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    message,
                    style = AppType.micro,
                    color = if (messageIsError) errorColor else Ink.muted,
                    maxLines = 3,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(10.dp))
            ActionButton("关闭", true, modifier = Modifier.focusRequester(lastCloseFocus), onClick = onClose)
            }
        }
    }
}

@Composable
private fun AuditRow(entry: McpAuditEntry, timeFormat: SimpleDateFormat, errorColor: Color) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            timeFormat.format(Date(entry.ts)),
            style = AppType.micro, color = Ink.faint,
            modifier = Modifier.width(58.dp)
        )
        Text(
            entry.tool ?: "-",
            style = AppType.micro, color = Ink.ink, maxLines = 1,
            modifier = Modifier.width(132.dp)
        )
        Text(
            entry.status ?: "-",
            style = AppType.micro,
            color = if (entry.status == "error") errorColor else Ink.muted,
            maxLines = 1,
            modifier = Modifier.width(58.dp)
        )
        Text(
            entry.errorCode ?: "",
            style = AppType.micro, color = errorColor, maxLines = 1,
            modifier = Modifier.width(96.dp)
        )
        Text(
            listOfNotNull(
                entry.client,
                entry.phase,
                entry.durationMs?.let { "${it}ms" }
            ).joinToString(" · "),
            style = AppType.micro, color = Ink.faint, maxLines = 1,
            modifier = Modifier.weight(1f)
        )
    }
}

// ---------------------------------------------------------------------------
// 非 Composable 辅助
// ---------------------------------------------------------------------------

private fun copyToClipboard(text: String): Boolean = runCatching {
    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    true
}.getOrDefault(false)

/** 打包后的启动器 exe：优先测试注入的完整命令行，其次 jpackage 写入的 app-path。 */
private fun resolveLauncherExe(): String? {
    val injected = System.getProperty("sm.autostart.command")?.trim()
    if (!injected.isNullOrEmpty()) {
        return if (injected.startsWith("\"")) {
            injected.substringAfter('"').substringBefore('"').takeIf { it.isNotBlank() }
        } else {
            injected.substringBefore(' ').takeIf { it.isNotBlank() }
        }
    }
    return System.getProperty("jpackage.app-path")?.trim()?.takeIf { it.isNotEmpty() }
}

private fun jsonEscape(value: String): String = buildString {
    value.forEach { ch ->
        when (ch) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (ch < ' ') append("\\u%04x".format(ch.code)) else append(ch)
        }
    }
}

private fun mcpStdioJson(exe: String): String = """
{
  "mcpServers": {
    "quipo": {
      "command": "${jsonEscape(exe)}",
      "args": ["--mcp-stdio"]
    }
  }
}
""".trimIndent()
