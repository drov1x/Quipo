package app.quipo.ui.ai

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

/**
 * AI 页用到的自绘小图标。
 *
 * 只依赖 material-icons-core（仓库没有引入 icons-extended），所以图片/停止/思考这类
 * 图标用 Canvas 画，风格与应用里其它自绘图标（DockGlyph、QuadrantGlyph）一致。
 */

/** 图片图标：圆角相框 + 山 + 太阳。 */
@Composable
fun AiImageGlyph(tint: Color, modifier: Modifier = Modifier, size: Int = 20) {
    Canvas(modifier.size(size.dp)) {
        val stroke = 1.6.dp.toPx()
        val w = this.size.width
        val h = this.size.height
        drawRoundRect(
            color = tint,
            topLeft = Offset(stroke / 2f, stroke / 2f),
            size = Size(w - stroke, h - stroke),
            cornerRadius = CornerRadius(4.dp.toPx()),
            style = Stroke(width = stroke)
        )
        // 太阳
        drawCircle(tint, radius = w * 0.09f, center = Offset(w * 0.32f, h * 0.32f))
        // 山
        val path = Path().apply {
            moveTo(w * 0.14f, h * 0.78f)
            lineTo(w * 0.42f, h * 0.46f)
            lineTo(w * 0.60f, h * 0.66f)
            lineTo(w * 0.72f, h * 0.55f)
            lineTo(w * 0.88f, h * 0.78f)
            close()
        }
        drawPath(path, tint)
    }
}

/** 停止图标：实心圆角方块。 */
@Composable
fun AiStopGlyph(tint: Color, modifier: Modifier = Modifier, size: Int = 16) {
    Canvas(modifier.size(size.dp)) {
        drawRoundRect(
            color = tint,
            size = this.size,
            cornerRadius = CornerRadius(3.dp.toPx())
        )
    }
}

/** 深度思考图标：一个四角星（sparkle）。 */
@Composable
fun AiSparkGlyph(tint: Color, modifier: Modifier = Modifier, size: Int = 12) {
    Canvas(modifier.size(size.dp)) {
        val w = this.size.width
        val h = this.size.height
        val path = Path().apply {
            moveTo(w / 2f, 0f)
            quadraticTo(w * 0.58f, h * 0.42f, w, h / 2f)
            quadraticTo(w * 0.58f, h * 0.58f, w / 2f, h)
            quadraticTo(w * 0.42f, h * 0.58f, 0f, h / 2f)
            quadraticTo(w * 0.42f, h * 0.42f, w / 2f, 0f)
            close()
        }
        drawPath(path, tint)
    }
}
