package app.quipo.ui.settings

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.quipo.data.Task
import app.quipo.ui.components.TaskRow
import app.quipo.ui.theme.Space

/**
 * 归属色样式二级页：每种样式配一张实物卡片预览，选完立刻生效。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CardStyleScreen(
    current: Int,
    onChange: (Int) -> Unit,
    onBack: () -> Unit
) {
    val previewTask = Task(
        id = 0L,
        title = "背单词",
        dueAt = System.currentTimeMillis(),
        listName = "工作"
    )

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text("归属色样式") },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                ),
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Space.pageGutter)
        ) {
            Text(
                text = "用清单颜色标记每条日程的归属。四种都试给你看，选最顺眼的。",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(Space.m))

            listOf(
                0 to ("不显示" to "只靠文字区分，最干净"),
                1 to ("阴影 / 外发光" to "浅色下是柔和阴影，深色下透出清单色的光"),
                2 to ("右缘渐变" to "右下角最亮，向左上淡出"),
                3 to ("右下光弧" to "从右下角向卡片中心渐隐")
            ).forEach { (style, meta) ->
                StylePreview(
                    title = meta.first,
                    subtitle = meta.second,
                    selected = current == style,
                    style = style,
                    previewTask = previewTask,
                    onClick = { onChange(style) }
                )
                Spacer(Modifier.height(Space.m))
            }

            Spacer(Modifier.height(Space.xxl))
            Text(
                text = "深浅两种主题下效果略有差异：外发光在深色下更明显，浅色下接近普通阴影。",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(Space.xxl))
        }
    }
}

@Composable
private fun StylePreview(
    title: String,
    subtitle: String,
    selected: Boolean,
    style: Int,
    previewTask: Task,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                shape = RoundedCornerShape(22.dp)
            )
            .clickable(onClick = onClick)
            .padding(Space.m)
    ) {
        // 预览卡片：用当前主色当"清单色"，直接看效果
        TaskRow(
            task = previewTask,
            onClick = {},
            onToggleDone = {},
            accentColor = MaterialTheme.colorScheme.primary,
            glowStyle = style
        )
        Spacer(Modifier.height(Space.m))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(horizontal = Space.s)
        )
        Spacer(Modifier.height(2.dp))
        Text(
            text = subtitle,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Space.s)
        )
    }
}
