package app.quipo.ui.whitenoise

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.staggeredgrid.LazyVerticalStaggeredGrid
import androidx.compose.foundation.lazy.staggeredgrid.StaggeredGridCells
import androidx.compose.foundation.lazy.staggeredgrid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.background
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.quipo.data.WhiteNoiseController
import app.quipo.domain.WhiteNoiseScene
import app.quipo.ui.theme.Space

/**
 * 白噪音信息流：两列瀑布流，卡片等宽、高度随封面比例变化。
 *
 * 每个卡片自己带播放/上一首/下一首和音量，互不影响，可以多个一起播（混音）。
 */
// 比控件区再高一点，把标题也盖进去
private val ScrimHeight = 152.dp

@Composable
fun WhiteNoiseScreen(
    scenes: List<WhiteNoiseScene>,
    states: Map<String, WhiteNoiseController.SceneState>,
    errors: Map<String, String> = emptyMap(),
    onToggle: (WhiteNoiseScene) -> Unit,
    onNext: (WhiteNoiseScene) -> Unit,
    onPrevious: (WhiteNoiseScene) -> Unit,
    onModeClick: (WhiteNoiseScene) -> Unit,
    onVolume: (WhiteNoiseScene, Float) -> Unit,
    onRetry: (WhiteNoiseScene) -> Unit = {},
    onBack: () -> Unit
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
    // 列数随宽度走：手机 2 列，平板 3~4 列
    val columns = when {
        this.maxWidth >= 1000.dp -> 4
        this.maxWidth >= 700.dp -> 3
        else -> 2
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.s, end = Space.pageGutter, top = Space.pageTop),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
            Column {
                Text(
                    text = "白噪音",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
                val playingCount = scenes.count { states[it.id]?.playing == true }
                Text(
                    text = if (playingCount > 0) {
                        "${scenes.size} 个场景 · $playingCount 个播放中"
                    } else {
                        "${scenes.size} 个场景 · 可同时播放"
                    },
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (scenes.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "还没有白噪音素材\n把音频放进\nAndroid/data/app.quipo/files/whitenoise/<场景>/",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            return@Column
        }

        LazyVerticalStaggeredGrid(
            columns = StaggeredGridCells.Fixed(columns),
            contentPadding = PaddingValues(
                start = Space.pageGutter,
                end = Space.pageGutter,
                top = Space.s,
                bottom = Space.listBottom
            ),
            horizontalArrangement = Arrangement.spacedBy(Space.s),
            verticalItemSpacing = Space.s,
            modifier = Modifier.fillMaxSize()
        ) {
            items(scenes, key = { it.id }) { scene ->
                SceneCard(
                    scene = scene,
                    state = states[scene.id] ?: WhiteNoiseController.SceneState(),
                    error = errors[scene.id],
                    onToggle = { onToggle(scene) },
                    onPrevious = { onPrevious(scene) },
                    onNext = { onNext(scene) },
                    onModeClick = { onModeClick(scene) },
                    onVolume = { onVolume(scene, it) },
                    onRetry = { onRetry(scene) }
                )
            }
        }
    }
    }
}

@Composable
private fun SceneCard(
    scene: WhiteNoiseScene,
    state: WhiteNoiseController.SceneState,
    error: String?,
    onToggle: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onModeClick: () -> Unit,
    onVolume: (Float) -> Unit,
    onRetry: () -> Unit
) {
    // 瀑布流要高低错落：按场景 id 稳定地取一个宽高比（同一场景每次高度一致）
    val variants = floatArrayOf(0.68f, 0.92f, 0.78f, 1.05f)
    val shownRatio = variants[Math.floorMod(scene.id.hashCode(), variants.size)]

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Box {
            // 整张卡片就是图片
            SceneCover(
                scene = scene,
                modifier = Modifier
                    .fillMaxWidth()
                    // 卡片不能比蒙版还矮，否则控件会溢出到图片上
                    .aspectRatio(shownRatio)
                    .heightIn(min = 168.dp)
            )
            // 控件区压一层灰色蒙版：上半透明过渡，底部接近实底，
            // 否则浅色图片（比如「雨」那张散景）上白字完全看不清
            // 整张卡的下半部分压一层灰色渐变。
            // 注意：瀑布流里卡片高度是无界约束，fillMaxHeight(f) 会算出 Infinity，
            // 必须用 matchParentSize + 按实际像素算渐变范围。
            // 蒙版高度固定，正好盖住控件区：卡片再高也不会变
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(ScrimHeight)
                    .background(
                        Brush.verticalGradient(
                            0f to Color(0xFF5E5E5E).copy(alpha = 0f),
                            0.28f to Color(0xFF565656).copy(alpha = 0.50f),
                            0.55f to Color(0xFF4A4A4A).copy(alpha = 0.85f),
                            1f to Color(0xFF3E3E3E).copy(alpha = 0.97f)
                        )
                    )
            )

            // 状态徽标：播放中 / 已暂停。暂停时保留曲目与位置，只是不再出声。
            val badge = when {
                state.playing -> "播放中"
                state.paused -> "已暂停"
                else -> null
            }
            if (badge != null) {
                val playing = state.playing
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (playing) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.55f),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(Space.xs)
                ) {
                    Text(
                        text = badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (playing) MaterialTheme.colorScheme.onPrimary else Color.White,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }

            Column(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .fillMaxWidth()
                    .padding(horizontal = Space.s, vertical = Space.s)
            ) {
                Text(
                    text = scene.name,
                    style = MaterialTheme.typography.titleSmall.copy(
                        // 图片再亮也能读：文字自带投影
                        shadow = androidx.compose.ui.graphics.Shadow(
                            color = Color.Black.copy(alpha = 0.75f),
                            offset = androidx.compose.ui.geometry.Offset(0f, 1.5f),
                            blurRadius = 8f
                        )
                    ),
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White
                )
                Text(
                    // 之前固定写「随机切换」，与实际的顺序/随机/单曲模式不符。
                    text = if (state.trackCount > 0) {
                        "${state.trackIndex + 1}/${state.trackCount} · ${state.mode.label}"
                    } else {
                        "${scene.tracks.size} 条 · ${state.mode.label}"
                    },
                    style = MaterialTheme.typography.labelSmall.copy(
                        shadow = androidx.compose.ui.graphics.Shadow(
                            color = Color.Black.copy(alpha = 0.7f),
                            offset = androidx.compose.ui.geometry.Offset(0f, 1f),
                            blurRadius = 6f
                        )
                    ),
                    color = Color.White.copy(alpha = 0.85f)
                )
                Spacer(Modifier.height(Space.xs))
                TransportRow(
                    playing = state.playing,
                    onToggle = onToggle,
                    onPrevious = onPrevious,
                    onNext = onNext,
                    mode = state.mode.label,
                    onModeClick = onModeClick,
                    container = Color.White.copy(alpha = 0.22f),
                    buttonSize = 30
                )
                Spacer(Modifier.height(Space.xxs))
                VolumeRow(
                    volume = state.volume,
                    onVolumeChange = onVolume,
                    modifier = Modifier.fillMaxWidth(),
                    tint = Color.White
                )
                if (error != null) {
                    Spacer(Modifier.height(Space.xxs))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = error,
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFFB4AB),
                            modifier = Modifier.weight(1f)
                        )
                        Surface(
                            onClick = onRetry,
                            shape = RoundedCornerShape(50),
                            color = Color.White.copy(alpha = 0.22f)
                        ) {
                            Text(
                                text = "重试",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
