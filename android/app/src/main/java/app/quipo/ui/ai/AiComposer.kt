package app.quipo.ui.ai

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import app.quipo.ai.model.AiPermission
import app.quipo.ai.model.PendingImage
import app.quipo.ai.provider.AiImageValidation
import app.quipo.ui.theme.Space
import java.io.File

/**
 * AI 输入区：贴底圆角输入卡片。
 *
 * 卡片内自上而下：待发送图片缩略图（在卡片外上方）→ 文本区 → 底部一行
 * 「深度思考」「读写/只读」chip + 右侧图片按钮 + 发送/停止圆按钮。
 * 独立 +（AI 不在底栏时）通过 [trailing] 贴在卡片右侧，同一行、底对齐、间距 10dp。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AiComposer(
    text: String,
    onTextChange: (String) -> Unit,
    images: List<PendingImage>,
    onImagesChange: (List<PendingImage>) -> Unit,
    thinking: Boolean,
    onToggleThinking: () -> Unit,
    permission: AiPermission,
    onTogglePermission: () -> Unit,
    streaming: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** 递增时打开图片操作表（欢迎页「把这张考试表做成日程」用）。 */
    imagePickerSignal: Int = 0,
    /** 输入卡右侧的附加按钮（AI 不在底栏时的独立 +）。 */
    trailing: (@Composable () -> Unit)? = null
) {
    val context = LocalContext.current
    var showImageSheet by remember { mutableStateOf(false) }
    var cameraFile by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(imagePickerSignal) {
        if (imagePickerSignal > 0) showImageSheet = true
    }

    fun addBytes(items: List<Pair<ByteArray, String?>>) {
        if (items.isEmpty()) return
        val accepted = ArrayList(images)
        val rejected = ArrayList<String>()
        items.forEach { (bytes, name) ->
            if (accepted.size >= AiImageValidation.MAX_IMAGES_PER_MESSAGE) {
                rejected += "${name ?: "图片"}：每条消息最多 ${AiImageValidation.MAX_IMAGES_PER_MESSAGE} 张"
                return@forEach
            }
            try {
                val format = AiImageValidation.validate(bytes)
                val mediaType = when (format) {
                    AiImageValidation.ImageFormat.PNG -> "image/png"
                    AiImageValidation.ImageFormat.JPEG -> "image/jpeg"
                    AiImageValidation.ImageFormat.WEBP -> "image/webp"
                    AiImageValidation.ImageFormat.GIF -> "image/gif"
                }
                accepted += PendingImage(mediaType = mediaType, bytes = bytes)
            } catch (e: IllegalArgumentException) {
                rejected += "${name ?: "图片"}：${e.message}"
            }
        }
        if (accepted != images) onImagesChange(accepted)
        if (rejected.isNotEmpty()) onError(rejected.joinToString("\n"))
    }

    fun addUris(uris: List<Uri>) {
        val items = uris.mapNotNull { uri ->
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }?.let { bytes ->
                    bytes to (uri.lastPathSegment?.substringAfterLast('/'))
                }
            }.getOrNull()
        }
        addBytes(items)
    }

    val pickImages = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(AiImageValidation.MAX_IMAGES_PER_MESSAGE)
    ) { uris -> addUris(uris) }

    val takePicture = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val file = cameraFile
        cameraFile = null
        if (ok && file != null) {
            val bytes = runCatching { file.readBytes() }.getOrNull()
            if (bytes != null) addBytes(listOf(bytes to "拍照图片")) else onError("拍照失败，请重试")
        }
    }

    fun launchCamera() {
        val dir = File(context.cacheDir, "ai-camera").apply { mkdirs() }
        val file = File(dir, "photo-${System.currentTimeMillis()}.jpg")
        val uri = runCatching {
            FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        }.getOrNull()
        if (uri == null) {
            onError("无法启动相机")
            return
        }
        cameraFile = file
        runCatching { takePicture.launch(uri) }.onFailure {
            cameraFile = null
            onError("无法启动相机")
        }
    }

    Column(modifier.fillMaxWidth()) {
        // 待发送图片
        if (images.isNotEmpty()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Space.l, vertical = Space.xs),
                horizontalArrangement = Arrangement.spacedBy(Space.s)
            ) {
                images.forEachIndexed { index, image ->
                    PendingImageThumb(image = image, onRemove = {
                        onImagesChange(images.filterIndexed { i, _ -> i != index })
                    })
                }
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.l),
            verticalAlignment = Alignment.Bottom
        ) {
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 4.dp,
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
                ),
                modifier = Modifier.weight(1f)
            ) {
                Column(
                    Modifier.padding(start = Space.m, end = Space.s, top = Space.s, bottom = Space.xs)
                ) {
                    BasicTextField(
                        value = text,
                        onValueChange = onTextChange,
                        textStyle = MaterialTheme.typography.bodyMedium.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        maxLines = 6,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                // 与发送按钮同一可用性：空文本/无 Key/忙时不发送，也不误发附件为空的消息。
                                if (imeSendEnabled(canSend, text.isNotBlank() || images.isNotEmpty())) {
                                    onSend()
                                }
                            }
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 24.dp)
                            .padding(end = Space.xs),
                        decorationBox = { inner ->
                            Box {
                                if (text.isEmpty()) {
                                    Text(
                                        "输入消息…",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                inner()
                            }
                        }
                    )
                    Spacer(Modifier.height(Space.xs))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AiThinkingChip(enabled = thinking, onToggle = onToggleThinking)
                        Spacer(Modifier.width(Space.xs))
                        AiPermissionChip(permission = permission, onToggle = onTogglePermission)
                        Spacer(Modifier.weight(1f))
                        IconButton(
                            onClick = { showImageSheet = true },
                            modifier = Modifier.size(32.dp)
                        ) {
                            AiImageGlyph(
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                size = 19
                            )
                        }
                        Spacer(Modifier.width(2.dp))
                        // 发送/停止放在输入卡内右侧
                        SendOrStopButton(
                            streaming = streaming,
                            enabled = streaming || canSend,
                            hasContent = text.isNotBlank() || images.isNotEmpty(),
                            onClick = { if (streaming) onStop() else onSend() }
                        )
                    }
                }
            }
            if (trailing != null) {
                Spacer(Modifier.width(10.dp))
                Box(Modifier.padding(bottom = 0.dp)) { trailing() }
            }
        }

        // 隐私提示不再放在输入区下方（配置卡与用量弹层里保留了完整说明）；留一点呼吸空间
        Spacer(Modifier.height(Space.xs))
    }

    if (showImageSheet) {
        ModalBottomSheet(
            onDismissRequest = { showImageSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            Column(Modifier.fillMaxWidth().padding(bottom = Space.xl)) {
                Text(
                    "添加图片",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(horizontal = Space.l, vertical = Space.m)
                )
                SheetAction("拍照", onClick = {
                    showImageSheet = false
                    launchCamera()
                })
                HorizontalDivider(
                    modifier = Modifier.padding(horizontal = Space.l),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
                )
                SheetAction("从相册选择", onClick = {
                    showImageSheet = false
                    pickImages.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                })
                Text(
                    "支持 PNG / JPEG / WebP，最多 4 张。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = Space.l, vertical = Space.s)
                )
            }
        }
    }
}

