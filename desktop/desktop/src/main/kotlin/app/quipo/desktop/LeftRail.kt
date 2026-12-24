package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.quipo.core.Merger

/**
 * 左栏（占比 0.2）：智能列表 + 清单。
 * 只负责“去哪看”，不承担任何标题/统计——标题在中栏，统计在右栏。
 */
@Composable
fun LeftRail(
    scope: Scope,
    lists: List<Merger.Entity>,
    tasks: List<Merger.Entity>,
    myDayMarks: MyDayMarks = MyDayMarks(),
    /** App 级今天（跨天刷新）；默认本地今天保持旧调用兼容。 */
    today: java.time.LocalDate = java.time.LocalDate.now(),
    /** 回收站条目数（固定导航入口的角标）。 */
    trashCount: Int = 0,
    /** 当前右栏是否正在显示回收站。 */
    trashSelected: Boolean = false,
    onTrash: () -> Unit = {},
    onScope: (Scope) -> Unit,
    onNewList: () -> Unit,
    modifier: Modifier = Modifier
) {
    val pending = tasks.filter { !isDone(it) }
    fun pendingIn(scope: Scope): Int = filterByScope(tasks, scope, myDayMarks, today).count { !isDone(it) }
    val smart = listOf(
        SmartItem(Scope.MyDay, "我的一天", GlyphIcon.SUN, pendingIn(Scope.MyDay), "今日待办"),
        SmartItem(Scope.Inbox, "收件箱", GlyphIcon.TRAY, pendingIn(Scope.Inbox), "未固定的日程"),
        SmartItem(Scope.All, "全部", GlyphIcon.AGENDA, tasks.size, "全部日程"),
        SmartItem(Scope.Pending, "未完成", GlyphIcon.CIRCLE, pending.size),
        SmartItem(Scope.Done, "已完成", GlyphIcon.CHECK, tasks.count { isDone(it) }),
        SmartItem(Scope.Past7, "过去七天", GlyphIcon.BACK7, tasks.count { d ->
            dueDate(d)?.let { it.isBefore(today) && !it.isBefore(today.minusDays(7)) } == true
        }),
        SmartItem(Scope.Next7, "未来七天", GlyphIcon.NEXT7, tasks.count { d ->
            dueDate(d)?.let { !it.isBefore(today) && it.isBefore(today.plusDays(7)) } == true
        })
    )

    // 固定项带副标题后行高 46dp；整栏可滚，最小窗口下也不裁切。
    Column(
        modifier.fillMaxHeight()
            .verticalScroll(rememberScrollState())
            // 留白必须在滚动内容内：padding 放在 verticalScroll 外侧会让 viewport
            // 从内容边缘起，首行 focusRing 外扩的 2dp 被裁掉。
            .padding(start = 20.dp, end = 12.dp, top = 10.dp, bottom = 10.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            smart.forEach { item ->
                RailItem(
                    icon = item.icon,
                    label = item.label,
                    subtitle = item.subtitle,
                    count = item.count,
                    selected = scope == item.scope,
                    onClick = { onScope(item.scope) }
                )
            }
        }

        // 固定导航：位于智能列表之后、活动清单之前（用户确认的位置）。
        Spacer(Modifier.height(10.dp))
        RailItem(
            icon = GlyphIcon.TRASH,
            label = "回收站",
            subtitle = "保留30天内删除的日程",
            count = trashCount,
            selected = trashSelected,
            onClick = onTrash
        )
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            RailLabel("清单")
            Spacer(Modifier.weight(1f))
            RailIconButton(GlyphIcon.PLUS, onClick = onNewList)
            Spacer(Modifier.width(4.dp))
        }
        Spacer(Modifier.height(2.dp))
        Column(verticalArrangement = Arrangement.spacedBy(1.dp)) {
            lists.forEach { list ->
                val name = list.data["name"]?.toString() ?: "清单"
                val color = Palette.color((list.data["color"] as? Number)?.toInt() ?: 0)
                RailItem(
                    label = name,
                    subtitle = list.data["note"]?.toString()?.ifBlank { null },
                    count = pending.count { it.data["listUuid"] == list.id },
                    selected = scope == Scope.ListScope(list.id),
                    onClick = { onScope(Scope.ListScope(list.id)) },
                    leading = { ListDot(color, 9.dp) }
                )
            }
            if (lists.isEmpty()) {
                Text(
                    "还没有清单",
                    style = AppType.meta,
                    color = Ink.faint,
                    modifier = Modifier.padding(start = 12.dp, top = 6.dp)
                )
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}

private data class SmartItem(
    val scope: Scope,
    val label: String,
    val icon: GlyphIcon,
    val count: Int,
    val subtitle: String? = null
)

@Composable
internal fun RailLabel(text: String) {
    Text(
        text,
        style = AppType.micro,
        color = Ink.faint,
        modifier = Modifier.padding(start = 12.dp, bottom = 6.dp)
    )
}

@Composable
internal fun RailItem(
    label: String,
    subtitle: String? = null,
    count: Int,
    selected: Boolean,
    onClick: () -> Unit,
    icon: GlyphIcon? = null,
    leading: (@Composable () -> Unit)? = null,
    /** 悬停时在行尾显示删除按钮（AI 会话列表用）。 */
    onDelete: (() -> Unit)? = null
) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    var rowFocused by remember { mutableStateOf(false) }
    val deleteSource = remember { MutableInteractionSource() }
    var deleteFocused by remember { mutableStateOf(false) }
    val selectedContainer = MaterialTheme.colorScheme.primaryContainer
    val onSelectedContainer = MaterialTheme.colorScheme.onPrimaryContainer
    val tint = when {
        selected -> onSelectedContainer
        hovered -> Ink.ink
        else -> Ink.muted
    }
    Row(
        Modifier
            .fillMaxWidth()
            .height(if (subtitle != null) 46.dp else 38.dp)
            // 焦点环画在自身边界外，必须放在 clip 之前才不被行圆角裁剪。
            .focusRing(
                visible = rowFocused,
                color = MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                radius = 11.dp,
                width = ButtonTokens.focusRingWidth,
                offset = 1.dp
            )
            .clip(RoundedCornerShape(11.dp))
            .background(
                when {
                    selected -> selectedContainer
                    hovered -> Ink.ink.copy(alpha = 0.05f)
                    else -> Color.Transparent
                }
            )
            .onFocusChanged { rowFocused = it.isFocused }
            .hoverable(source)
            .clickable(interactionSource = source, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        when {
            leading != null -> leading()
            icon != null -> Glyph(icon, tint, size = 16.dp)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                label,
                style = AppType.body.copy(
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                ),
                color = if (selected) onSelectedContainer else Ink.ink.copy(alpha = 0.92f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = AppType.micro,
                    color = if (selected) onSelectedContainer.copy(alpha = 0.72f) else Ink.faint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (count > 0) {
            Text(
                "$count",
                style = AppType.micro,
                color = if (selected) onSelectedContainer.copy(alpha = 0.72f) else Ink.faint
            )
        }
        if (onDelete != null) {
            // 始终参与组合与 Tab 顺序，只在悬停/聚焦时可见：鼠标行为不变，键盘与读屏可达。
            val deleteVisible = railDeleteVisible(hovered, rowFocused || deleteFocused)
            Box(
                Modifier.size(22.dp)
                    .alpha(if (deleteVisible) 1f else 0f)
                    .focusRing(
                        visible = deleteFocused,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = ButtonTokens.focusRingAlpha),
                        radius = 6.dp,
                        width = 1.5.dp,
                        offset = 1.dp
                    )
                    .clip(RoundedCornerShape(6.dp))
                    .onFocusChanged { deleteFocused = it.isFocused }
                    .semantics {
                        contentDescription = "删除「$label」"
                        role = Role.Button
                    }
                    .clickable(interactionSource = deleteSource, indication = null, onClick = onDelete),
                contentAlignment = Alignment.Center
            ) { Glyph(GlyphIcon.CLOSE, Ink.faint, size = 11.dp) }
        }
    }
}

/** 会话行删除按钮可见性：悬停或键盘聚焦时出现，隐藏时仍保留在 Tab 顺序中。 */
internal fun railDeleteVisible(hovered: Boolean, focused: Boolean): Boolean = hovered || focused

@Composable
private fun RailIconButton(icon: GlyphIcon, onClick: () -> Unit) {
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    Box(
        Modifier
            .size(24.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(if (hovered) Ink.ink.copy(alpha = 0.06f) else Color.Transparent)
            .hoverable(source)
            .clickable(interactionSource = source, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Glyph(icon, if (hovered) Ink.ink else Ink.faint, size = 14.dp)
    }
}
