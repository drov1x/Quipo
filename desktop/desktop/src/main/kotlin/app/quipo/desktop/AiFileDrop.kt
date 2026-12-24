package app.quipo.desktop

import java.awt.Component
import java.awt.Container
import java.awt.datatransfer.DataFlavor
import java.awt.dnd.DnDConstants
import java.awt.dnd.DropTarget
import java.awt.dnd.DropTargetDragEvent
import java.awt.dnd.DropTargetDropEvent
import java.awt.dnd.DropTargetEvent
import java.awt.dnd.DropTargetListener
import java.io.File

// ---------------------------------------------------------------------------
// 图片拖拽：纯分类逻辑 + AWT DropTarget
// ---------------------------------------------------------------------------

/** 一次拖入的预检结果：可接收的图片 + 中文错误汇总。 */
data class AiDropSummary(
    val accepted: List<File> = emptyList(),
    val errors: List<String> = emptyList()
) {
    val hasAccepted: Boolean get() = accepted.isNotEmpty()
    val errorText: String? get() = errors.joinToString("；").ifEmpty { null }
}

private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

/** 单张图片原始大小上限，与 :ai 的 AiImagePreparer 保持一致。 */
const val AI_MAX_IMAGE_BYTES: Long = 8L * 1024 * 1024

/** 每条消息最多图片数，与 :ai 的 AiRuntime 保持一致。 */
const val AI_MAX_IMAGES: Int = 4

/**
 * 预检从资源管理器拖入的文件：
 * - 只接收 PNG/JPEG/WebP（按扩展名；内容校验仍由 AiImagePreparer 负责）；
 * - 单张 ≤ 8MB、总张数不超过 [maxImages]（含已附加的 [existingCount] 张）；
 * - 目录、未知格式、超大文件跳过并给出中文原因，混合文件时保留可接收的图片。
 *
 * 纯函数，不读文件内容，方便单测。
 */
fun classifyDroppedFiles(
    files: List<File>,
    existingCount: Int,
    maxImages: Int = AI_MAX_IMAGES,
    maxBytes: Long = AI_MAX_IMAGE_BYTES
): AiDropSummary {
    val accepted = mutableListOf<File>()
    val errors = mutableListOf<String>()
    val room = (maxImages - existingCount).coerceAtLeast(0)

    files.forEach { file ->
        val name = file.name.ifBlank { file.path }
        when {
            !file.isFile -> errors += "「$name」不是文件，已跳过"
            file.extension.lowercase() !in IMAGE_EXTENSIONS ->
                errors += "「$name」不是支持的图片格式（PNG/JPG/WebP）"
            file.length() <= 0L -> errors += "「$name」是空文件，已跳过"
            file.length() > maxBytes -> errors += "「$name」超过 8MB，请压缩后再试"
            accepted.size >= room -> errors += "最多 $maxImages 张图片，「$name」已跳过"
            else -> accepted += file
        }
    }
    return AiDropSummary(accepted, errors)
}

/**
 * 把 AWT [DropTarget] 挂到窗口上，接收从资源管理器拖入的文件。
 *
 * - 只处理 [DataFlavor.javaFileListFlavor]；其他拖拽内容（文本、应用内拖动）直接拒绝，
 *   不吞事件。
 * - [isActive] 为 false（不在 AI 页）时不接收、不显示高亮。
 * - [onHover] 在 dragEnter/dragOver 置 true，dragExit/drop 置 false。
 * - [onFiles] 收到文件列表（未预检，由调用方走 classifyDroppedFiles + attachImages）。
 *
 * AWT 的 DnD 事件在 EDT 上派发，回调里读 Compose 状态是安全的。
 */
class AiFileDropTarget(
    private val isActive: () -> Boolean,
    private val onHover: (Boolean) -> Unit,
    private val onFiles: (List<File>) -> Unit
) {
    private val targets = mutableListOf<Pair<Component, DropTarget>>()

    /**
     * 把 DropTarget 挂到 [target] 及其全部子组件上。
     *
     * ComposeWindow 的实际绘制/输入面是 JFrame 内的 heavyweight Canvas（独立 HWND）；
     * Windows 的 OLE drop target 按光标下的 HWND 命中，只在 JFrame 上挂会收不到拖入。
     * 因此递归给所有显示中的组件都挂上同一监听：命中哪一层都走同一回调，
     * 松手时由 AWT 只把 drop 派发给光标下的那个目标。
     */
    fun install(target: Component) {
        uninstall()
        val listener = object : DropTargetListener {
            override fun dragEnter(event: DropTargetDragEvent) {
                if (!isActive() || !event.isFileList()) {
                    event.rejectDrag()
                    return
                }
                onHover(true)
                event.acceptDrag(DnDConstants.ACTION_COPY)
            }

            override fun dragOver(event: DropTargetDragEvent) {
                if (!isActive() || !event.isFileList()) {
                    onHover(false)
                    event.rejectDrag()
                    return
                }
                onHover(true)
                event.acceptDrag(DnDConstants.ACTION_COPY)
            }

            override fun dropActionChanged(event: DropTargetDragEvent) = Unit

            override fun dragExit(event: DropTargetEvent) {
                onHover(false)
            }

            override fun drop(event: DropTargetDropEvent) {
                onHover(false)
                if (!isActive() || !event.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    // 不是文件（或不在 AI 页）：拒绝，不吞掉其他处理器的事件。
                    runCatching { event.rejectDrop() }
                    return
                }
                event.acceptDrop(DnDConstants.ACTION_COPY)
                val files = runCatching {
                    @Suppress("UNCHECKED_CAST")
                    (event.transferable.getTransferData(DataFlavor.javaFileListFlavor) as? List<File>)
                        .orEmpty()
                }.getOrDefault(emptyList())
                event.dropComplete(files.isNotEmpty())
                if (files.isNotEmpty() && isActive()) onFiles(files)
            }
        }
        val components = ArrayList<Component>()
        fun collect(c: Component) {
            components += c
            if (c is Container) c.components.forEach(::collect)
        }
        collect(target)
        for (component in components) {
            val created = runCatching {
                DropTarget(component, DnDConstants.ACTION_COPY, listener, true)
            }.getOrNull() ?: continue
            targets += component to created
        }
    }

    fun uninstall() {
        onHover(false)
        targets.forEach { (component, dropTarget) ->
            runCatching { dropTarget.isActive = false }
            runCatching { if (component.dropTarget === dropTarget) component.dropTarget = null }
        }
        targets.clear()
    }
}

private fun DropTargetDragEvent.isFileList(): Boolean =
    isDataFlavorSupported(DataFlavor.javaFileListFlavor)
