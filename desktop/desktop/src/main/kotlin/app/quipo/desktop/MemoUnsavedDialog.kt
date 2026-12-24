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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Main 与 MemoPage 之间传递的「离开备忘页」请求；MemoPage 消费后清空。
 *
 * [pageSwitch]：Dock/提醒等要求切到别的页；[exit]：窗口关闭或托盘退出。
 */
class MemoLeaveRequests {
    var pageSwitch by mutableStateOf<Page?>(null)
    var exit by mutableStateOf(false)

    /**
     * 放弃离开的计数：用户点「继续编辑」或保存失败时递增。
     * Main 只据此清掉 Dock/提醒等挂起的后续收尾，不在保存过程中提前清。
     */
    var aborted by mutableStateOf(0)
}

/**
 * QA 用：`SM_MEMO_QA_RECTS=1` 时打印控件在窗口内的像素坐标，
 * 便于真实鼠标点击测试（与 MemoMarkdownEditor 里的同名机制一致）。不设置时是空操作。
 */
private var qaRootPrinted: androidx.compose.ui.unit.IntSize? = null

@Composable
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
internal fun Modifier.qaRect(tag: String): Modifier {
    if (System.getenv("SM_MEMO_QA_RECTS") != "1") return this
    // 坐标空间 = Compose 窗口内容像素；同时打印根尺寸，QA 脚本按它把窗口坐标换算到屏幕。
    val root = LocalWindowInfo.current.containerSize
    if (root != qaRootPrinted) {
        qaRootPrinted = root
        println("QA_ROOT ${root.width}x${root.height}")
    }
    return this.onGloballyPositioned { coords ->
        val rect = coords.boundsInWindow()
        println(
            "QA_RECT $tag=${rect.left.toInt()},${rect.top.toInt()}," +
                "${rect.right.toInt()},${rect.bottom.toInt()}"
        )
    }
}

/**
 * 「有未保存的修改」确认框。
 *
 * 默认动作是安全的「继续编辑」：Esc、Enter（按钮默认焦点）和点击遮罩都回到编辑；
 * 只有明确点「放弃修改」才丢弃改动并执行挂起的离开动作。
 * 传入 [onSave] 时提供第三个「保存」选项：保存成功后由调用方执行挂起的离开动作，
 * 校验失败则停留在编辑器里显示错误。
 */
@Composable
fun MemoUnsavedDialog(
    onContinue: () -> Unit,
    onDiscard: () -> Unit,
    onSave: (() -> Unit)? = null
) {
    val continueFocus = remember { FocusRequester() }
    val discardFocus = remember { FocusRequester() }
    val saveFocus = remember { FocusRequester() }
    DialogScrim(
        onClose = onContinue,
        initialFocus = continueFocus,
        firstFocus = continueFocus,
        lastFocus = if (onSave != null) saveFocus else discardFocus
    ) {
        Column(
            Modifier.width(430.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(Ink.surface)
                .border(1.dp, Ink.outline, RoundedCornerShape(20.dp))
                .padding(22.dp)
        ) {
            Text("有未保存的修改", style = AppType.title, color = Ink.ink)
            Spacer(Modifier.height(8.dp))
            Text(
                "当前编辑内容的修改尚未保存，关闭后会丢失。",
                style = AppType.body,
                color = Ink.muted
            )
            Spacer(Modifier.height(18.dp))
            QDialogActions {
                Box(Modifier.qaRect("unsaved_continue")) {
                    QButton(
                        text = "继续编辑",
                        role = ButtonRole.Cancel,
                        modifier = Modifier.focusRequester(continueFocus),
                        onClick = onContinue
                    )
                }
                Spacer(Modifier.width(10.dp))
                Box(Modifier.qaRect("unsaved_discard")) {
                    QButton(
                        "放弃修改",
                        ButtonRole.DestructiveConfirm,
                        onClick = onDiscard,
                        modifier = Modifier.focusRequester(discardFocus)
                    )
                }
                if (onSave != null) {
                    Spacer(Modifier.width(10.dp))
                    Box(Modifier.qaRect("unsaved_save")) {
                        QButton(
                            "保存",
                            ButtonRole.Primary,
                            onClick = onSave,
                            modifier = Modifier.focusRequester(saveFocus)
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                if (onSave != null) {
                    "Esc、Enter 或点击遮罩都会回到编辑；「保存」会先保存再离开，「放弃修改」会丢弃改动。"
                } else {
                    "Esc、Enter 或点击遮罩都会回到编辑；只有「放弃修改」会丢弃改动。"
                },
                style = AppType.label,
                color = Ink.muted
            )
        }
    }
}
