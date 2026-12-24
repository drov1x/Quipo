package app.quipo.ui.ai

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import app.quipo.ai.AiRuntime
import app.quipo.ai.AiUiState
import app.quipo.ai.model.AiPermission
import app.quipo.ui.theme.Space

/** DeepSeek 开放平台 Key 页面。 */
const val AI_KEY_URL = "https://platform.deepseek.com/api_keys"

/** 隐私说明（配置卡与输入区各用一版）。 */
const val AI_PRIVACY_SHORT = "消息与图片会发送给 DeepSeek 官方 API；Key 只保存在本机。"
const val AI_PRIVACY_LONG =
    "Key 只保存在本机；你的消息、图片以及 AI 读取到的日程/备忘内容会直接发送给 DeepSeek 官方 API（api.deepseek.com），不会发往其他服务商。"

private fun openUrl(context: Context, url: String) {
    runCatching {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }
}

// ---------------------------------------------------------------------------
// 权限 / 深度思考 chip
// ---------------------------------------------------------------------------

@Composable
fun AiPermissionChips(
    permission: AiPermission,
    onSelect: (AiPermission) -> Unit,
    modifier: Modifier = Modifier
) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(Space.s)) {
        PermissionChip(
            label = "读写",
            hint = "删除需确认",
            selected = permission == AiPermission.READ_WRITE,
            onClick = { onSelect(AiPermission.READ_WRITE) }
        )
        PermissionChip(
            label = "只读",
            hint = "只查看不改动",
            selected = permission == AiPermission.READ_ONLY,
            onClick = { onSelect(AiPermission.READ_ONLY) }
        )
    }
}

