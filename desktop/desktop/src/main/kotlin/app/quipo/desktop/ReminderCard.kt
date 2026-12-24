package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import java.awt.GraphicsEnvironment

/**
 * 提醒卡：Windows 托盘气泡没有动作按钮，所以到点的提醒用一张置顶小卡承载
 * 「完成 / 稍后 / 打开 / 关闭」。纯 UI 模型，不依赖提醒引擎，方便预览与测试。
 */
data class ReminderCardUi(
    val id: Long,
    /** 类型短名：TASK / HABIT / MEMO / COURSE / DIGEST / POMODORO */
    val type: String,
    val refId: String = "",
    val slot: Long = 0L,
    val label: String,
    val title: String,
    val body: String,
    /** SILENT / NOTIFICATION / ALARM */
    val strength: String,
    val alwaysOnTop: Boolean,
    /** 是否把窗口拉到前台抢焦点（闹铃声）。 */
    val urgent: Boolean,
    val canComplete: Boolean,
    val canSnooze: Boolean,
    val completeLabel: String,
    val snoozeMinutes: Int,
    val createdAt: Long,
    /** 重复任务：这张卡对应 occurrence 的 epochDay；普通提醒为 null。 */
    val occurrenceDay: Long? = null,
    /** 重复任务：occurrence 所属任务 uuid；普通提醒为空。 */
    val occurrenceTaskUuid: String = ""
)

@Composable
fun ReminderCardWindow(
    card: ReminderCardUi,
    index: Int,
    onComplete: () -> Unit,
    onSnooze: () -> Unit,
    onDismiss: () -> Unit,
    onOpen: () -> Unit
) {
    val area = remember { runCatching { GraphicsEnvironment.getLocalGraphicsEnvironment().maximumWindowBounds }.getOrNull() }
    val position = remember(area) {
        if (area == null) {
            WindowPosition(Alignment.BottomEnd)
        } else {
            val x = area.x + area.width - 424
            val y = (area.y + area.height - 224 - (index.coerceAtMost(4) * 186)).coerceAtLeast(area.y + 8)
            WindowPosition(x.dp, y.dp)
        }
    }
    val state = rememberWindowState(width = 400.dp, height = 196.dp, position = position)
    val alarm = card.strength == "ALARM"
    val silent = card.strength == "SILENT"
    Window(
        onCloseRequest = onDismiss,
        state = state,
        visible = true,
        title = card.title.ifBlank { "提醒" },
        undecorated = true,
        resizable = false,
        alwaysOnTop = card.alwaysOnTop,
        focusable = true
    ) {
        LaunchedEffect(card.urgent) {
            runCatching {
                val bg = Ink.surface
                window.background = java.awt.Color(
                    (bg.red * 255).toInt(), (bg.green * 255).toInt(), (bg.blue * 255).toInt()
                )
            }
            runCatching { window.toFront() }
            if (card.urgent) runCatching { window.requestFocus() }
        }
        Column(
            Modifier.fillMaxSize().background(Ink.surface)
                .border(
                    1.dp,
                    if (alarm) Ink.overdue.copy(alpha = 0.7f) else Ink.outline,
                    RoundedCornerShape(16.dp)
                )
                .padding(horizontal = 18.dp, vertical = 14.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.clip(RoundedCornerShape(6.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.18f))
                        .padding(horizontal = 7.dp, vertical = 3.dp)
                ) {
                    Text(
                        card.label,
                        style = AppType.micro.copy(fontWeight = FontWeight.Medium),
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                if (alarm || silent) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        if (alarm) "闹铃" else "静默",
                        style = AppType.micro,
                        color = if (alarm) Ink.overdue else Ink.faint
                    )
                }
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.size(26.dp).clip(RoundedCornerShape(8.dp)).clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center
                ) { Glyph(GlyphIcon.CLOSE, Ink.muted, size = 12.dp) }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                card.title.ifBlank { "提醒" },
                style = AppType.section.copy(fontWeight = FontWeight.SemiBold),
                color = Ink.ink,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(onClick = onOpen)
            )
            Spacer(Modifier.height(4.dp))
            Text(
                card.body.ifBlank { "到时间了" },
                style = AppType.body,
                color = Ink.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(onClick = onOpen)
            )
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (card.canComplete) {
                    ActionButton(card.completeLabel, true, onComplete)
                }
                if (card.canSnooze) {
                    ActionButton("稍后 ${card.snoozeMinutes} 分钟", false, onSnooze)
                }
                Spacer(Modifier.weight(1f))
                Text(
                    "打开",
                    style = AppType.meta.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onOpen)
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                )
            }
        }
    }
}
