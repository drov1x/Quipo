package app.quipo.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 轻量操作气泡（替代默认 Snackbar）：
 * - 紧凑胶囊、固定深灰半透明底 + 白字（浅/深主题一致，接近安卓 Toast 观感），不再是深色主题下的整条近白横条；
 * - 只包内容宽度（上限约 280dp），1.6s 自动消失；连续调用替换文本并重置计时；
 * - 由根布局底部居中挂在悬浮 dock 上方。
 */
@Stable
class ToastBubbleState internal constructor(private val scope: CoroutineScope) {
    var message by mutableStateOf("")
        private set
    var visible by mutableStateOf(false)
        private set
    private var job: Job? = null

    /** 显示一条消息；默认 1.6s 后自动收起。重复调用会替换文本并重新计时。 */
    fun show(text: String, durationMillis: Long = DEFAULT_DURATION_MS) {
        job?.cancel()
        message = text
        visible = true
        job = scope.launch {
            delay(durationMillis)
            visible = false
        }
    }

    fun hide() {
        job?.cancel()
        job = null
        visible = false
    }

    companion object {
        const val DEFAULT_DURATION_MS = 1_600L
    }
}

@Composable
fun rememberToastBubbleState(): ToastBubbleState {
    val scope = rememberCoroutineScope()
    return remember(scope) { ToastBubbleState(scope) }
}

@Composable
fun ToastBubbleHost(state: ToastBubbleState, modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(
            visible = state.visible,
            enter = fadeIn(tween(120)) + slideInVertically(tween(150)) { it / 3 },
            exit = fadeOut(tween(140)) + slideOutVertically(tween(120)) { it / 3 }
        ) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .widthIn(max = 280.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Color(0xF23A3A3C))
                    .padding(horizontal = 14.dp, vertical = 8.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite }
            ) {
                Text(
                    text = state.message,
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