@Composable
private fun PermissionChip(label: String, hint: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = {
            Column {
                Text(label, style = MaterialTheme.typography.labelLarge)
                Text(
                    hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        shape = RoundedCornerShape(14.dp),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = MaterialTheme.colorScheme.surface,
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    )
}

/** 深度思考开关 chip（输入区内联用）。 */
@Composable
fun AiThinkingChip(
    enabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(50)
    Row(
        modifier = modifier
            .clip(shape)
            .background(
                if (enabled) MaterialTheme.colorScheme.primaryContainer
                else MaterialTheme.colorScheme.surfaceContainerHigh
            )
            .semantics {
                role = Role.Switch
                stateDescription = if (enabled) "开" else "关"
            }
            .clickable(onClick = onToggle)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AiSparkGlyph(
            tint = if (enabled) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = "深度思考 ${if (enabled) "开" else "关"}",
            style = MaterialTheme.typography.labelSmall,
            color = if (enabled) MaterialTheme.colorScheme.onPrimaryContainer
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 权限 chip（输入区内联用，点击在只读/读写间切换）。 */
@Composable
fun AiPermissionChip(
    permission: AiPermission,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    val readOnly = permission == AiPermission.READ_ONLY
    val shape = RoundedCornerShape(50)
    Row(
        modifier = modifier
            .clip(shape)
            .background(
                if (readOnly) MaterialTheme.colorScheme.surfaceContainerHigh
                else MaterialTheme.colorScheme.primaryContainer
            )
            .semantics {
                role = Role.Button
                stateDescription = if (readOnly) "只读" else "读写"
            }
            .clickable(onClick = onToggle)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (readOnly) "只读" else "读写",
            style = MaterialTheme.typography.labelSmall,
            color = if (readOnly) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.onPrimaryContainer
        )
    }
}

// ---------------------------------------------------------------------------
// 首次配置卡
// ---------------------------------------------------------------------------

/**
 * 未配置 Key 时中栏显示的配置卡（不是空白聊天框）。
 *
 * Key 只经 [AiRuntime.saveApiKey] 写入 Keystore；测试连接可用尚未保存的输入值。
 */
@Composable
fun AiConfigCard(
    runtime: AiRuntime,
    state: AiUiState,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var keyText by rememberSaveable { mutableStateOf("") }
    var showKey by rememberSaveable { mutableStateOf(false) }
    var permission by remember(state.settings.permission) { mutableStateOf(state.settings.permission) }
    var thinking by remember(state.settings.defaultThinkingEnabled) {
        mutableStateOf(state.settings.defaultThinkingEnabled)
    }
    var keyError by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Space.l, vertical = Space.m)
    ) {
        Text(
            text = "让 AI 帮你安排日程",
            style = MaterialTheme.typography.headlineSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(Space.xs))
        Text(
            text = "填一次 DeepSeek API Key 就能开始：读你的日程、创建清单和任务，删除时会先问你。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(Space.l))

        // 唯一服务商卡片
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(Space.m)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.primaryContainer),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            "D",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(Modifier.width(Space.s))
                    Column(Modifier.weight(1f)) {
                        Text(
                            "DeepSeek 官方 API",
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            "deepseek-flash",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.primaryContainer
                    ) {
                        Text(
                            "识图 · 工具 · 深度思考 · 1M 上下文",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = Space.s, vertical = 3.dp)
                        )
                    }
                }
                Spacer(Modifier.height(Space.s))
                Text(
                    "当前版本仅支持 DeepSeek；更多服务商将在后续版本开放。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(Space.l))

        OutlinedTextField(
            value = keyText,
            onValueChange = { keyText = it },
            label = { Text("DeepSeek API Key") },
            placeholder = { Text("sk-…") },
            singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            trailingIcon = {
                TextButton(onClick = { showKey = !showKey }) {
                    Text(if (showKey) "隐藏" else "显示", style = MaterialTheme.typography.labelMedium)
                }
            },
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = Space.xs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "去 DeepSeek 开放平台获取 Key",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .clickable { openUrl(context, AI_KEY_URL) }
                    .padding(vertical = Space.xs)
            )
            Spacer(Modifier.weight(1f))
            if (state.hasApiKey) {
                Text(
                    "已保存 ${state.maskedApiKey}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(Space.s))
        Text(
            AI_PRIVACY_LONG,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(Space.m))

        // 测试连接
        Column {
            TextButton(
                onClick = { runtime.testConnection(keyText) },
                enabled = !state.testingConnection
            ) {
                if (state.testingConnection) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(Space.s))
                }
                Text(if (state.testingConnection) "测试中…" else "测试连接")
            }
            state.connectionTest?.let { result ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = Space.xs),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = if (result.ok) Icons.Default.Check else Icons.Default.Warning,
                        contentDescription = null,
                        tint = if (result.ok) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .padding(top = 1.dp)
                            .size(16.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = buildString {
                            append(result.message)
                            result.balanceText?.let { append(" · $it") }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (result.ok) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        Spacer(Modifier.height(Space.s))

        Text(
            "AI 权限",
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.height(Space.xs))
        AiPermissionChips(permission = permission, onSelect = { permission = it })
        Spacer(Modifier.height(Space.xxs))
        Text(
            if (permission == AiPermission.READ_WRITE) {
                "AI 可直接新建/修改任务和备忘；删除仍会弹窗让你确认。"
            } else {
                "AI 只能读取和回答，不会改动任何数据。"
            },
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Spacer(Modifier.height(Space.m))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "默认深度思考",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    "更准确、稍慢；可随时在输入区关闭",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = thinking, onCheckedChange = { thinking = it })
        }

        Spacer(Modifier.height(Space.m))

        val draftsDirty = permission != state.settings.permission ||
            thinking != state.settings.defaultThinkingEnabled
        Text(
            if (draftsDirty) {
                "权限与深度思考尚未保存：点「开始使用」后生效。"
            } else {
                "权限与深度思考会随「开始使用」一起保存。"
            },
            style = MaterialTheme.typography.labelSmall,
            color = if (draftsDirty) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(Space.xs))

        Button(
            onClick = {
                if (keyText.isBlank() && !state.hasApiKey) {
                    keyError = "请先填写 API Key"
                    return@Button
                }
                keyError = null
                if (keyText.isNotBlank()) runtime.saveApiKey(keyText)
                runtime.updatePermission(permission)
                runtime.setDefaultThinking(thinking)
                keyText = ""
            },
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("开始使用")
        }
        keyError?.let {
            Spacer(Modifier.height(Space.xs))
            AiInlineError(it)
        }
        Spacer(Modifier.height(Space.xl))
    }
}

// ---------------------------------------------------------------------------
// Key 配置弹窗（设置页 / AI 设置弹层共用）
// ---------------------------------------------------------------------------

@Composable
fun AiApiKeyDialog(
    runtime: AiRuntime,
    state: AiUiState,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    var keyText by rememberSaveable { mutableStateOf("") }
    var showKey by rememberSaveable { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("DeepSeek API Key") },
        text = {
            Column {
                if (state.hasApiKey) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "当前：${state.maskedApiKey}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(onClick = {
                            if (confirmClear) {
                                runtime.clearApiKey()
                                confirmClear = false
                            } else {
                                confirmClear = true
                            }
                        }) {
                            Text(
                                if (confirmClear) "确认清除？" else "清除",
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                    if (confirmClear) {
                        Text(
                            "再点一次「确认清除」会删除本机保存的 Key。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Spacer(Modifier.height(Space.s))
                }
                OutlinedTextField(
                    value = keyText,
                    onValueChange = { keyText = it },
                    label = { Text("新的 Key") },
                    placeholder = { Text("sk-…") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    trailingIcon = {
                        TextButton(onClick = { showKey = !showKey }) {
                            Text(if (showKey) "隐藏" else "显示", style = MaterialTheme.typography.labelMedium)
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "去 DeepSeek 开放平台获取 Key",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .clickable { openUrl(context, AI_KEY_URL) }
                        .padding(vertical = Space.s)
                )
                Text(
                    AI_PRIVACY_SHORT,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(Space.s))
                Column {
                    TextButton(
                        onClick = { runtime.testConnection(keyText) },
                        enabled = !state.testingConnection
                    ) {
                        Text(if (state.testingConnection) "测试中…" else "测试连接")
                    }
                    state.connectionTest?.let { result ->
                        Text(
                            text = buildString {
                                append(result.message)
                                result.balanceText?.let { append(" · $it") }
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = if (result.ok) MaterialTheme.colorScheme.tertiary
                            else MaterialTheme.colorScheme.error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(bottom = Space.xs)
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = keyText.isNotBlank(),
                onClick = {
                    runtime.saveApiKey(keyText)
                    onDismiss()
                }
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

// ---------------------------------------------------------------------------
// AI 设置弹层
// ---------------------------------------------------------------------------

/** AI 设置：改 Key / 权限 / 默认深度思考 / 清除 Key（两步确认）。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiSettingsSheet(
    runtime: AiRuntime,
    state: AiUiState,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var showKeyDialog by remember { mutableStateOf(false) }
    var confirmClear by rememberSaveable { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.l)
                .padding(bottom = Space.xxl)
        ) {
            Text(
                "AI 设置",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(Space.m))

            // Key
            Text("DeepSeek API Key", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(Space.xs))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (state.hasApiKey) "已保存 ${state.maskedApiKey}" else "尚未配置",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { showKeyDialog = true }) {
                    Text(if (state.hasApiKey) "更换" else "配置")
                }
                if (state.hasApiKey) {
                    TextButton(onClick = {
                        if (confirmClear) {
                            runtime.clearApiKey()
                            confirmClear = false
                        } else {
                            confirmClear = true
                        }
                    }) {
                        Text(
                            if (confirmClear) "确认清除？" else "清除",
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
            if (confirmClear) {
                Text(
                    "再点一次「确认清除」会删除本机保存的 Key。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            HorizontalDivider(
                modifier = Modifier.padding(vertical = Space.m),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
            )

            // 权限
            Text("AI 权限", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(Space.xs))
            AiPermissionChips(
                permission = state.permission,
                onSelect = {
                    runtime.cancelPendingDelete()
                    runtime.cancelPendingTimetableStart()
                    runtime.updatePermission(it)
                }
            )
            Spacer(Modifier.height(Space.xxs))
            Text(
                if (state.permission == AiPermission.READ_WRITE) {
                    "AI 可直接新建/修改任务和备忘；删除仍会弹窗让你确认。"
                } else {
                    "AI 只能读取和回答，不会改动任何数据。"
                },
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            HorizontalDivider(
                modifier = Modifier.padding(vertical = Space.m),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
            )

            // 默认深度思考
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("默认深度思考", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "新对话默认开启；输入区可临时关闭",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = state.settings.defaultThinkingEnabled,
                    onCheckedChange = { runtime.setDefaultThinking(it) }
                )
            }
        }
    }

    if (showKeyDialog) {
        AiApiKeyDialog(runtime = runtime, state = state, onDismiss = { showKeyDialog = false })
    }
}

/** 一条错误提示（图标 + 文案），配置卡与设置弹层共用。 */
@Composable
fun AiInlineError(message: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Default.Warning,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            message,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.error
        )
    }
}

/** 一条中性说明。 */
@Composable
fun AiInlineHint(message: String, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Icon(
            Icons.Default.Info,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(4.dp))
        Text(
            message,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 未使用的占位，避免 import 被优化掉时编译器报未使用（只用于语义图标）。 */
@Composable
private fun CloseGlyph() {
    Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(16.dp))
}
