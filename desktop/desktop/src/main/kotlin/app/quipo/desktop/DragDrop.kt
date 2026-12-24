package app.quipo.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.unit.dp

/** 拖动中的卡片内容：哪些任务、显示什么字。 */
data class DragPayload(val ids: Set<String>, val label: String)

/** 跟着鼠标走的小卡片。 */
@Composable
fun DragGhost(payload: DragPayload, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(12.dp))
            .background(Ink.surfaceHigh)
            .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.65f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Glyph(GlyphIcon.QUADRANT, MaterialTheme.colorScheme.primary, size = 13.dp)
        Spacer(Modifier.width(8.dp))
        Text(payload.label, style = AppType.meta, color = Ink.ink, maxLines = 1)
        if (payload.ids.size > 1) {
            Spacer(Modifier.width(6.dp))
            Text("+${payload.ids.size - 1}", style = AppType.micro, color = MaterialTheme.colorScheme.primary)
        }
    }
}

/**
 * 同一个手势里区分「点按」和「拖动」：
 * - 位移小于 touchSlop → 点按（Ctrl 按下时 additive=true）
 * - 超过 → 进入拖动，按 root 坐标回调
 *
 * 子控件优先：如果按下/抬起已经被子控件（圆圈、太阳、方形勾选框等）消费，
 * 这里就不再把它当成卡片点按，避免「点圆圈却选中卡片」或「点卡片又触发外层格子归类」。
 * 真正的点按会消费抬起事件，防止继续冒泡给祖先。
 *
 * [toRoot] 把局部坐标换成窗口内容坐标，供落点命中测试用。
 */
suspend fun PointerInputScope.tapOrDrag(
    toRoot: (Offset) -> Offset,
    onTap: (ctrl: Boolean, shift: Boolean) -> Unit,
    onDragStart: (Offset) -> Unit,
    onDragMove: (Offset) -> Unit,
    onDragEnd: () -> Unit
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val additive = ModifierKeys.ctrl || currentEvent.keyboardModifiers.isCtrlPressed
        val shift = ModifierKeys.shift || currentEvent.keyboardModifiers.isShiftPressed
        val secondary = currentEvent.buttons.isSecondaryPressed
        var dragging = false
        var completed = false
        var tapped = false
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!dragging &&
                (change.position - down.position).getDistance() > viewConfiguration.touchSlop
            ) {
                dragging = true
                onDragStart(toRoot(down.position))
            }
            if (dragging) {
                change.consume()
                onDragMove(toRoot(change.position))
            }
            if (change.changedToUpIgnoreConsumed()) {
                completed = true
                when {
                    // 拖动结束：消费抬起，避免落到外层格子上再归类一次。
                    dragging -> change.consume()
                    // 子控件已经处理过（如点圆圈完成）：交给子控件，不再点选卡片。
                    change.isConsumed -> Unit
                    // 卡片点按：消费抬起，防止穿透给祖先（看板格子归类）。
                    else -> {
                        change.consume()
                        tapped = true
                    }
                }
                break
            }
        }
        if (dragging) onDragEnd() else if (completed && tapped && !secondary) onTap(additive, shift)
    }
}
