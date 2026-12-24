package app.quipo.ui.ai

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.quipo.ai.model.AiSessionSummary
import app.quipo.ui.theme.Space
import java.time.ZoneId

/**
 * AI 会话侧栏（竖屏右侧抽屉 / 宽屏右侧常驻栏共用）。
 *
 * 顶部是「AI 设置」「清空全部对话」等操作（远离底部 dock，不会被遮住），
 * 下面按今天/近 7 天/更早分组的会话列表（当前会话高亮、单条删除）。
 *
 * 新建对话只保留底部 `+` / 输入区入口，侧栏不再重复放「新对话」。
 */
@Composable
fun AiSessionRail(
    sessions: List<AiSessionSummary>,
    currentSessionId: String?,
    onSelect: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClearAll: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    now: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault()
) {
    val groups = remember(sessions, now, zone) { groupSessions(sessions, now, zone) }
    val shape = RoundedCornerShape(16.dp)

    Column(modifier.fillMaxHeight()) {
        // ---- 顶部：操作入口（底部常驻 dock 不会盖到这里） ----
        Text(
            text = "对话",
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = Space.l, end = Space.l, top = Space.m, bottom = Space.xs)
        )
        RailAction(
            label = "AI 设置",
            icon = { Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp)) },
            onClick = onOpenSettings
        )
        RailAction(
            label = "清空全部对话",
            icon = { Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(18.dp)) },
            enabled = sessions.isNotEmpty(),
            onClick = onClearAll
        )
        HorizontalDivider(
            modifier = Modifier.padding(horizontal = Space.m, vertical = Space.xs),
            thickness = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
        )

        if (sessions.isEmpty()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "还没有对话",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(Space.xs))
                    Text(
                        "点 + 开始新对话，或直接输入消息",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f)) {
                groups.forEach { group ->
                    item(key = "group-${group.title}") {
                        Text(
                            text = group.title,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(
                                start = Space.l,
                                end = Space.l,
                                top = Space.m,
                                bottom = Space.xs
                            )
                        )
                    }
                    items(group.sessions, key = { it.id }) { session ->
                        SessionRow(
                            session = session,
                            selected = session.id == currentSessionId,
                            onClick = { onSelect(session.id) },
                            onDelete = { onDelete(session.id) },
                            shape = shape,
                            now = now,
                            zone = zone
                        )
                    }
                }
            }
        }
        // 底部不放任何内容：常驻 dock 会盖住这一块
    }
}

@Composable
private fun SessionRow(
    session: AiSessionSummary,
    selected: Boolean,
    onClick: () -> Unit,
    onDelete: () -> Unit,
    shape: RoundedCornerShape,
    now: Long,
    zone: ZoneId
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.s, vertical = 1.dp)
            .clip(shape)
            .background(
                if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface.copy(alpha = 0f)
            )
            .clickable(onClick = onClick)
            .padding(start = Space.m, end = Space.xs, top = Space.s, bottom = Space.s),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = session.title.ifBlank { "新对话" },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.SemiBold else null,
                color = if (selected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = sessionTimeLabel(session.updatedAt, now, zone),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1
            )
        }
        IconButton(onClick = onDelete, modifier = Modifier.size(48.dp)) {
            Icon(
                Icons.Default.Delete,
                contentDescription = "删除对话",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun RailAction(
    label: String,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    val tint = if (enabled) {
        MaterialTheme.colorScheme.onSurface
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = Space.l, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically
    ) {
        androidx.compose.runtime.CompositionLocalProvider(
            androidx.compose.material3.LocalContentColor provides tint
        ) { icon() }
        Spacer(Modifier.width(Space.m))
        Text(label, style = MaterialTheme.typography.bodyMedium, color = tint)
    }
}
