package app.quipo.desktop

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

// ---------------------------------------------------------------------------
// AI 页的 UI 模型
//
// 这里是 desktop 自己的展示模型：`:ai` 的运行时类型只在 AiRuntimeController 里出现，
// 页面（AiPage）只认下面的类型。这样 UI 可以独立编译/测试，换 :ai 内部实现也不用改页面。
// ---------------------------------------------------------------------------

/** AI 页的权限模式（与 :ai 的 AiPermission 一一对应，由 controller 映射）。 */
enum class AiPermissionUi(val label: String, val shortLabel: String, val detail: String) {
    READ_WRITE(
        "读写（删除需确认）",
        "读写",
        "AI 可直接新建/修改任务和备忘；删除仍会弹窗让你确认"
    ),
    READ_ONLY(
        "只读",
        "只读",
        "AI 只能读取和回答，不能修改或删除"
    )
}

data class AiSettingsUi(
    val permission: AiPermissionUi = AiPermissionUi.READ_WRITE,
    val defaultThinkingEnabled: Boolean = true,
    val providerName: String = "DeepSeek",
    val modelName: String = "DeepSeek Flash",
    val modelId: String = "deepseek-flash"
)

/** 会话列表一行。 */
data class AiSessionUi(
    val id: String,
    val title: String,
    val updatedAt: Long
)

data class AiSessionGroup(val label: String, val sessions: List<AiSessionUi>)

enum class AiRole { USER, ASSISTANT, TOOL }

enum class AiToolStatus { RUNNING, OK, FAILED, WAITING_CONFIRM, CANCELLED }

/** 工具结果里的可跳转实体（清单/任务/备忘/习惯）。 */
data class AiEntityRefUi(
    val kind: String,
    val id: String,
    val title: String
)

data class AiToolStepUi(
    val callId: String,
    val name: String,
    val label: String,
    val summary: String? = null,
    val status: AiToolStatus = AiToolStatus.RUNNING,
    val refs: List<AiEntityRefUi> = emptyList(),
    /** 展开后的安全摘要（已有 label/summary，这里只放补充说明/错误原因）。 */
    val detail: String? = null,
    /** 工具返回的原始 JSON（可能是 `{ok,data}` 信封）；详情对话框解析展示，可能较大。 */
    val resultJson: String? = null
)

data class AiChatImageUi(
    val path: String,
    val label: String? = null
)

enum class AiErrorAction { CHECK_KEY, TOP_UP, RETRY_LATER }

data class AiChatMessageUi(
    val key: String,
    val role: AiRole,
    val text: String = "",
    val reasoning: String = "",
    /** 思考耗时（秒）；null 表示还没结束或没有思考。 */
    val thinkingSeconds: Int? = null,
    /** 该条最终回答的真实 token 用量；null/无数据时不显示。 */
    val usage: AiUsageUi? = null,
    val images: List<AiChatImageUi> = emptyList(),
    val tools: List<AiToolStepUi> = emptyList(),
    val error: String? = null,
    val errorAction: AiErrorAction? = null,
    val retryable: Boolean = false,
    val stopped: Boolean = false,
    val streaming: Boolean = false,
    /** 有工具正在等待删除确认。 */
    val awaitingDeleteConfirm: Boolean = false
)

data class AiConnectionTestUi(
    val ok: Boolean,
    val message: String,
    val balanceText: String? = null
)

data class AiUsageUi(
    val promptTokens: Int = 0,
    val cachedTokens: Int = 0,
    val completionTokens: Int = 0,
    val totalTokens: Int = 0
) {
    /** 优先用服务商给的合计；旧数据没有合计时回退输入+输出。 */
    val total: Int get() = if (totalTokens > 0) totalTokens else promptTokens + completionTokens

    /** 只有真实 usage 才展示（不造 0 数据）。 */
    val hasData: Boolean get() = total > 0 || promptTokens > 0 || completionTokens > 0
}

/** 回答下方小气泡：与 Android 同一字段集合（输入/输出），单位 tokens。 */
fun usageChipLabel(usage: AiUsageUi): String =
    "tokens ${usage.promptTokens}/${usage.completionTokens}"

/** 展开后的用量行：字段命名与单位与 Android 对齐。 */
fun usageRows(usage: AiUsageUi): List<Pair<String, String>> = listOf(
    "输入" to "${usage.promptTokens} tokens",
    "缓存命中" to "${usage.cachedTokens} tokens",
    "输出" to "${usage.completionTokens} tokens",
    "合计" to "${usage.total} tokens"
)

