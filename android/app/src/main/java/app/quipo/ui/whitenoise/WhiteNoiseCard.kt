package app.quipo.ui.whitenoise

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.quipo.data.WhiteNoiseController
import app.quipo.domain.WhiteNoiseScene
import app.quipo.ui.theme.Space

/**
 * 番茄钟页上的白噪音卡片。
 *
 * 背景是"正在播放的场景"的封面（多个在播时取第一个，都没播时取第一个有音轨的），
 * 点空白区域进入完整的信息流页面。
 */
@Composable
fun WhiteNoiseCard(
    scenes: List<WhiteNoiseScene>,
    states: Map<String, WhiteNoiseController.SceneState>,
    errors: Map<String, String> = emptyMap(),
    onToggle: (WhiteNoiseScene) -> Unit,
    onNext: (WhiteNoiseScene) -> Unit,
    /** 上一首；调用方没接时默认空实现，避免误触播放/暂停。 */
    onPrevious: (WhiteNoiseScene) -> Unit = {},
    onVolume: (WhiteNoiseScene, Float) -> Unit,
    onSelect: (WhiteNoiseScene) -> Unit,
    onOpen: () -> Unit,
    expand: Boolean = false,
    modifier: Modifier = Modifier
) {
    val playing = scenes.firstOrNull { states[it.id]?.playing == true }
    // 暂停的场景仍是「当前场景」：之前只看 playing，暂停后面板会退回第一个场景并丢掉状态。
    val paused = scenes.firstOrNull { states[it.id]?.paused == true }
    val featured = playing ?: paused ?: scenes.firstOrNull() ?: return
    val state = states[featured.id] ?: WhiteNoiseController.SceneState()

    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(if (expand) Modifier.fillMaxHeight() else Modifier.height(178.dp))
            .clip(RoundedCornerShape(22.dp))
            .clickable(onClick = onOpen)
    ) {
        SceneCover(scene = featured, modifier = Modifier.fillMaxSize())
        // 控件区压一层灰色蒙版
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color(0xFF505050).copy(alpha = 0.15f),
                        0.4f to Color(0xFF4A4A4A).copy(alpha = 0.55f),
                        1f to Color(0xFF3A3A3A).copy(alpha = 0.92f)
                    )
                )
        )

        Column(Modifier.fillMaxSize().padding(Space.m)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        text = featured.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White
                    )
                    Text(
                        text = when {
                            playing != null -> "正在播放 · ${playing.nameOf(state)}"
                            paused != null -> "已暂停 · ${paused.nameOf(state)}"
                            scenes.isEmpty() -> "把音频放进 whitenoise 目录即可出现"
                            else -> "白噪音 · 点卡片进入"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.75f)
                    )
                }
                TransportRow(
                    playing = state.playing,
                    onToggle = { onToggle(featured) },
                    onPrevious = { onPrevious(featured) },
                    onNext = { onNext(featured) }
                )
            }

            errors[featured.id]?.let { message ->
                Text(
                    text = "$message · 进入白噪音页可重试",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFFFB4AB)
                )
            }

            Spacer(Modifier.weight(1f))

            // 场景切换
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(Space.xs)
            ) {
                scenes.forEach { scene ->
                    val active = scene.id == featured.id
                    Surface(
                        onClick = { onSelect(scene) },
                        shape = RoundedCornerShape(50),
                        color = if (active) Color.White.copy(alpha = 0.92f)
                        else Color.Black.copy(alpha = 0.35f)
                    ) {
                        Text(
                            text = scene.name,
                            style = MaterialTheme.typography.labelSmall,
                            color = if (active) Color.Black else Color.White,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }

            Spacer(Modifier.height(Space.xs))
            VolumeRow(
                volume = state.volume,
                onVolumeChange = { onVolume(featured, it) },
                modifier = Modifier.fillMaxWidth(),
                tint = Color.White
            )
        }
    }
}

private fun WhiteNoiseScene.nameOf(state: WhiteNoiseController.SceneState): String =
    tracks.getOrNull(state.trackIndex)?.substringAfterLast('/')?.substringBeforeLast('.')
        ?: name
