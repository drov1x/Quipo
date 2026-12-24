package app.quipo.desktop

import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

// ---------------------------------------------------------------------------
// AI 页的剪贴板：代码块复制 + 粘贴图片
// ---------------------------------------------------------------------------

/** 成功/失败反馈文案；失败时绝不假装已复制。 */
const val COPY_CODE_OK: String = "已复制代码"
const val COPY_CODE_FAILED: String = "复制失败：无法访问剪贴板，请手动选择复制"

/**
 * 复制代码并返回真实反馈。
 *
 * [copy] 由 UI 传入真实剪贴板写入（返回是否成功）；单测用假实现覆盖成功/失败两条分支，
 * 不依赖 headless 环境下不可用的系统剪贴板。
 */
fun copyCodeFeedback(text: String, copy: (String) -> Boolean): String =
    if (runCatching { copy(text) }.getOrDefault(false)) COPY_CODE_OK else COPY_CODE_FAILED

/** 写入系统剪贴板；headless/被占用等失败返回 false，由调用方显示降级文案。 */
fun copyTextToClipboard(text: String): Boolean = runCatching {
    Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
    true
}.getOrDefault(false)

/**
 * 从系统剪贴板取图片并落成临时 PNG 文件；没有图片或无法访问时返回 null。
 *
 * 只处理 [DataFlavor.imageFlavor]（截图/复制的位图）；文件拖拽仍走 AiFileDropTarget。
 * 临时文件 deleteOnExit，交给既有 attachImages 校验格式/大小/张数。
 */
fun readClipboardImageFile(): File? = runCatching {
    val clipboard = Toolkit.getDefaultToolkit().systemClipboard
    if (!clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor)) return null
    val image = clipboard.getData(DataFlavor.imageFlavor) as? BufferedImage ?: return null
    val temp = File.createTempFile("sm-ai-paste-", ".png")
    temp.deleteOnExit()
    ImageIO.write(image, "png", temp)
    temp
}.getOrNull()
