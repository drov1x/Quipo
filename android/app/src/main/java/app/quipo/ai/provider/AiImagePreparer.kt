package app.quipo.ai.provider

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import java.io.ByteArrayOutputStream

/** 预处理后的图片：媒体类型、字节与像素尺寸。 */
data class PreparedImage(
    val mediaType: String,
    val bytes: ByteArray,
    val width: Int,
    val height: Int
)

/**
 * Android 端图片校验与压缩（[BitmapFactory]/[Bitmap]/[Canvas]，不使用 ImageIO）。
 *
 * - 按魔数识别 PNG/JPEG/WebP，GIF 与未知格式明确拒绝（见 [AiImageValidation]）；
 * - 单张原始图片 ≤ [maxBytes]（默认 8MB）；
 * - PNG/JPEG 先用 `inJustDecodeBounds` 读尺寸，再按采样率解码；长边 > [maxLongEdge]
 *   时等比缩放。PNG 保留透明通道，JPEG 铺白底后以 0.85 质量重编码；
 * - WebP 原样透传（尺寸用纯函数解析，未知时返回 0）；
 * - 压缩后仍超限则报错。
 *
 * 每消息最多 [AiImageValidation.MAX_IMAGES_PER_MESSAGE] 张由 UI / Agent 校验。
 */
class AiImagePreparer(
    private val maxBytes: Int = AiImageValidation.MAX_IMAGE_BYTES,
    private val maxLongEdge: Int = 1600
) {

    fun prepare(bytes: ByteArray): PreparedImage {
        val format = AiImageValidation.validate(bytes, maxBytes)
        return when (format) {
            AiImageValidation.ImageFormat.PNG ->
                resize(bytes, "image/png", Bitmap.CompressFormat.PNG, 100, preserveAlpha = true)

            AiImageValidation.ImageFormat.JPEG ->
                resize(bytes, "image/jpeg", Bitmap.CompressFormat.JPEG, 85, preserveAlpha = false)

            AiImageValidation.ImageFormat.WEBP -> {
                val (width, height) = AiImageValidation.webpDimension(bytes)
                PreparedImage("image/webp", bytes, width, height)
            }

            AiImageValidation.ImageFormat.GIF ->
                throw IllegalArgumentException("不支持 GIF 图片，请使用 PNG、JPEG 或 WebP")
        }
    }

    private fun resize(
        bytes: ByteArray,
        mediaType: String,
        format: Bitmap.CompressFormat,
        quality: Int,
        preserveAlpha: Boolean
    ): PreparedImage {
        val limit = maxLongEdge.coerceAtLeast(1)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw IllegalArgumentException("图片已损坏或无法解码，请更换图片")
        }

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, limit)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
        } catch (e: Exception) {
            null
        } ?: throw IllegalArgumentException("图片已损坏或无法解码，请更换图片")

        val longEdge = maxOf(decoded.width, decoded.height)
        val scale = if (longEdge > limit) limit.toDouble() / longEdge else 1.0
        val targetWidth = (decoded.width * scale).toInt().coerceAtLeast(1)
        val targetHeight = (decoded.height * scale).toInt().coerceAtLeast(1)
        var image = if (scale < 1.0) {
            Bitmap.createScaledBitmap(decoded, targetWidth, targetHeight, true).also { scaled ->
                if (scaled !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }
        if (!preserveAlpha) image = flattenOnWhite(image)

        val width = image.width
        val height = image.height
        val out = ByteArrayOutputStream()
        val encodedOk = try {
            image.compress(format, quality, out)
        } finally {
            image.recycle()
        }
        if (!encodedOk) throw IllegalArgumentException("无法编码图片，请更换图片")
        val encoded = out.toByteArray()
        if (encoded.size > maxBytes) {
            throw IllegalArgumentException("压缩后图片仍然过大，请换一张更小的图片")
        }
        return PreparedImage(mediaType, encoded, width, height)
    }

    /** 采样率：保证解码后的长边不小于目标长边，避免先解出超大 Bitmap 再缩放。 */
    private fun sampleSize(width: Int, height: Int, limit: Int): Int {
        val longEdge = maxOf(width, height)
        var sample = 1
        while (sample < 1024 && longEdge / (sample * 2) >= limit) sample *= 2
        return sample
    }

    /** JPEG 无透明通道：铺白底，避免透明区域变黑。 */
    private fun flattenOnWhite(source: Bitmap): Bitmap {
        val target = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(target)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(source, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
        source.recycle()
        return target
    }
}
