package app.quipo.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder

/**
 * 右下角光弧的 SkSL 版本——和 Android 端 LineGlowShader 同一套算法：
 * 线光源是卡片右下角的那段圆角弧，按「到圆弧的法向距离」做二次衰减，
 * 再乘一个垂直偏置（越靠上越暗，能量集中在右下）。
 */
object CornerGlow {

    private val effect: RuntimeEffect? = runCatching {
        RuntimeEffect.makeForShader(SOURCE)
    }.getOrNull()

    /** 返回 false 表示 SkSL 不可用，调用方应退回普通渐变。 */
    fun DrawScope.drawCornerGlow(
        color: Color,
        cornerRadius: Float,
        maxDistFactor: Float = 0.55f,
        strength: Float = 0.34f
    ): Boolean {
        val fx = effect ?: return false
        val shader = runCatching {
            RuntimeShaderBuilder(fx).apply {
                uniform("uSize", size.width, size.height)
                uniform("uColor", color.red, color.green, color.blue, color.alpha)
                uniform("uRadius", cornerRadius)
                uniform("uMaxDist", size.width * maxDistFactor)
                uniform("uStrength", strength)
            }.makeShader()
        }.getOrNull() ?: return false
        drawIntoCanvas { canvas ->
            canvas.nativeCanvas.drawRect(
                Rect.makeWH(size.width, size.height),
                Paint().apply { this.shader = shader }
            )
        }
        return true
    }

    private const val SOURCE = """
        uniform float2 uSize;
        uniform float4 uColor;
        uniform float uRadius;
        uniform float uMaxDist;
        uniform float uStrength;

        const float HALF_PI = 1.5707963;

        half4 main(float2 p) {
            // 右下角圆弧的圆心
            float2 c = float2(uSize.x - uRadius, uSize.y - uRadius);
            float2 d = p - c;
            float r = length(d);
            float ang = atan(d.y, d.x);   // y 向下：右下角的弧对应 0 ~ PI/2

            float dist;
            if (ang >= 0.0 && ang <= HALF_PI) {
                dist = abs(r - uRadius);              // 到圆弧的法向距离
            } else {
                // 弧的两端之外：退化成到端点的距离，保证过渡连续
                float2 endBottom = c + float2(uRadius, 0.0);
                float2 endRight = c + float2(0.0, uRadius);
                dist = min(distance(p, endBottom), distance(p, endRight));
            }

            float t = clamp(dist / max(uMaxDist, 1.0), 0.0, 1.0);
            float a = uStrength * (1.0 - t) * (1.0 - t);   // 二次衰减，只衰减亮度

            // 光源整体下移：越靠上越暗，能量集中在右下
            float verticalBias = mix(0.30, 1.0, clamp(p.y / uSize.y, 0.0, 1.0));
            a *= verticalBias;

            // 输出预乘 alpha；颜色值直接用 sRGB 分量
            half3 rgb = half3(uColor.rgb);
            half alpha = half(uColor.a * a);
            return half4(rgb * alpha, alpha);
        }
    """
}
