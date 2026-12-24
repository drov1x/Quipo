package app.quipo.ui.whitenoise

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.foundation.Canvas
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.quipo.domain.WhiteNoiseScene
import app.quipo.ui.theme.Space
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 进程内封面缓存（key = assets 相对路径，如 `whitenoise/雨.jpg`）。
 *
 * - 命中直接复用已解码的图片：重复进入白噪音页、同一场景出现在多张卡片时不再重复解码；
 * - 解码失败/资源不存在记入 missing：避免滚动/重组时反复白跑 IO；
 * - 只缓存图片对象本身，不持有 Context/View/Activity；场景数量很少，进程内常驻可接受。
 */
internal class CoverCache<T : Any> {
    private val values = ConcurrentHashMap<String, T>()
    private val missing = ConcurrentHashMap.newKeySet<String>()

    fun get(asset: String): T? = values[asset]

    fun isMissing(asset: String): Boolean = asset in missing

    /** 写入解码结果；同时清掉可能残留的失败标记。 */
    fun put(asset: String, value: T) {
        values[asset] = value
        missing.remove(asset)
    }

    /** 记住这个 asset 解不出来，后续直接走占位渐变。 */
    fun markMissing(asset: String) {
        missing += asset
    }

    fun clear() {
        values.clear()
        missing.clear()
    }
}

/** 全进程共享的封面缓存（只存 ImageBitmap）。 */
internal val coverCache = CoverCache<ImageBitmap>()

/** 封面解码采样率：卡片背景不需要原图，减半省内存。 */
private const val COVER_SAMPLE_SIZE = 2

/**
 * 封面缓存 key。
 *
 * - asset 带 `asset:` 前缀；本地封面带 `local:` 前缀 + 绝对路径 + 大小 + 修改时间，
 *   所以同名场景的本地封面和内置封面不会互相命中；
 * - 本地封面被资源接口覆盖/删除后，大小/修改时间变化 → key 变化，不会显示旧图；
 * - 再带上 [WhiteNoiseScene.coverRevision]（内容 SHA-256 派生），
 *   覆盖后即使大小和修改时间都没变也不会命中旧图。
 */
internal fun assetCoverCacheKey(asset: String): String = "asset:$asset"

internal fun localCoverCacheKey(file: File, revision: Long = 0L): String =
    "local:${file.absolutePath}:${file.length()}:${file.lastModified()}:$revision"

/**
 * 场景封面的候选缓存 key，按加载优先级：本地封面 → 内置 asset。
 * 本地解码失败时可以继续尝试下一个候选（见 [loadFirst]）。
 */
internal fun coverCacheKeys(scene: WhiteNoiseScene): List<String> = buildList {
    scene.coverFile?.let { add(localCoverCacheKey(File(it), scene.coverRevision)) }
    scene.coverAsset?.let { add(assetCoverCacheKey(it)) }
}

/** 首选缓存 key（兼容旧调用）：本地优先，其次 asset，没有封面为 null。 */
internal fun coverCacheKey(scene: WhiteNoiseScene): String? = coverCacheKeys(scene).firstOrNull()

/** 一个封面候选：缓存 key + 解码实现。 */
internal data class CoverCandidate<T : Any>(val key: String, val decode: () -> T?)

/**
 * 按顺序加载第一个可用的封面：
 * 缓存命中 → 已标记失败则跳过 → 否则在 IO 线程解码；
 * 解码失败记入该候选自己的 missing 标记并继续下一个候选（本地坏图可回退 asset）。
 * 全部失败返回 null（调用方显示占位）。
 */
internal suspend fun <T : Any> CoverCache<T>.loadFirst(
    candidates: List<CoverCandidate<T>>
): T? {
    candidates.forEach { candidate ->
        get(candidate.key)?.let { return it }
        if (isMissing(candidate.key)) return@forEach
        val value = withContext(Dispatchers.IO) {
            runCatching { candidate.decode() }.getOrNull()
        }
        if (value == null) {
            markMissing(candidate.key)
        } else {
            put(candidate.key, value)
            return value
        }
    }
    return null
}

/**
 * 初始展示用的缓存值：按优先级找第一个“已解析”的候选。
 *
 * - 命中缓存 → 返回；
 * - 该候选已标记失败 → 继续看下一个；
 * - 该候选既没缓存也没失败 → 返回 null：更高优先级仍可能解码成功，
 *   不能直接用低优先级的缓存把高优先级候选挡住。
 */
internal fun <T : Any> CoverCache<T>.firstResolvedCached(keys: List<String>): T? {
    keys.forEach { key ->
        get(key)?.let { return it }
        if (!isMissing(key)) return null
    }
    return null
}

