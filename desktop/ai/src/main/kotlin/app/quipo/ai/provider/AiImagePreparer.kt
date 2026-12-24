package app.quipo.ai.provider

import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam

/** 预处理后的图片：媒体类型、字节与像素尺寸。 */
data class PreparedImage(
    val mediaType: String,
    val bytes: ByteArray,
    val width: Int,
    val height: Int
)

/**
 * 图片校验与压缩。
 *
 * - 按魔数识别 PNG/JPEG/WebP，GIF 与未知格式明确拒绝；
 * - 单张原始图片 ≤ 8MB；
 * - PNG/JPEG 用 ImageIO 解码，长边 > [maxLongEdge] 时等比缩放；
 *   PNG 保留透明通道，JPEG 以 0.85 质量重编码；
 * - WebP 原样透传（JDK ImageIO 默认不解码 WebP），尺寸未知时返回 0。
 *
 * 每消息最多 4 张由 UI / [app.quipo.ai.AiRuntime] 校验。
 */
class AiImagePreparer(
    private val maxBytes: Int = 8 * 1024 * 1024,
    private val maxLongEdge: Int = 1600
) {

    fun prepare(bytes: ByteArray): PreparedImage {
        if (bytes.isEmpty()) throw IllegalArgumentException("图片为空，请重新选择")
        if (bytes.size > maxBytes) {
            throw IllegalArgumentException("图片过大（最多 8MB），请压缩后重试")
        }
        return when (val format = detect(bytes)) {
            ImageFormat.PNG -> resize(bytes, "image/png", "png", preserveAlpha = true)
            ImageFormat.JPEG -> resize(bytes, "image/jpeg", "jpg", preserveAlpha = false)
            ImageFormat.WEBP -> {
                val dimension = webpDimension(bytes)
                PreparedImage("image/webp", bytes, dimension.first, dimension.second)
            }

            ImageFormat.GIF -> throw IllegalArgumentException("不支持 GIF 图片，请使用 PNG、JPEG 或 WebP")
            null -> throw IllegalArgumentException("无法识别图片格式，请使用 PNG、JPEG 或 WebP")
        }
    }

    private enum class ImageFormat { PNG, JPEG, WEBP, GIF }

    private fun detect(bytes: ByteArray): ImageFormat? {
        fun at(offset: Int, vararg expected: Int): Boolean {
            if (bytes.size < offset + expected.size) return false
            return expected.indices.all { bytes[offset + it] == expected[it].toByte() }
        }
        return when {
            at(0, 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) -> ImageFormat.PNG
            at(0, 0xFF, 0xD8, 0xFF) -> ImageFormat.JPEG
            at(0, 0x47, 0x49, 0x46, 0x38) -> ImageFormat.GIF
            bytes.size >= 12 &&
                String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> ImageFormat.WEBP

            else -> null
        }
    }

    private fun resize(
        bytes: ByteArray,
        mediaType: String,
        format: String,
        preserveAlpha: Boolean
    ): PreparedImage {
        val decoded = try {
            ImageIO.read(ByteArrayInputStream(bytes))
        } catch (e: Exception) {
            throw IllegalArgumentException("图片已损坏或无法解码，请更换图片", e)
        } ?: throw IllegalArgumentException("图片已损坏或无法解码，请更换图片")

        val longEdge = maxOf(decoded.width, decoded.height)
        val scale = if (longEdge > maxLongEdge) maxLongEdge.toDouble() / longEdge else 1.0
        val width = (decoded.width * scale).toInt().coerceAtLeast(1)
        val height = (decoded.height * scale).toInt().coerceAtLeast(1)

        val image = if (scale < 1.0) scale(decoded, width, height, preserveAlpha) else decoded
        val encoded = if (format == "jpg") encodeJpeg(image) else encodePng(image)
        if (encoded.size > maxBytes) {
            throw IllegalArgumentException("压缩后图片仍然过大，请换一张更小的图片")
        }
        return PreparedImage(mediaType, encoded, image.width, image.height)
    }

    private fun scale(source: BufferedImage, width: Int, height: Int, preserveAlpha: Boolean): BufferedImage {
        val type = if (preserveAlpha) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val target = BufferedImage(width, height, type)
        val g = target.createGraphics()
        try {
            if (!preserveAlpha) {
                g.color = Color.WHITE
                g.fillRect(0, 0, width, height)
            }
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.drawImage(source, 0, 0, width, height, null)
        } finally {
            g.dispose()
        }
        return target
    }

    private fun encodePng(image: BufferedImage): ByteArray {
        val out = ByteArrayOutputStream()
        if (!ImageIO.write(image, "png", out)) {
            throw IllegalArgumentException("无法编码 PNG 图片，请更换图片")
        }
        return out.toByteArray()
    }

    private fun encodeJpeg(image: BufferedImage): ByteArray {
        val rgb = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        val g = rgb.createGraphics()
        try {
            g.color = Color.WHITE
            g.fillRect(0, 0, rgb.width, rgb.height)
            g.drawImage(image, 0, 0, null)
        } finally {
            g.dispose()
        }
        val writer = ImageIO.getImageWritersByFormatName("jpg").next()
        val out = ByteArrayOutputStream()
        try {
            ImageIO.createImageOutputStream(out).use { imageOut ->
                writer.output = imageOut
                val params = writer.defaultWriteParam
                if (params.canWriteCompressed()) {
                    params.compressionMode = ImageWriteParam.MODE_EXPLICIT
                    params.compressionQuality = 0.85f
                }
                writer.write(null, IIOImage(rgb, null, null), params)
            }
        } finally {
            writer.dispose()
        }
        return out.toByteArray()
    }

    /** 尽力从 WebP 头读取尺寸；无法识别时返回 0。 */
    private fun webpDimension(bytes: ByteArray): Pair<Int, Int> {
        if (bytes.size < 30) return 0 to 0
        return try {
            when (String(bytes, 12, 4, Charsets.US_ASCII)) {
                "VP8X" -> {
                    val w = 1 + (bytes[24].toInt() and 0xFF) +
                        ((bytes[25].toInt() and 0xFF) shl 8) +
                        ((bytes[26].toInt() and 0xFF) shl 16)
                    val h = 1 + (bytes[27].toInt() and 0xFF) +
                        ((bytes[28].toInt() and 0xFF) shl 8) +
                        ((bytes[29].toInt() and 0xFF) shl 16)
                    w to h
                }

                "VP8 " -> {
                    val w = ((bytes[26].toInt() and 0xFF) or ((bytes[27].toInt() and 0x3F) shl 8))
                    val h = ((bytes[28].toInt() and 0xFF) or ((bytes[29].toInt() and 0x3F) shl 8))
                    w to h
                }

                else -> 0 to 0
            }
        } catch (_: Exception) {
            0 to 0
        }
    }
}
