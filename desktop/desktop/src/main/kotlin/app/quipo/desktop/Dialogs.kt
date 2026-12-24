package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.focusable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import app.quipo.core.Store
import app.quipo.core.Merger
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import javax.swing.JFileChooser

@Composable
fun ListEditor(
    lists: List<Merger.Entity>,
    baseIndex: Int,
    onClose: () -> Unit,
    onSave: (name: String, note: String, colorIndex: Int) -> Unit
) {
    var name by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    val usedColors = remember(lists) {
        lists.mapNotNull { (it.data["color"] as? Number)?.toInt() }.toSet()
    }
    // 和 Android 一致：主色永远不可选；清单少于 12 个时还避开已被占用的颜色
    val disabledColors = remember(lists, usedColors, baseIndex) {
        if (lists.size < 12) usedColors + baseIndex else setOf(baseIndex)
    }
    var colorIndex by remember {
        mutableStateOf((0 until Palette.size).firstOrNull { it !in disabledColors } ?: 0)
    }
    val nameFocus = remember { FocusRequester() }
    val createFocus = remember { FocusRequester() }
    fun submit() {
        if (name.isNotBlank()) onSave(name.trim().take(12), note.trim().take(30), colorIndex)
    }
    DialogScrim(onClose, firstFocus = nameFocus, lastFocus = createFocus) {
        Column(
            Modifier.width(420.dp).clip(RoundedCornerShape(22.dp))
                .background(Ink.surface).border(1.dp, Ink.outline, RoundedCornerShape(22.dp))
                .padding(20.dp)
        ) {
            Text("新建清单", style = AppType.section, color = Ink.ink)
            Spacer(Modifier.height(14.dp))
            AppTextField(
                value = name,
                onValueChange = { name = it.take(12) },
                placeholder = "清单名",
                modifier = Modifier.fillMaxWidth().focusRequester(nameFocus),
                height = 44.dp,
                autoFocus = true,
                onEnter = { submit() }
            )
            Spacer(Modifier.height(10.dp))
            AppTextField(
                value = note,
                onValueChange = { note = it.take(30) },
                placeholder = "备注（可选），例如：每周一复盘",
                modifier = Modifier.fillMaxWidth(),
                height = 42.dp,
                onEnter = { submit() }
            )
            Spacer(Modifier.height(16.dp))
            Text("颜色", style = AppType.label, color = Ink.faint)
            Spacer(Modifier.height(8.dp))
            (0 until Palette.size).chunked(10).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { index ->
                        val disabled = index in disabledColors
                        val selected = index == colorIndex
                        Box(
                            Modifier.size(28.dp).clip(CircleShape)
                                .background(Palette.color(index).copy(alpha = if (disabled) 0.22f else 1f))
                                .border(
                                    2.dp,
                                    if (selected) Ink.ink else Color.Transparent,
                                    CircleShape
                                )
                                .clickable(enabled = !disabled) { colorIndex = index },
                            contentAlignment = Alignment.Center
                        ) {
                            if (selected) {
                                Text(
                                    "✓",
                                    style = AppType.micro,
                                    color = Palette.textOn(index)
                                )
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
            Spacer(Modifier.height(18.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Spacer(Modifier.weight(1f))
                ActionButton("取消", false, onClose)
                ActionButton("创建", true, modifier = Modifier.focusRequester(createFocus)) { submit() }
            }
        }
    }
}

@Composable
fun SettingsPanel(
    store: Store,
    baseIndex: Int,
    onColor: (Int) -> Unit,
    lightTheme: Boolean,
    onLightTheme: (Boolean) -> Unit,
    onChanged: () -> Unit,
    onClose: () -> Unit,
    onOpenSync: () -> Unit = {},
    desktopPrefs: DesktopPrefs? = null,
    traySupported: Boolean = true,
    onOpenReminders: (() -> Unit)? = null,
    onOpenMcp: (() -> Unit)? = null
) {
    var message by remember { mutableStateOf("") }
    var prefError by remember { mutableStateOf("") }
    val closeFocus = remember { FocusRequester() }
    val lastActionFocus = remember { FocusRequester() }
    LaunchedEffect(desktopPrefs) { desktopPrefs?.refreshAutostart() }
    DialogScrim(onClose, firstFocus = closeFocus, lastFocus = lastActionFocus) {
        Column(
            Modifier.width(560.dp).clip(RoundedCornerShape(24.dp))
                .background(Ink.surface).border(1.dp, Ink.outline, RoundedCornerShape(24.dp))
                .padding(24.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("设置", style = AppType.title, color = Ink.ink)
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.size(30.dp).clip(RoundedCornerShape(9.dp))
                        .focusRequester(closeFocus)
                        .clickable(onClick = onClose),
                    contentAlignment = Alignment.Center
                ) { Glyph(GlyphIcon.CLOSE, Ink.muted, size = 14.dp) }
            }
            Spacer(Modifier.height(20.dp))
            SectionLabel("主颜色")
            Spacer(Modifier.height(9.dp))
            Column(verticalArrangement = Arrangement.spacedBy(9.dp)) {
                (0 until Palette.size).chunked(10).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        row.forEach { index ->
                            Box(
                                Modifier.size(32.dp).clip(CircleShape).background(Palette.color(index))
                                    .clickable { onColor(index) },
                                contentAlignment = Alignment.Center
                            ) {
                                if (index == baseIndex) {
                                    Text("✓", style = AppType.meta, color = Palette.textOn(index))
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(22.dp))
            SectionLabel("外观")
            Spacer(Modifier.height(7.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ToggleChip("深色", !lightTheme, MaterialTheme.colorScheme.primary) {
                    onLightTheme(false)
                }
                ToggleChip("浅色", lightTheme, MaterialTheme.colorScheme.primary) {
                    onLightTheme(true)
                }
            }
            Spacer(Modifier.height(22.dp))
            SectionLabel("同步")
            Spacer(Modifier.height(7.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("多端同步", style = AppType.body, color = Ink.ink)
                    Text(
                        if (store.getMeta("sync_enabled") == "0") "已关闭"
                        else "共享目录 + 局域网配对；范围、配对和立即同步在「同步设置」里",
                        style = AppType.micro,
                        color = Ink.faint
                    )
                }
                Spacer(Modifier.width(8.dp))
                ActionButton("同步设置…", false, onOpenSync)
            }
            Spacer(Modifier.height(22.dp))
            SectionLabel("AI 连接")
            Spacer(Modifier.height(7.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("AI 连接（MCP）", style = AppType.body, color = Ink.ink)
                    Text(
                        "默认开启 · 读写（删除需确认）· 仅供本机回环",
                        style = AppType.micro,
                        color = Ink.faint
                    )
                }
                onOpenMcp?.let { open ->
                    Spacer(Modifier.width(8.dp))
                    ActionButton("MCP 设置…", false, open)
                }
            }
            val prefs = desktopPrefs
            if (prefs != null) {
                fun applyAutostart(value: Boolean) {
                    val result = prefs.setAutostart(value)
                    val error = result.exceptionOrNull()
                    prefError = if (error != null) {
                        "开机自启设置失败：${error.message ?: "未知错误"}"
                    } else {
                        ""
                    }
                    if (result.isSuccess) onChanged()
                }
                Spacer(Modifier.height(22.dp))
                SectionLabel("启动与后台")
                Spacer(Modifier.height(7.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("关闭窗口时最小化到托盘", style = AppType.body, color = Ink.ink)
                        if (!traySupported) {
                            Text(
                                "当前环境不支持托盘，关闭窗口会直接退出",
                                style = AppType.micro,
                                color = Ink.faint
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    if (traySupported) {
                        ToggleChip("开", prefs.closeToTray, MaterialTheme.colorScheme.primary) {
                            prefs.setCloseToTray(true)
                        }
                        Spacer(Modifier.width(6.dp))
                        ToggleChip("关", !prefs.closeToTray, MaterialTheme.colorScheme.primary) {
                            prefs.setCloseToTray(false)
                        }
                    } else {
                        DisabledChip("不可用")
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("开机自启", style = AppType.body, color = Ink.ink)
                        if (!prefs.autostartSupported) {
                            Text(
                                "仅打包版可用；开发模式不会写注册表",
                                style = AppType.micro,
                                color = Ink.faint
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    if (prefs.autostartSupported) {
                        ToggleChip("开", prefs.autostart, MaterialTheme.colorScheme.primary) {
                            applyAutostart(true)
                        }
                        Spacer(Modifier.width(6.dp))
                        ToggleChip("关", !prefs.autostart, MaterialTheme.colorScheme.primary) {
                            applyAutostart(false)
                        }
                    } else {
                        DisabledChip("不可用")
                    }
                }
                if (prefError.isNotBlank()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        prefError,
                        style = AppType.micro,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Spacer(Modifier.height(7.dp))
                Text(
                    "关闭到托盘后自动同步与提醒继续运行；真正退出请用托盘菜单「退出」。",
                    style = AppType.micro,
                    color = Ink.faint
                )
            }
            Spacer(Modifier.height(22.dp))
            SectionLabel("提醒")
            Spacer(Modifier.height(7.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        "提醒与提醒卡（任务 / 习惯 / 备忘 / 课表 / 汇总 / 番茄）",
                        style = AppType.body,
                        color = Ink.ink
                    )
                    Text(
                        "提醒偏好只保存在本机、不参与同步；关闭到托盘/开机自启可让提醒持续生效。",
                        style = AppType.micro,
                        color = Ink.faint
                    )
                }
                onOpenReminders?.let { open ->
                    Spacer(Modifier.width(8.dp))
                    ActionButton(
                        "提醒设置…",
                        false,
                        modifier = Modifier.focusRequester(lastActionFocus),
                        onClick = open
                    )
                }
            }
            Spacer(Modifier.height(18.dp))
            SectionLabel("字体")
            Spacer(Modifier.height(5.dp))
            Text(
                "把 app-regular.ttf / app-bold.ttf 放进 desktop/src/main/resources/fonts/ 即可整体换字体；找不到时用系统字体。",
                style = AppType.meta,
                color = Ink.muted
            )
            Spacer(Modifier.height(16.dp))
            Text("设备 ${store.deviceId()}", style = AppType.micro, color = Ink.faint)
        }
    }
}

@Composable
private fun DisabledChip(text: String) {
    Box(
        Modifier.clip(RoundedCornerShape(9.dp))
            .background(Ink.surfaceHigh)
            .border(1.dp, Ink.outline, RoundedCornerShape(9.dp))
            .padding(horizontal = 11.dp, vertical = 5.dp)
    ) {
        Text(text, style = AppType.meta, color = Ink.faint)
    }
}

@Composable
internal fun DialogScrim(
    onClose: () -> Unit,
    initialFocus: FocusRequester? = null,
    firstFocus: FocusRequester? = null,
    lastFocus: FocusRequester? = null,
    content: @Composable () -> Unit
) {
    val focus = LocalFocusManager.current
    val rootFocus = remember { FocusRequester() }
    var contentHasFocus by remember { mutableStateOf(false) }
    LaunchedEffect(initialFocus) {
        runCatching { (initialFocus ?: rootFocus).requestFocus() }
    }
    // 所有模态（删除/未保存/MCP/AI 确认、设置等）都从这里进入统一层栈：
    // Main 的 AWT Esc 先询问最上层，不会在弹窗打开时先关右栏。
    OverlayLayerEffect(
        key = rootFocus,
        kind = OverlayKind.Modal,
        label = "DialogScrim",
        blurPolicy = BlurPolicy.KEEP
    ) {
        onClose()
    }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.6f))
            .focusRequester(rootFocus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Escape -> {
                        onClose()
                        true
                    }
                    Key.Tab -> {
                        // 焦点陷阱：Tab 在弹层内循环，不会跑到后面的页面上
                        val dir = if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next
                        val moved = focus.moveFocus(dir)
                        if (!moved || !contentHasFocus) {
                            // moveFocus 返回成功也可能落到弹窗外的兄弟焦点；
                            // 用内容子树的 hasFocus 校验，越界则回到首/末项。
                            val fallback = if (dir == FocusDirection.Next) {
                                firstFocus ?: initialFocus
                            } else {
                                lastFocus
                            }
                            if (fallback != null) {
                                runCatching { fallback.requestFocus() }
                                if (!contentHasFocus) rootFocus.requestFocus()
                            } else {
                                rootFocus.requestFocus()
                                focus.moveFocus(dir)
                                // 最后一道保险：无论如何不把焦点留在弹窗子树之外。
                                if (!contentHasFocus) rootFocus.requestFocus()
                            }
                        }
                        true
                    }
                    else -> false
                }
            },
        contentAlignment = Alignment.Center
    ) {
        // 遮罩是独立兄弟层：点弹窗内容不会冒泡到它，无需用 disabled clickable 猜行为。
        Box(
            Modifier.fillMaxSize().pointerInput(onClose) {
                detectTapGestures(onTap = { onClose() })
            }
        )
        // 内容层自己消费落在空白处的点击；否则空白处会命中下面的遮罩兄弟层而误取消。
        Box(
            Modifier
                .pointerInput(Unit) { detectTapGestures(onTap = {}) }
                .onFocusChanged { contentHasFocus = it.hasFocus }
                .focusGroup()
        ) { content() }
    }
}

/**
 * 共享确认模态：危险动作用 error 色，初始焦点固定在取消/安全项。
 *
 * Esc、遮罩和取消按钮走 [onDismiss]；Enter 只作用在当前获得焦点的按钮，
 * 因此默认焦点在取消时不会误触发危险项。Tab 陷阱由 [DialogScrim] 提供。
 */
@Composable
internal fun QConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    cancelText: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    danger: Boolean = true,
    confirmEnabled: Boolean = true
) {
    val cancelFocus = remember { FocusRequester() }
    val confirmFocus = remember { FocusRequester() }
    DialogScrim(
        onClose = onDismiss,
        initialFocus = cancelFocus,
        firstFocus = cancelFocus,
        lastFocus = confirmFocus
    ) {
        Column(
            Modifier.width(440.dp).clip(RoundedCornerShape(CardTokens.dialogRadius))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(CardTokens.dialogRadius))
                .padding(20.dp)
        ) {
            Text(title, style = AppType.section, color = Ink.ink)
            Spacer(Modifier.height(10.dp))
            Text(
                message,
                style = AppType.body,
                color = Ink.muted,
                modifier = Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(rememberScrollState())
            )
            Spacer(Modifier.height(18.dp))
            QDialogActions {
                QButton(
                    text = cancelText,
                    role = ButtonRole.Cancel,
                    onClick = onDismiss,
                    modifier = Modifier.focusRequester(cancelFocus)
                )
                Spacer(Modifier.width(8.dp))
                QButton(
                    text = confirmText,
                    role = if (danger) ButtonRole.DestructiveConfirm else ButtonRole.Primary,
                    onClick = onConfirm,
                    modifier = Modifier.focusRequester(confirmFocus),
                    enabled = confirmEnabled
                )
            }
        }
    }
}

internal fun chooseFile(load: Boolean): File? {
    val dialog = FileDialog(
        null as Frame?,
        if (load) "选择 bundle" else "导出 bundle",
        if (load) FileDialog.LOAD else FileDialog.SAVE
    )
    dialog.file = if (load) "*.zip" else "quipo.zip"
    dialog.isVisible = true
    val dir = dialog.directory ?: return null
    val file = dialog.file ?: return null
    return File(dir, file)
}

internal fun chooseDir(): File? {
    val chooser = JFileChooser()
    chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
    chooser.dialogTitle = "选择共享目录"
    return if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
}
