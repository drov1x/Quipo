package app.quipo.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 共享输入控件规格（M-FRM-15 的 Android 基础）。
 *
 * 只定 token / 纯函数，不造新的大框架，也不强制替换现有 Material 控件；
 * B1–B6 的表单按需引用。
 */
object InputTokens {
    /** 输入框最小高度（Material 默认 56dp；统一不低于 48dp 触控）。 */
    val height = 48.dp
    val corner = 16.dp
    val border = 1.dp
    val focusRing = 2.dp
    val errorRing = 1.dp
    val touchTarget = 48.dp
    val helperSize = 12.sp

    /**
     * 边框色优先级：错误 > 聚焦 > 禁用 > 默认。
     * 纯函数便于单测；颜色由调用方从主题传入。
     */
    fun borderColor(
        enabled: Boolean,
        focused: Boolean,
        error: Boolean,
        outline: Color,
        outlineVariant: Color,
        primary: Color,
        errorColor: Color
    ): Color = when {
        error -> errorColor
        focused -> primary
        !enabled -> outlineVariant
        else -> outline
    }

    @Composable
    fun containerColor(): Color = MaterialTheme.colorScheme.surfaceContainerLow

    @Composable
    fun contentColor(enabled: Boolean): Color =
        if (enabled) MaterialTheme.colorScheme.onSurface
        else MaterialTheme.colorScheme.onSurfaceVariant

    @Composable
    fun helperColor(error: Boolean): Color =
        if (error) MaterialTheme.colorScheme.error
        else MaterialTheme.colorScheme.onSurfaceVariant
}
