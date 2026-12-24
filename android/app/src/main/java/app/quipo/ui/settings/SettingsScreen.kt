package app.quipo.ui.settings

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.quipo.ui.theme.ListPalette
import app.quipo.ui.theme.Space
import app.quipo.ai.AiRuntime
import app.quipo.ai.AiUiState
import app.quipo.ui.Routes
import app.quipo.ui.ai.AiApiKeyDialog
import app.quipo.ui.ai.AiPermissionChips
import app.quipo.data.BackupCodec
import app.quipo.data.BackupData
import app.quipo.data.BackupManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置主页。
 *
 * 分两层：
 * - 一级：分区标题（外观 / 日程卡片 / 课表）
 * - 二级：分区里的条目，成组放在圆角卡片里；需要细调的跳转到二级页
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    baseColorIndex: Int,
    themeMode: Int,
    onThemeModeChange: (Int) -> Unit,
    onBaseColorChange: (Int) -> Unit,
    dockIds: List<String>,
    onDockChange: (List<String>) -> Unit,
    onOpenRoute: (String) -> Unit = {},
    onOpenSyncPairing: () -> Unit = {},
    onOpenSyncOptions: () -> Unit = {},
    onOpenReminders: () -> Unit = {},
    onNewTask: () -> Unit = {},
    onNewHabit: () -> Unit = {},
    onOpenViewMode: (Int) -> Unit = {},
    onOpenCardStyle: () -> Unit,
    onOpenTimetable: () -> Unit,
    onOpenTimetableSettings: () -> Unit,
    /** AI 核心门面；为 null 时不显示 AI 分区（预览/测试可省略）。 */
    aiRuntime: AiRuntime? = null,
    /** 打开 AI 助手页（AI 不在底栏时的入口）。 */
    onOpenAi: () -> Unit = {},
    /** 操作反馈（导出/导入结果）：接到根部的紧凑气泡。 */
    onNotify: (String) -> Unit = {},
    /** 备份恢复成功后的收尾（刷新课表内存态 + 重建提醒）。 */
    onRestored: () -> Unit = {},
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var pendingImport by remember { mutableStateOf<BackupData?>(null) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val json = BackupManager.exportJson(context)
                    val out = context.contentResolver.openOutputStream(uri)
                        ?: error("无法写入所选文件")
                    out.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                }
            }
            busy = false
            onNotify(
                if (result.isSuccess) "备份已导出"
                else "导出失败：${result.exceptionOrNull()?.message ?: "未知错误"}"
            )
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    val text = context.contentResolver.openInputStream(uri)
                        ?.bufferedReader(Charsets.UTF_8)
                        ?.use { it.readText() }
                        ?: error("无法读取所选文件")
                    BackupCodec.decode(text)
                }
            }
            busy = false
            val data = result.getOrNull()
            if (data == null) {
                onNotify("导入失败：${result.exceptionOrNull()?.message ?: "文件格式不正确"}")
            } else {
                pendingImport = data
            }
        }
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("设置", style = MaterialTheme.typography.titleLarge) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        // 宽屏左右留白加大，把内容压到 ~800dp 宽，不然每行都被拉得很长
        val isWide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 720
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (isWide) 200.dp else Space.pageGutter)
        ) {
            SectionHeader("账号同步")
            SettingsGroup {
                SettingsItem(
                    title = "设置配对码",
                    subtitle = "和另一台设备互认，之后自动同步",
                    onClick = onOpenSyncPairing
                )
                Divider()
                SettingsItem(
                    title = "同步选项",
                    subtitle = "是否启用、自动同步、同步哪些内容",
                    onClick = onOpenSyncOptions
                )
            }

            SectionHeader("提醒")
            SettingsGroup {
                SettingsItem(
                    title = "提醒设置",
                    subtitle = "提示音 / 闹铃 / 免打扰 / 可靠性检查",
                    onClick = onOpenReminders
                )
            }

            SectionHeader("外观")

            SettingsGroup {
                Column(Modifier.padding(Space.m)) {
                    Text(
                        text = "主题模式",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(Space.s))
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                        listOf(0 to "跟随系统", 1 to "浅色", 2 to "深色").forEach { (mode, label) ->
                            Chip(label, themeMode == mode) { onThemeModeChange(mode) }
                        }
                    }
                }

                Divider()

                Column(Modifier.padding(Space.m)) {
                    Text(
                        text = "主颜色",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(Space.xxs))
                    Text(
                        text = "用于「全部」清单、按钮与选中态；撞色的清单会自动让位。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(Space.s))
                    ListPalette.colors.indices.chunked(9).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(Space.s)) {
                            row.forEach { index ->
                                ColorOption(
                                    color = ListPalette.colors[index],
                                    selected = index == baseColorIndex,
                                    onClick = { onBaseColorChange(index) }
                                )
                            }
                        }
                        Spacer(Modifier.height(Space.s))
                    }
                }

                Divider()

                SettingsItem(
                    title = "日程样式",
                    subtitle = "阴影/外发光、右缘渐变、右下光弧，可预览对比",
                    onClick = onOpenCardStyle
                )
            }

            SectionHeader("底栏")

            SettingsGroup {
                Column(Modifier.padding(Space.m)) {
                    Text(
                        text = "底栏页面",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(Modifier.height(Space.xxs))
                    Text(
                        text = "日程固定；其余最多再放 4 个，没放进底栏的会出现在各自分区里。",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(Space.s))
                    // 换行排列，5 个芯片才不会挤出屏幕
                    FlowRow(
                        maxItemsInEachRow = 3,
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                        verticalArrangement = Arrangement.spacedBy(Space.s)
                    ) {
                        listOf(
                            app.quipo.ui.Routes.AGENDA to "日程",
                            app.quipo.ui.Routes.MONTH to "视图",
                            app.quipo.ui.Routes.QUADRANT to "四象限",
                            app.quipo.ui.Routes.POMODORO to "番茄钟",
                            app.quipo.ui.Routes.TIMETABLE to "课表",
                            app.quipo.ui.Routes.MEMO to "备忘",
                            app.quipo.ui.Routes.AI to "AI"
                        ).forEach { (id, label) ->
                            val isAgenda = id == app.quipo.ui.Routes.AGENDA
                            val selected = id in dockIds
                            if (isAgenda) {
                                // 日程里挂着设置入口，固定挂在底栏。复用 Chip 保证高度一致
                                Chip("$label · 固定", selected = true, enabled = false) {}
                            } else {
                                Chip(label, selected) {
                                val next = if (selected) {
                                    // 最少 4 个：少于等于 4 时不允许再取消
                                    if (dockIds.size > 4) dockIds - id else dockIds
                                } else {
                                    // 最多 5 个
                                    if (dockIds.size < 5) dockIds + id else dockIds
                                }
                                if (next != dockIds) onDockChange(next)
                                }
                            }
                        }
                    }
                }
            }

            /*
             * AI 分区：仅当 AI 不在底栏时显示（与备忘/课表规则一致）。
             * 里面只放「打开」「配置 Key」「权限」「默认深度思考」；
             * 不放「新建对话」之类的重复入口。
             */
            if (aiRuntime != null && Routes.AI !in dockIds) {
                AiSettingsSection(
                    runtime = aiRuntime,
                    onOpenAi = onOpenAi
                )
            }

            // 视图页在底栏时，整个分区隐藏
            if (app.quipo.ui.Routes.MONTH !in dockIds) {
            SectionHeader("视图")
            SettingsGroup {
                SettingsItem(
                    title = "打开月视图",
                    subtitle = "整月网格，按天查看",
                    onClick = { onOpenViewMode(0) }
                )
                Divider()
                SettingsItem(
                    title = "打开周视图",
                    subtitle = "一周七列 + 时间轴",
                    onClick = { onOpenViewMode(1) }
                )
                Divider()
                SettingsItem(
                    title = "打开日视图",
                    subtitle = "单日时间轴 + 当天日程",
                    onClick = { onOpenViewMode(2) }
                )
            }
            }

            // 页面已经在底栏时，连一级标题一起隐藏
            if (app.quipo.ui.Routes.QUADRANT !in dockIds) {
                SectionHeader("四象限")
                SettingsGroup {
                    SettingsItem(
                        title = "打开四象限",
                        subtitle = "重要 / 紧急四个分区",
                        onClick = { onOpenRoute(app.quipo.ui.Routes.QUADRANT) }
                    )
                }
            }

            if (app.quipo.ui.Routes.POMODORO !in dockIds) {
                SectionHeader("番茄钟")
                SettingsGroup {
                    SettingsItem(
                        title = "打开番茄钟",
                        subtitle = "专注计时与休息",
                        onClick = { onOpenRoute(app.quipo.ui.Routes.POMODORO) }
                    )
                    Divider()
                    SettingsItem(
                        title = "白噪音",
                        subtitle = "专注时播放背景音，可选场景与音量",
                        onClick = { onOpenRoute(app.quipo.ui.Routes.WHITE_NOISE) }
                    )
                }
            }

            // 备忘页在底栏时，整个分区（含「新建习惯」）一起隐藏，否则会出现
            // 「打开备忘」已经消失、但「新建习惯」还留着的半截分区。
            if (app.quipo.ui.Routes.MEMO !in dockIds) {
                SectionHeader("备忘")
                SettingsGroup {
                    SettingsItem(
                        title = "新建习惯",
                        subtitle = "名称、提醒时间、重复方式",
                        onClick = onNewHabit
                    )
                    Divider()
                    SettingsItem(
                        title = "打开备忘",
                        subtitle = "习惯打卡与备忘录，这个页面现在不在底栏上",
                        onClick = { onOpenRoute(app.quipo.ui.Routes.MEMO) }
                    )
                }
            }

            // 课表放进底栏后，课表设置从课表页里的齿轮进入，这里整块隐藏
            if (app.quipo.ui.Routes.TIMETABLE !in dockIds) {
                SectionHeader("课表")
                SettingsGroup {
                    SettingsItem(
                        title = "打开课表",
                        subtitle = "一周课程网格，点格子添加",
                        onClick = onOpenTimetable
                    )
                    Divider()
                    SettingsItem(
                        title = "课表设置",
                        subtitle = "学期起点、总周数、节次与作息",
                        onClick = onOpenTimetableSettings
                    )
                }
            }

            SectionHeader("数据与备份")
            SettingsGroup {
                SettingsItem(
                    title = "导出备份",
                    subtitle = "日程 / 清单 / 习惯 / 备忘 / 课表 / 番茄记录 → JSON 文件",
                    onClick = {
                        if (!busy) {
                            exportLauncher.launch("quipo-backup.json")
                        }
                    }
                )
                Divider()
                SettingsItem(
                    title = "导入备份",
                    subtitle = "仅在新装或清空数据后恢复；不含同步配对信息",
                    onClick = {
                        if (!busy) {
                            importLauncher.launch(arrayOf("application/json", "*/*"))
                        }
                    }
                )
            }

            Spacer(Modifier.height(Space.xxl))
            Text(
                text = "颜色来源 Radix Colors；四象限的红/蓝/琥珀/绿是语义色，不随主色变化。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(Space.xxl))
        }
    }

    pendingImport?.let { data ->
        val total = data.tasks.size + data.subtasks.size + data.lists.size +
            data.promotions.size + data.mydayDismissed.size + data.habits.size +
            data.habitLogs.size + data.memos.size + data.courses.size +
            data.timetableArchives.size + data.pomodoroSessions.size
        AlertDialog(
            onDismissRequest = { if (!busy) pendingImport = null },
            title = { Text("导入备份") },
            text = {
                Text(
                    "备份里有 $total 条数据。恢复会把它们写入本机；" +
                        "仅支持本机当前没有用户数据时导入（新装/清空数据后），" +
                        "不会导入同步配对信息。继续恢复吗？"
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        pendingImport = null
                        busy = true
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                BackupManager.restore(context, data)
                            }
                            busy = false
                            if (result.success) {
                                onRestored()
                                onNotify("已恢复 ${result.totalRows} 条数据")
                            } else {
                                onNotify(result.message)
                            }
                        }
                    }
                ) { Text("恢复") }
            },
            dismissButton = {
                TextButton(enabled = !busy, onClick = { pendingImport = null }) { Text("取消") }
            }
        )
    }
}