@Composable
private fun SheetAction(label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = Space.l, vertical = Space.m),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

/** 待发送图片缩略图（右上角移除）。 */
@Composable
private fun PendingImageThumb(image: PendingImage, onRemove: () -> Unit) {
    val bitmap = remember(image) {
        runCatching { android.graphics.BitmapFactory.decodeByteArray(image.bytes, 0, image.bytes.size) }
            .getOrNull()
    }
    Box(Modifier.size(64.dp)) {
        Box(
            Modifier
                .size(64.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap.asImageBitmap(),
                    contentDescription = "待发送图片",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(64.dp)
                )
            } else {
                Text("图片", style = MaterialTheme.typography.labelSmall)
            }
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(2.dp)
                .size(20.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(onClick = onRemove),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.Close,
                contentDescription = "移除图片",
                tint = Color.White,
                modifier = Modifier.size(13.dp)
            )
        }
    }
}

/**
 * 发送/停止圆按钮（在输入卡内右侧）。
 *
 * 空内容且未在流式时淡显禁用；有文字/图片时是发送；流式中变成停止。
 */
@Composable
private fun SendOrStopButton(
    streaming: Boolean,
    enabled: Boolean,
    hasContent: Boolean,
    onClick: () -> Unit
) {
    val active = streaming || (enabled && hasContent)
    val bg = when {
        streaming -> MaterialTheme.colorScheme.errorContainer
        active -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val fg = when {
        streaming -> MaterialTheme.colorScheme.onErrorContainer
        active -> MaterialTheme.colorScheme.onPrimary
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    }
    Surface(
        onClick = onClick,
        enabled = active,
        shape = CircleShape,
        color = bg,
        modifier = Modifier.size(34.dp)
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (streaming) {
                AiStopGlyph(tint = fg, size = 13)
            } else {
                Icon(
                    Icons.AutoMirrored.Filled.Send,
                    contentDescription = "发送",
                    tint = fg,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}
