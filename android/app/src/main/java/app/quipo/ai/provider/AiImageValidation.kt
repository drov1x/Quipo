package app.quipo.ai.provider

/**
 * 图片格式识别与限制（纯 JVM，可单测）。
 *
 * 只按魔数判断，不依赖任何图片库；GIF 与未知格式明确拒绝。
 * 真正的解码/缩放/重编码由 Android 端的 [AiImagePreparer] 负责。
 */
object AiImageValidation {

    const val MAX_IMAGE_BYTES: Int = 8 * 1024 * 1024
    const val MAX_IMAGES_PER_MESSAGE: Int = 4

    enum class ImageFormat { PNG, JPEG, WEBP, GIF }

    /** 按魔数识别格式；无法识别返回 null。 */
    fun detect(bytes: ByteArray): ImageFormat? {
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

    /**
     * 校验空/超限/GIF/未知格式，返回受支持的格式。
     *
     * @throws IllegalArgumentException 携带可直接展示的中文原因。
     */
    fun validate(bytes: ByteArray, maxBytes: Int = MAX_IMAGE_BYTES): ImageFormat {
        require(bytes.isNotEmpty()) { "图片为空，请重新选择" }
        require(bytes.size <= maxBytes) { "图片过大（最多 ${limitText(maxBytes)}），请压缩后重试" }
        return when (val format = detect(bytes)) {
            ImageFormat.GIF -> throw IllegalArgumentException("不支持 GIF 图片，请使用 PNG、JPEG 或 WebP")
            null -> throw IllegalArgumentException("无法识别图片格式，请使用 PNG、JPEG 或 WebP")
            else -> format
        }
    }

    private fun limitText(maxBytes: Int): String =
        if (maxBytes > 0 && maxBytes % (1024 * 1024) == 0) "${maxBytes / (1024 * 1024)}MB" else "$maxBytes 字节"

    /** 尽力从 WebP 头读取尺寸（VP8X/VP8）；无法识别时返回 0 to 0。 */
    fun webpDimension(bytes: ByteArray): Pair<Int, Int> {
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