/** 一级标题：分区名，和下面的条目拉开层级。 */
@Composable
internal fun SectionHeader(text: String) {
    Spacer(Modifier.height(Space.l))
    Text(
        text = text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold
    )
    Spacer(Modifier.height(Space.s))
}

/** 二级：一组条目包在一个圆角容器里。 */
@Composable
internal fun SettingsGroup(content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(content = content)
    }
}

@Composable
internal fun Divider() {
    HorizontalDivider(
        modifier = Modifier.padding(start = Space.m, end = Space.m),
        thickness = 1.dp,
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
    )
}

@Composable
private fun SettingsItem(title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Space.m, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
internal fun Chip(
    label: String,
    selected: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    FilterChip(
        selected = selected,
        enabled = enabled,
        onClick = onClick,
        label = { Text(label) },
        shape = MaterialTheme.shapes.small,
        colors = FilterChipDefaults.filterChipColors(
            containerColor = MaterialTheme.colorScheme.surface,
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    )
}

@Composable
internal fun ColorOption(color: androidx.compose.ui.graphics.Color, selected: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(color)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        if (selected) {
            Text(
                text = "✓",
                style = MaterialTheme.typography.titleMedium,
                color = androidx.compose.ui.graphics.Color.White,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

/**
 * 设置页的 AI 分区：只在 AI 不在底栏时出现。
 *
 * 直接读 [AiRuntime] 的状态，避免把一个门面拆成十几个回调参数；
 * Key 的输入/测试/保存/清除复用 AI 页同一个弹窗。
 */
@Composable
private fun AiSettingsSection(runtime: AiRuntime, onOpenAi: () -> Unit) {
    val state: AiUiState by runtime.state.collectAsStateWithLifecycle()
    var showKeyDialog by remember { mutableStateOf(false) }

    SectionHeader("AI 助手")
    SettingsGroup {
        SettingsItem(
            title = "打开 AI 助手",
            subtitle = "对话、识图、读写你的日程",
            onClick = onOpenAi
        )
        Divider()
        SettingsItem(
            title = "配置 DeepSeek API Key",
            subtitle = if (state.hasApiKey) {
                "已保存 ${state.maskedApiKey}，点此更换或清除"
            } else {
                "尚未配置；Key 只保存在本机"
            },
            onClick = { showKeyDialog = true }
        )
        Divider()
        Column(Modifier.padding(Space.m)) {
            Text(
                text = "权限",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Spacer(Modifier.height(Space.xs))
            AiPermissionChips(
                permission = state.permission,
                onSelect = {
                    runtime.cancelPendingDelete()
                    runtime.cancelPendingTimetableStart()
                    runtime.updatePermission(it)
                }
            )
        }
        Divider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.m, vertical = Space.s),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    "默认深度思考",
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    "更准确、稍慢；输入区可临时关闭",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            androidx.compose.material3.Switch(
                checked = state.settings.defaultThinkingEnabled,
                onCheckedChange = { runtime.setDefaultThinking(it) }
            )
        }
    }

    if (showKeyDialog) {
        AiApiKeyDialog(
            runtime = runtime,
            state = state,
            onDismiss = { showKeyDialog = false }
        )
    }
}
