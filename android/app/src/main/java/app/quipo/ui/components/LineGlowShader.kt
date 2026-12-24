package app.quipo.ui.components

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush

/**
 * 卡片归属色的「沿边框的线光源」。
 *
 * 光源是卡片**右下角的圆角弧线**（不是竖直线，也不是点），
 * 用 AGSL 直接算「到这段圆弧的最短距离」，再按二次曲线衰减：
 *
 * 1. 等亮度线是跟着弧线弯的，所以是弯曲的；
 * 2. 衰减只作用在**亮度**上：颜色始终是清单色本身，
 *    输出时按预乘 alpha 返回（`rgb * a`），这样不会出现偏色/发粉；
 * 3. 靠得越近掉得越快，远处趋于平缓。
 */
internal class LineGlowShader {

    /**
     * 用 Any? 持有：API < 33 时这个字段恒为 null，类加载/字段类型不会引用 API 33 才有的 RuntimeShader。
     * 真正的 API 33 调用集中在 [brush]（@RequiresApi + 调用点 SDK 判断）里。
     */
    private val shader: Any? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        runCatching { RuntimeShader(SOURCE) }.getOrNull()
    } else {
        null
    }

    /**
     * 生成光弧画刷；API < 33 时返回 null，由调用方退回普通线性渐变。
     *
     * 调用方必须先判断 `Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU`
     * （见 Common.kt 的 TaskRow），低版本设备不会执行到这里。
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun brush(
        color: Color,
        size: Size,
        cornerRadius: Float = 0.42f,
        maxDistance: Float = 0.55f,
        // M-U01-11：深色右下光弧小幅增强（0.34 → 0.40，约 +18%）。
        strength: Float = 0.40f
    ): ShaderBrush? {
        val s = shader as? RuntimeShader ?: return null
        s.setFloatUniform("uSize", size.width, size.height)
        s.setFloatUniform(
            "uColor",
            color.red,
            color.green,
            color.blue,
            color.alpha
        )
        s.setFloatUniform("uRadius", minOf(size.width, size.height) * cornerRadius)
        s.setFloatUniform("uMaxDist", size.width * maxDistance)
        s.setFloatUniform("uStrength", strength)
        return ShaderBrush(s)
    }

    private companion object {
        const val SOURCE = """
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

                // 输出预乘 alpha；颜色值直接用 sRGB 分量，
                // 再做 pow 会让它过度饱和（发绿/发粉）
                half3 rgb = half3(uColor.rgb);
                half alpha = half(uColor.a * a);
                return half4(rgb * alpha, alpha);
            }
        """
    }
}