/** 已选待发送的图片（本地缩略图路径 + 原始文件名）。 */
data class AiPendingImageUi(
    val path: String,
    val name: String
)

/**
 * AI 页的控制器接口：状态都是 Compose 可观察属性，动作在后台执行、结果回到状态。
 * 由 AiRuntimeController（包装 :ai 的 AiRuntime）实现。
 */
interface AiUiController {
    val hasApiKey: Boolean
    val maskedApiKey: String?
    val settings: AiSettingsUi
    val sessions: List<AiSessionUi>
    val currentSessionId: String?
    val messages: List<AiChatMessageUi>
    val streaming: Boolean
    val awaitingDeleteConfirm: Boolean
    val connectionTest: AiConnectionTestUi?
    val testingConnection: Boolean
    val pendingImages: List<AiPendingImageUi>
    val imageError: String?
    /** 正在从资源管理器拖图片到窗口（AI 页显示投放遮罩）。 */
    val dragHover: Boolean
    val usage: AiUsageUi
    val toolCallCount: Int
    val writeCount: Int

    fun newChat()
    fun openSession(id: String)
    fun deleteSession(id: String)
    fun clearSessions()
    fun send(text: String)
    fun stop()
    fun retry()
    fun attachImages(files: List<java.io.File>)
    /** 从资源管理器拖入：先按格式/大小/张数预检，再交给 [attachImages]，错误合并提示。 */
    fun attachDroppedFiles(files: List<java.io.File>)
    fun removePendingImage(index: Int)
    fun dismissImageError()
    fun setDragHover(active: Boolean)
    fun saveApiKey(raw: String): Result<Unit>
    fun clearApiKey()
    fun testConnection(apiKeyOverride: String?)
    fun setPermission(permission: AiPermissionUi)
    fun setDefaultThinking(enabled: Boolean)
    /** 输入区「深度思考」开关：只影响本次/当前会话的临时选择，不写默认值。 */
    fun setThinking(enabled: Boolean)
    fun thinkingForComposer(): Boolean
}

// ---------------------------------------------------------------------------
// 会话列表分组（纯函数，可单测）
// ---------------------------------------------------------------------------

private val SESSION_TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm")
private val SESSION_DAY_FORMAT = DateTimeFormatter.ofPattern("M月d日")
private val SESSION_FULL_FORMAT = DateTimeFormatter.ofPattern("yyyy/M/d")

/**
 * 按「今天 / 近 7 天 / 更早」分组，组内按更新时间倒序。
 * 空标题统一显示为「新对话」。
 */
fun groupSessions(
    sessions: List<AiSessionUi>,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault()
): List<AiSessionGroup> {
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val grouped = linkedMapOf(
        "今天" to mutableListOf<AiSessionUi>(),
        "近 7 天" to mutableListOf<AiSessionUi>(),
        "更早" to mutableListOf<AiSessionUi>()
    )
    sessions.sortedByDescending { it.updatedAt }.forEach { session ->
        val day = Instant.ofEpochMilli(session.updatedAt).atZone(zone).toLocalDate()
        val bucket = when {
            day == today -> "今天"
            day >= today.minusDays(6) -> "近 7 天"
            else -> "更早"
        }
        grouped.getValue(bucket).add(session)
    }
    return grouped.mapNotNull { (label, items) ->
        if (items.isEmpty()) null else AiSessionGroup(label, items)
    }
}

/** 会话行右侧的短时间：今天显示时分，7 天内显示月日，更早显示年月日。 */
fun shortSessionTime(
    updatedAt: Long,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault()
): String {
    val now = Instant.ofEpochMilli(nowMillis).atZone(zone)
    val then = Instant.ofEpochMilli(updatedAt).atZone(zone)
    return when {
        then.toLocalDate() == now.toLocalDate() -> then.format(SESSION_TIME_FORMAT)
        then.toLocalDate() >= now.toLocalDate().minusDays(6) -> then.format(SESSION_DAY_FORMAT)
        else -> then.format(SESSION_FULL_FORMAT)
    }
}

/** 会话标题兜底：空标题显示「新对话」，过长截断由 UI 处理。 */
fun sessionTitle(title: String): String =
    title.trim().ifEmpty { "新对话" }

/** 空态问候语：按时段变化（与 Android 母版逐字一致，含 9–11 点「上午好」）。 */
fun greetingFor(hour: Int): String = when (hour) {
    in 5..8 -> "早上好"
    in 9..11 -> "上午好"
    in 12..13 -> "中午好"
    in 14..17 -> "下午好"
    in 18..22 -> "晚上好"
    else -> "夜深了"
}

