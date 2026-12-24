package app.quipo.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/**
 * 手绘线性图标。不依赖图标库/字体，保证换字体后图标不变形。
 * 所有坐标按 24×24 网格设计，再按实际尺寸缩放。
 */
enum class GlyphIcon {
    AGENDA, QUADRANT, TIMER, TIMETABLE, MEMO, SETTINGS,
    SUN, TRAY, CIRCLE, CHECK, BACK7, NEXT7,
    PLUS, SEARCH, CLOSE, CHEVRON_DOWN, FOCUS, SPARK, CALENDAR, CLOCK, GEAR, MOON
    , MINIMIZE, MAXIMIZE, RESTORE, PLAY, PAUSE, NEXT, PREV, BACK, VIEW,
    AI, IMAGE, SEND, STOP, TRASH, RETRY, CHECK_CIRCLE, ERROR_CIRCLE, CHEVRON_RIGHT, KEY, WARNING
}

@Composable
fun Glyph(
    icon: GlyphIcon,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp,
    strokeWidth: Dp = 1.7.dp
) {
    Canvas(modifier.size(size)) {
        val u = this.size.minDimension / 24f
        val w = strokeWidth.toPx()
        val stroke = Stroke(width = w, cap = StrokeCap.Round, join = StrokeJoin.Round)

        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(tint, Offset(x1 * u, y1 * u), Offset(x2 * u, y2 * u), strokeWidth = w, cap = StrokeCap.Round)

        fun roundRect(x: Float, y: Float, width: Float, height: Float, radius: Float = 3f) =
            drawRoundRect(
                tint,
                topLeft = Offset(x * u, y * u),
                size = Size(width * u, height * u),
                cornerRadius = CornerRadius(radius * u, radius * u),
                style = stroke
            )

        fun circle(cx: Float, cy: Float, r: Float) =
            drawCircle(tint, r * u, Offset(cx * u, cy * u), style = stroke)

        fun dot(cx: Float, cy: Float, r: Float = 1.4f) =
            drawCircle(tint, r * u, Offset(cx * u, cy * u))

        fun path(build: Path.() -> Unit) = drawPath(Path().apply(build), tint, style = stroke)

        when (icon) {
            GlyphIcon.AGENDA -> {
                roundRect(3f, 5f, 18f, 15.5f, 3.5f)
                line(3f, 9.5f, 21f, 9.5f)
                line(8f, 2.6f, 8f, 6.2f)
                line(16f, 2.6f, 16f, 6.2f)
                dot(8f, 13.4f, 1.2f)
                dot(12f, 13.4f, 1.2f)
                dot(16f, 13.4f, 1.2f)
            }
            GlyphIcon.QUADRANT -> {
                roundRect(3.5f, 3.5f, 7.4f, 7.4f, 2f)
                roundRect(13.1f, 3.5f, 7.4f, 7.4f, 2f)
                roundRect(3.5f, 13.1f, 7.4f, 7.4f, 2f)
                roundRect(13.1f, 13.1f, 7.4f, 7.4f, 2f)
            }
            GlyphIcon.TIMER -> {
                circle(12f, 13.4f, 7.6f)
                line(12f, 13.4f, 12f, 9.4f)
                line(12f, 13.4f, 15f, 15f)
                line(9.6f, 3f, 14.4f, 3f)
                line(12f, 3f, 12f, 5.8f)
            }
            GlyphIcon.TIMETABLE -> {
                roundRect(3f, 4.5f, 18f, 15.5f, 3f)
                line(3f, 9f, 21f, 9f)
                line(9.4f, 9f, 9.4f, 20f)
                line(15.2f, 9f, 15.2f, 20f)
            }
            GlyphIcon.MEMO -> {
                roundRect(4f, 3.5f, 16f, 17f, 3.2f)
                line(8f, 8.4f, 16f, 8.4f)
                line(8f, 12.2f, 16f, 12.2f)
                line(8f, 16f, 12.6f, 16f)
            }
            GlyphIcon.SETTINGS -> {
                line(4f, 7f, 20f, 7f)
                line(4f, 12f, 20f, 12f)
                line(4f, 17f, 20f, 17f)
                dot(9.5f, 7f, 2.2f)
                dot(15.5f, 12f, 2.2f)
                dot(8.5f, 17f, 2.2f)
            }
            GlyphIcon.CALENDAR -> {
                roundRect(3f, 5f, 18f, 15.5f, 3.5f)
                line(3f, 9.5f, 21f, 9.5f)
                line(8f, 2.6f, 8f, 6.2f)
                line(16f, 2.6f, 16f, 6.2f)
            }
            GlyphIcon.CLOCK -> {
                circle(12f, 12f, 8f)
                line(12f, 12f, 12f, 7.4f)
                line(12f, 12f, 15.6f, 14f)
            }
            GlyphIcon.GEAR -> {
                circle(12f, 12f, 6.4f)
                circle(12f, 12f, 2.6f)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0)
                    line(
                        12f + (6.6f * cos(a)).toFloat(), 12f + (6.6f * sin(a)).toFloat(),
                        12f + (8.8f * cos(a)).toFloat(), 12f + (8.8f * sin(a)).toFloat()
                    )
                }
            }
            GlyphIcon.MOON -> {
                // 实心月牙：大圆减去右上偏移的小圆
                val outer = Path().apply { addOval(Rect(4f * u, 4f * u, 20f * u, 20f * u)) }
                val cut = Path().apply { addOval(Rect(10.6f * u, 1.8f * u, 22.6f * u, 13.8f * u)) }
                val crescent = Path().apply { op(outer, cut, PathOperation.Difference) }
                drawPath(crescent, tint)
            }
            GlyphIcon.SUN -> {
                circle(12f, 12f, 4.1f)
                for (i in 0 until 8) {
                    val a = Math.toRadians(i * 45.0)
                    line(
                        12f + (6.6f * cos(a)).toFloat(), 12f + (6.6f * sin(a)).toFloat(),
                        12f + (9.2f * cos(a)).toFloat(), 12f + (9.2f * sin(a)).toFloat()
                    )
                }
            }
            GlyphIcon.TRAY -> {
                path {
                    moveTo(3.2f * u, 12.4f * u)
                    lineTo(6.6f * u, 12.4f * u)
                    lineTo(8.4f * u, 15.2f * u)
                    lineTo(15.6f * u, 15.2f * u)
                    lineTo(17.4f * u, 12.4f * u)
                    lineTo(20.8f * u, 12.4f * u)
                }
                path {
                    moveTo(3.2f * u, 12.4f * u)
                    lineTo(5.2f * u, 5.2f * u)
                    lineTo(18.8f * u, 5.2f * u)
                    lineTo(20.8f * u, 12.4f * u)
                    lineTo(20.8f * u, 18.8f * u)
                    lineTo(3.2f * u, 18.8f * u)
                    close()
                }
            }
            GlyphIcon.CIRCLE -> circle(12f, 12f, 7.8f)
            GlyphIcon.CHECK -> {
                circle(12f, 12f, 8f)
                path {
                    moveTo(7.6f * u, 12.2f * u)
                    lineTo(10.8f * u, 15.4f * u)
                    lineTo(16.6f * u, 8.8f * u)
                }
            }
            GlyphIcon.BACK7 -> {
                path {
                    moveTo(4.6f * u, 12f * u)
                    lineTo(4.6f * u, 6.8f * u)
                    moveTo(4.6f * u, 12f * u)
                    lineTo(9.8f * u, 12f * u)
                }
                drawArc(
                    color = tint,
                    startAngle = 180f,
                    sweepAngle = 300f,
                    useCenter = false,
                    topLeft = Offset(4.6f * u, 4.6f * u),
                    size = Size(14.8f * u, 14.8f * u),
                    style = stroke
                )
                line(12f, 8.6f, 12f, 12.2f)
                line(12f, 12.2f, 14.8f, 13.8f)
            }
            GlyphIcon.NEXT7 -> {
                path {
                    moveTo(19.4f * u, 12f * u)
                    lineTo(19.4f * u, 6.8f * u)
                    moveTo(19.4f * u, 12f * u)
                    lineTo(14.2f * u, 12f * u)
                }
                drawArc(
                    color = tint,
                    startAngle = 0f,
                    sweepAngle = 300f,
                    useCenter = false,
                    topLeft = Offset(4.6f * u, 4.6f * u),
                    size = Size(14.8f * u, 14.8f * u),
                    style = stroke
                )
                line(12f, 8.6f, 12f, 12.2f)
                line(12f, 12.2f, 9.2f, 13.8f)
            }
            GlyphIcon.PLUS -> {
                line(12f, 5f, 12f, 19f)
                line(5f, 12f, 19f, 12f)
            }
            GlyphIcon.SEARCH -> {
                circle(10.6f, 10.6f, 6.2f)
                line(15.2f, 15.2f, 20.2f, 20.2f)
            }
            GlyphIcon.CLOSE -> {
                line(6.5f, 6.5f, 17.5f, 17.5f)
                line(17.5f, 6.5f, 6.5f, 17.5f)
            }
            GlyphIcon.CHEVRON_DOWN -> path {
                moveTo(7f * u, 10f * u)
                lineTo(12f * u, 15f * u)
                lineTo(17f * u, 10f * u)
            }
            GlyphIcon.FOCUS -> {
                circle(12f, 12f, 8.2f)
                circle(12f, 12f, 3.2f)
            }
            GlyphIcon.SPARK -> {
                path {
                    moveTo(12f * u, 3.2f * u)
                    lineTo(13.9f * u, 10.1f * u)
                    lineTo(20.8f * u, 12f * u)
                    lineTo(13.9f * u, 13.9f * u)
                    lineTo(12f * u, 20.8f * u)
                    lineTo(10.1f * u, 13.9f * u)
                    lineTo(3.2f * u, 12f * u)
                    lineTo(10.1f * u, 10.1f * u)
                    close()
                }
            }
            GlyphIcon.MINIMIZE -> line(6.5f, 12f, 17.5f, 12f)
            GlyphIcon.MAXIMIZE -> roundRect(6.5f, 6.5f, 11f, 11f, 1.5f)
            GlyphIcon.RESTORE -> {
                roundRect(5.5f, 8.5f, 10f, 10f, 1.5f)
                path {
                    moveTo(9f * u, 5.5f * u)
                    lineTo(18.5f * u, 5.5f * u)
                    lineTo(18.5f * u, 15f * u)
                }
            }
            GlyphIcon.PLAY -> drawPath(
                Path().apply {
                    moveTo(8.6f * u, 5.6f * u)
                    lineTo(18.4f * u, 12f * u)
                    lineTo(8.6f * u, 18.4f * u)
                    close()
                },
                tint
            )
            GlyphIcon.PAUSE -> {
                roundRect(7.4f, 5.6f, 3.4f, 12.8f, 1.5f)
                roundRect(13.2f, 5.6f, 3.4f, 12.8f, 1.5f)
            }
            GlyphIcon.NEXT -> {
                drawPath(
                    Path().apply {
                        moveTo(7.2f * u, 5.8f * u)
                        lineTo(15.4f * u, 12f * u)
                        lineTo(7.2f * u, 18.2f * u)
                        close()
                    },
                    tint
                )
                roundRect(16.4f, 5.8f, 2.4f, 12.4f, 1.2f)
            }
            GlyphIcon.PREV -> {
                drawPath(
                    Path().apply {
                        moveTo(16.8f * u, 5.8f * u)
                        lineTo(8.6f * u, 12f * u)
                        lineTo(16.8f * u, 18.2f * u)
                        close()
                    },
                    tint
                )
                roundRect(5.2f, 5.8f, 2.4f, 12.4f, 1.2f)
            }
            GlyphIcon.BACK -> {
                line(19f, 12f, 5.6f, 12f)
                path {
                    moveTo(11.4f * u, 5.6f * u)
                    lineTo(5.2f * u, 12f * u)
                    lineTo(11.4f * u, 18.4f * u)
                }
            }
            GlyphIcon.VIEW -> {
                roundRect(3.4f, 4f, 17.2f, 16f, 3f)
                line(9.8f, 4f, 9.8f, 20f)
                line(9.8f, 12f, 20.6f, 12f)
            }
            GlyphIcon.AI -> {
                // 对话气泡 + 星标：Dock 的「AI」入口
                roundRect(3.2f, 4.2f, 17.6f, 13.2f, 4.2f)
                path {
                    moveTo(7.4f * u, 17.2f * u)
                    lineTo(7.4f * u, 21f * u)
                    lineTo(11.6f * u, 17.4f * u)
                }
                drawPath(
                    Path().apply {
                        moveTo(12f * u, 6.4f * u)
                        lineTo(13.1f * u, 9.4f * u)
                        lineTo(16.1f * u, 10.5f * u)
                        lineTo(13.1f * u, 11.6f * u)
                        lineTo(12f * u, 14.6f * u)
                        lineTo(10.9f * u, 11.6f * u)
                        lineTo(7.9f * u, 10.5f * u)
                        lineTo(10.9f * u, 9.4f * u)
                        close()
                    },
                    tint
                )
            }
            GlyphIcon.IMAGE -> {
                roundRect(3.4f, 4.4f, 17.2f, 15.2f, 3.2f)
                circle(8.7f, 9.6f, 1.7f)
                path {
                    moveTo(5.2f * u, 17.6f * u)
                    lineTo(10.4f * u, 12.4f * u)
                    lineTo(13.4f * u, 15.4f * u)
                    lineTo(16.2f * u, 12.8f * u)
                    lineTo(20.4f * u, 17.2f * u)
                }
            }
            GlyphIcon.SEND -> {
                path {
                    moveTo(3.6f * u, 11.2f * u)
                    lineTo(20.6f * u, 4.4f * u)
                    lineTo(14.2f * u, 20.6f * u)
                    lineTo(11.2f * u, 13.8f * u)
                    close()
                }
                line(11.2f, 13.8f, 20.6f, 4.4f)
            }
            GlyphIcon.STOP -> drawRoundRect(
                tint,
                topLeft = Offset(6.6f * u, 6.6f * u),
                size = Size(10.8f * u, 10.8f * u),
                cornerRadius = CornerRadius(2.2f * u, 2.2f * u)
            )
            GlyphIcon.TRASH -> {
                line(4.6f, 7f, 19.4f, 7f)
                line(9.4f, 7f, 9.4f, 4.8f)
                line(14.6f, 7f, 14.6f, 4.8f)
                path {
                    moveTo(6.6f * u, 7f * u)
                    lineTo(7.5f * u, 20f * u)
                    lineTo(16.5f * u, 20f * u)
                    lineTo(17.4f * u, 7f * u)
                }
                line(10.2f, 10.6f, 10.2f, 16.8f)
                line(13.8f, 10.6f, 13.8f, 16.8f)
            }
            GlyphIcon.RETRY -> {
                drawArc(
                    color = tint,
                    startAngle = 40f,
                    sweepAngle = 285f,
                    useCenter = false,
                    topLeft = Offset(5.2f * u, 5.2f * u),
                    size = Size(13.6f * u, 13.6f * u),
                    style = stroke
                )
                path {
                    moveTo(17.6f * u, 3.4f * u)
                    lineTo(19.2f * u, 8.8f * u)
                    lineTo(13.8f * u, 7.4f * u)
                }
            }
            GlyphIcon.CHECK_CIRCLE -> {
                circle(12f, 12f, 8f)
                path {
                    moveTo(7.8f * u, 12.2f * u)
                    lineTo(10.8f * u, 15.2f * u)
                    lineTo(16.4f * u, 8.8f * u)
                }
            }
            GlyphIcon.ERROR_CIRCLE -> {
                circle(12f, 12f, 8f)
                line(9f, 9f, 15f, 15f)
                line(15f, 9f, 9f, 15f)
            }
            GlyphIcon.CHEVRON_RIGHT -> path {
                moveTo(9.6f * u, 6.6f * u)
                lineTo(15f * u, 12f * u)
                lineTo(9.6f * u, 17.4f * u)
            }
            GlyphIcon.KEY -> {
                circle(8f, 12f, 3.6f)
                line(11.6f, 12f, 20f, 12f)
                line(17.2f, 12f, 17.2f, 15f)
                line(20f, 12f, 20f, 14.6f)
            }
            GlyphIcon.WARNING -> {
                path {
                    moveTo(12f * u, 3.8f * u)
                    lineTo(21f * u, 19.8f * u)
                    lineTo(3f * u, 19.8f * u)
                    close()
                }
                line(12f, 9.4f, 12f, 14.2f)
                dot(12f, 16.9f, 1.1f)
            }
        }
    }
}

/** 圆形小色点，用于清单。 */
@Composable
fun ListDot(color: Color, size: Dp = 9.dp, modifier: Modifier = Modifier) {
    Canvas(modifier.size(size)) {
        drawCircle(color, radius = this.size.minDimension / 2f)
    }
}