/** 在 IO 线程解码图片（采样减半）；失败返回 null。 */
private fun decodeBitmap(open: () -> InputStream): Bitmap? = runCatching {
    open().use { stream ->
        val options = BitmapFactory.Options().apply { inSampleSize = COVER_SAMPLE_SIZE }
        BitmapFactory.decodeStream(stream, null, options)
    }
}.getOrNull()

/**
 * 封面加载通用逻辑：按候选顺序尝试，命中缓存直接返回；
 * 未命中先返回 null（渐变占位），IO 线程解码后回主线程写状态。
 * 任一候选的 key 变化（换场景/换文件/换版本）时立即重新加载。
 */
@Composable
private fun rememberCover(candidates: List<CoverCandidate<ImageBitmap>>): ImageBitmap? {
    if (candidates.isEmpty()) return null
    // 把全部候选 key 合成组合 key：只要有一个候选变化就重新走加载。
    val key = candidates.joinToString("|") { it.key }
    var cover by remember(key) {
        mutableStateOf(coverCache.firstResolvedCached(candidates.map { it.key }))
    }

    LaunchedEffect(key) {
        // 始终按优先级走一遍 loadFirst：低优先级已有缓存时也要尝试解码高优先级候选；
        // 全部候选都已缓存/失败时 loadFirst 只读缓存，不会重复解码。
        val loaded = coverCache.loadFirst(candidates)
        if (loaded != cover) cover = loaded
    }
    return cover
}

/**
 * 封面加载（asset 版本，保留兼容）：assets 里按相对路径找图，后台线程解码 + 进程内缓存，
 * 找不到就用渐变占位。只持有 applicationContext，不在缓存/协程里持有 Activity。
 */
@Composable
fun rememberCover(asset: String?): ImageBitmap? {
    if (asset == null) return null
    val currentContext = LocalContext.current
    val appContext = remember(currentContext) {
        currentContext.applicationContext ?: currentContext
    }
    val candidates = remember(asset, appContext) {
        listOf(
            CoverCandidate(assetCoverCacheKey(asset)) {
                decodeBitmap { appContext.assets.open(asset) }?.asImageBitmap()
            }
        )
    }
    return rememberCover(candidates)
}

/**
 * 封面加载（场景版本）：本地封面优先（[WhiteNoiseScene.coverFile]），其次内置 asset，
 * 本地解码失败（损坏/竞态删除）会继续尝试 asset，都没有/都失败才用渐变占位。
 */
@Composable
fun rememberCover(scene: WhiteNoiseScene): ImageBitmap? {
    val currentContext = LocalContext.current
    val appContext = remember(currentContext) {
        currentContext.applicationContext ?: currentContext
    }
    val candidates = remember(scene.coverFile, scene.coverRevision, scene.coverAsset, appContext) {
        buildList {
            scene.coverFile?.let { path ->
                val file = File(path)
                add(
                    CoverCandidate(localCoverCacheKey(file, scene.coverRevision)) {
                        decodeBitmap { FileInputStream(file) }?.asImageBitmap()
                    }
                )
            }
            scene.coverAsset?.let { asset ->
                add(
                    CoverCandidate(assetCoverCacheKey(asset)) {
                        decodeBitmap { appContext.assets.open(asset) }?.asImageBitmap()
                    }
                )
            }
        }
    }
    return rememberCover(candidates)
}

/** 场景封面（铺满给它的区域）+ 占位渐变。 */
@Composable
fun SceneCover(
    scene: WhiteNoiseScene,
    modifier: Modifier = Modifier,
    contentDescription: String? = null
) {
    val cover = rememberCover(scene)
    if (cover != null) {
        Image(
            bitmap = cover,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = modifier
        )
    } else {
        Box(
            modifier.background(
                Brush.linearGradient(
                    listOf(
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.55f),
                        MaterialTheme.colorScheme.tertiary.copy(alpha = 0.35f)
                    )
                )
            )
        )
    }
}

