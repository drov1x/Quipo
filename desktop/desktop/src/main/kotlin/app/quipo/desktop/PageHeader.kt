package app.quipo.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * 主页面统一标题行：高度 74dp、标题 30sp / 副标题 12sp 的基线与行距、左右 gutter 26/22。
 * 不负责页面骨架；日程 / 四象限的标题仍在中栏（左栏之后），其余页面仍贴窗口左边。
 */
@Composable
fun PageHeader(
    title: String,
    subtitle: String,
    modifier: Modifier = Modifier,
    dragChrome: WindowChromeController? = null,
    endPadding: Dp = Space.pageEnd,
    actions: @Composable RowScope.() -> Unit = {}
) {
    Row(
        modifier.fillMaxWidth().height(74.dp).padding(start = Space.pageGutter, end = endPadding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            Modifier.weight(1f).fillMaxHeight()
                .then(if (dragChrome != null) Modifier.windowDrag(dragChrome) else Modifier),
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                title, style = AppType.display, color = Ink.ink,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                subtitle, style = AppType.meta, color = Ink.muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
        actions()
    }
}