/** 今天是几号 + 星期，例如「12月17日 星期四」（与 Android 母版一致）。 */
fun todayLabel(now: LocalDate = LocalDate.now()): String {
    val week = when (now.dayOfWeek.value) {
        1 -> "星期一"; 2 -> "星期二"; 3 -> "星期三"; 4 -> "星期四"
        5 -> "星期五"; 6 -> "星期六"; else -> "星期日"
    }
    return "${now.monthValue}月${now.dayOfMonth}日 $week"
}

// ---------------------------------------------------------------------------
// 工具/引用展示映射（纯函数，可单测）
// ---------------------------------------------------------------------------

/** 跳转芯片文案：kind 来自 :ai 的 AiEntityRef。 */
fun refChipLabel(ref: AiEntityRefUi): String {
    val title = ref.title.trim().ifEmpty { "未命名" }
    return when (ref.kind.lowercase()) {
        "list", "lists" -> "打开清单「$title」"
        "task", "tasks" -> "查看任务「$title」"
        "memo", "memos" -> "打开备忘「$title」"
        "habit", "habits" -> "查看习惯「$title」"
        "course", "courses" -> "查看课程「$title」"
        else -> "查看「$title」"
    }
}

/** 引用芯片点击后应跳到的页面：清单/任务都在日程页。 */
fun refTargetsAgenda(ref: AiEntityRefUi): Boolean =
    ref.kind.lowercase() in setOf("list", "lists", "task", "tasks")

/** 引用芯片的图标：只有清单/任务跳日程，课程/习惯/备忘各有自己的语义。 */
fun refIcon(ref: AiEntityRefUi): GlyphIcon = when (ref.kind.lowercase()) {
    "list", "lists", "task", "tasks" -> GlyphIcon.AGENDA
    "course", "courses" -> GlyphIcon.TIMETABLE
    "habit", "habits" -> GlyphIcon.CHECK_CIRCLE
    else -> GlyphIcon.MEMO
}

/** 引用芯片点击后的动作：清单/任务跳日程页；其它类型打开右侧详情。 */
enum class AiRefAction { OPEN_LIST, OPEN_TASK, SHOW_DETAIL }

fun refAction(ref: AiEntityRefUi): AiRefAction = when (ref.kind.lowercase()) {
    "list", "lists" -> AiRefAction.OPEN_LIST
    "task", "tasks" -> AiRefAction.OPEN_TASK
    else -> AiRefAction.SHOW_DETAIL
}

/** AI 页右侧唯一的栏位：本次会话或某个工具/引用详情，同一时间只开一个。 */
sealed interface AiRightPanel {
    data object Session : AiRightPanel
    data class Detail(val detail: AiDetailUi) : AiRightPanel
}

/** 右上 pill 的图标与文案（详情打开时 pill 仍显示「本次会话」，点击切到会话栏）。 */
data class AiRightPill(val icon: GlyphIcon, val text: String)

fun rightPill(panel: AiRightPanel?): AiRightPill = when (panel) {
    null -> AiRightPill(GlyphIcon.BACK, "本次会话")
    AiRightPanel.Session -> AiRightPill(GlyphIcon.CHEVRON_RIGHT, "收起")
    is AiRightPanel.Detail -> AiRightPill(GlyphIcon.BACK, "本次会话")
}

/** 工具步骤的状态图标（UI 用来选 GlyphIcon）。 */
fun toolStatusIcon(status: AiToolStatus): GlyphIcon = when (status) {
    AiToolStatus.OK -> GlyphIcon.CHECK_CIRCLE
    AiToolStatus.FAILED -> GlyphIcon.ERROR_CIRCLE
    AiToolStatus.WAITING_CONFIRM -> GlyphIcon.WARNING
    AiToolStatus.CANCELLED -> GlyphIcon.CLOSE
    AiToolStatus.RUNNING -> GlyphIcon.SPARK
}

/** 思考条文案：生成中「思考中…」，结束后「已深度思考 N 秒」。 */
fun reasoningLabel(streaming: Boolean, seconds: Int?): String = when {
    seconds != null && seconds > 0 -> "已深度思考 $seconds 秒"
    streaming -> "思考中…"
    else -> "已深度思考"
}

/** 权限切换时是否需要取消待确认删除（切只读）。 */
fun permissionRevokesAccess(permission: AiPermissionUi): Boolean =
    permission == AiPermissionUi.READ_ONLY