/** 播放控制：上一首 / 播放暂停 / 下一首，图形用 Canvas 画，不依赖图标库。 */
@Composable
fun TransportRow(
    playing: Boolean,
    onToggle: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    mode: String? = null,
    onModeClick: () -> Unit = {},
    tint: Color = Color.White,
    container: Color = Color.Black.copy(alpha = 0.35f),
    buttonSize: Int = 30
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.s)
    ) {
        GlyphButton(
            kind = GlyphKind.PREVIOUS,
            size = buttonSize,
            onClick = onPrevious,
            tint = tint,
            container = container,
            contentDescription = "上一首"
        )
        GlyphButton(
            kind = if (playing) GlyphKind.PAUSE else GlyphKind.PLAY,
            size = (buttonSize * 1.35f).toInt(),
            onClick = onToggle,
            tint = tint,
            container = container,
            contentDescription = if (playing) "暂停" else "播放"
        )
        GlyphButton(
            kind = GlyphKind.NEXT,
            size = buttonSize,
            onClick = onNext,
            tint = tint,
            container = container,
            contentDescription = "下一首"
        )
        if (mode != null) {
            // 播放模式：顺序 / 随机 / 单曲，点一下循环切换
            Surface(
                onClick = onModeClick,
                shape = CircleShape,
                color = container,
                modifier = Modifier.size(width = 46.dp, height = (buttonSize * 0.86f).dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(
                        text = mode,
                        style = MaterialTheme.typography.labelSmall,
                        color = tint,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }
    }
}

private enum class GlyphKind { PLAY, PAUSE, PREVIOUS, NEXT }

@Composable
private fun GlyphButton(
    kind: GlyphKind,
    size: Int,
    onClick: () -> Unit,
    tint: Color,
    container: Color,
    contentDescription: String
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = container,
        modifier = Modifier
            .size(size.dp)
            .semantics { this.contentDescription = contentDescription }
    ) {
        Canvas(Modifier.fillMaxSize().padding((size * 0.29f).dp)) {
            val w = this.size.width
            val h = this.size.height
            when (kind) {
                GlyphKind.PLAY -> {
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(0f, 0f)
                        lineTo(w, h / 2f)
                        lineTo(0f, h)
                        close()
                    }
                    drawPath(path, tint)
                }

                GlyphKind.PAUSE -> {
                    val barW = w * 0.34f
                    drawRoundRect(
                        color = tint,
                        topLeft = Offset(0f, 0f),
                        size = Size(barW, h),
                        cornerRadius = CornerRadius(barW * 0.25f)
                    )
                    drawRoundRect(
                        color = tint,
                        topLeft = Offset(w - barW, 0f),
                        size = Size(barW, h),
                        cornerRadius = CornerRadius(barW * 0.25f)
                    )
                }

                GlyphKind.NEXT, GlyphKind.PREVIOUS -> {
                    val backwards = kind == GlyphKind.PREVIOUS
                    val triW = w * 0.46f
                    repeat(2) { index ->
                        val x = if (backwards) index * triW else w - (index + 1) * triW
                        val path = androidx.compose.ui.graphics.Path().apply {
                            if (backwards) {
                                moveTo(x + triW, 0f)
                                lineTo(x, h / 2f)
                                lineTo(x + triW, h)
                            } else {
                                moveTo(x, 0f)
                                lineTo(x + triW, h / 2f)
                                lineTo(x, h)
                            }
                            close()
                        }
                        drawPath(path, tint)
                    }
                }
            }
        }
    }
}
/** 音量条：自绘的细条 + 圆点，比 M3 Slider 更轻，压在图片上也干净。 */
@Composable
fun VolumeRow(
    volume: Float,
    onVolumeChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurface
) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = "音量",
            style = MaterialTheme.typography.labelSmall,
            color = tint.copy(alpha = 0.85f)
        )
        Spacer(Modifier.width(Space.s))
        var widthPx by remember { mutableStateOf(1f) }
        Box(
            modifier = Modifier
                .weight(1f)
                .height(22.dp)
                .onSizeChanged { widthPx = it.width.toFloat().coerceAtLeast(1f) }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        onVolumeChange((offset.x / widthPx).coerceIn(0f, 1f))
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures { change, _ ->
                        onVolumeChange((change.position.x / widthPx).coerceIn(0f, 1f))
                    }
                },
            contentAlignment = Alignment.CenterStart
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val trackH = 4.dp.toPx()
                val centerY = size.height / 2f
                val r = androidx.compose.ui.geometry.CornerRadius(trackH / 2f)
                drawRoundRect(
                    color = tint.copy(alpha = 0.22f),
                    topLeft = Offset(0f, centerY - trackH / 2f),
                    size = Size(size.width, trackH),
                    cornerRadius = r
                )
                val fillW = size.width * volume
                if (fillW > 1f) {
                    drawRoundRect(
                        color = tint.copy(alpha = 0.92f),
                        topLeft = Offset(0f, centerY - trackH / 2f),
                        size = Size(fillW, trackH),
                        cornerRadius = r
                    )
                }
                drawCircle(
                    color = tint,
                    radius = 5.dp.toPx(),
                    center = Offset(fillW.coerceIn(5.dp.toPx(), size.width - 5.dp.toPx()), centerY)
                )
            }
        }
    }
}
