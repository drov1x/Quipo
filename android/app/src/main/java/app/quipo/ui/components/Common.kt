package app.quipo.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import android.os.Build
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import app.quipo.data.Task
import app.quipo.domain.DateLabels
import app.quipo.domain.Quadrant
import app.quipo.domain.quadrant
import app.quipo.ui.theme.CardShape
import app.quipo.ui.theme.QuadrantColors
import app.quipo.ui.theme.QuadrantPalette
import app.quipo.ui.theme.SelectedTokens
import app.quipo.ui.theme.Space
import app.quipo.ui.theme.readableBoundary
import app.quipo.ui.theme.readableOnColor
import app.quipo.ui.repeat.LocalRepeatCardInfo
import app.quipo.ui.repeat.LocalToday
import app.quipo.ui.repeat.RepeatCardInfo
import app.quipo.ui.repeat.RepeatFormat

/**
 * 四象限语义色（M-GLB-01）。取色源已收口到 [app.quipo.ui.theme.QuadrantPalette]，
 * UI 与桌面小组件共用；这里只负责按当前生效主题（不是系统主题）取色。
 */
@Composable
fun quadrantColors(q: Quadrant): QuadrantColors {
    // 用"当前生效主题"而不是系统主题：设置里可以强制浅/深色，
    // 两者不一致时（系统深色 + 应用浅色）会串色
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    return QuadrantPalette.of(q, dark)
}

/** 四象限的罗马数字，作为「徽章」里的字。 */
fun quadrantNumeral(q: Quadrant): String = when (q) {
    Quadrant.Q1 -> "Ⅰ"
    // 编号即标准艾森豪威尔矩阵位置：第一行 重要且紧急 / 重要不紧急，第二行 紧急不重要 / 不重要不紧急
    Quadrant.Q2 -> "Ⅱ"
    Quadrant.Q3 -> "Ⅲ"
    Quadrant.Q4 -> "Ⅳ"
}

/** 实心圆形徽章：v2 的视觉记忆点。 */
@Composable
fun QuadrantBadge(q: Quadrant, size: Int = 24) {
    val colors = quadrantColors(q)
    Box(
        modifier = Modifier
            .size(size.dp)
            .background(colors.accent, CircleShape),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = quadrantNumeral(q),
            color = colors.onAccent,
            style = TextStyle(
                fontSize = (size * 0.52).sp,
                lineHeight = (size * 0.52).sp,
                fontWeight = FontWeight.Bold,
                platformStyle = PlatformTextStyle(includeFontPadding = false)
            )
        )
    }
}

/**
 * 日程行：大圆角、无描边、柔和投影。
 * 左侧用「圆形勾选框」承载优先级颜色，替代 v1 的 4dp 细色条。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun TaskRow(
    task: Task,
    onClick: () -> Unit,
    onToggleDone: () -> Unit,
    modifier: Modifier = Modifier,
    showDate: Boolean = false,
    /** 归属清单的强调色；null 表示不画（比如月历里的紧凑行）。 */
    accentColor: Color? = null,
    /** 0 不显示 / 1 外发光 / 2 右缘渐变 / 3 右下光弧。 */
    glowStyle: Int = 1,
    /** 多选态：左侧圆圈换成灰色圆角方形选择框，整行点击切换选中。 */
    selectionMode: Boolean = false,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null
) {
    val colors = quadrantColors(task.quadrant())
    val dark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val showGlow = accentColor != null && glowStyle != 0
    // 逾期视觉统一走进程级 today（跨天会重组）；重复积压由 ScheduleApp 下发。
    val today = LocalToday.current
    val repeatInfo = LocalRepeatCardInfo.current[task.id] ?: RepeatCardInfo.EMPTY
    val overdueDays = if (task.done) 0 else RepeatFormat.overdueDays(task.dueAt, today)
    val backlogLabel = if (task.done) null else RepeatFormat.backlogLabel(repeatInfo.pendingOverdue)
    // 停止重复后可能保留多个 PENDING，但列表只展示最早一期：在卡片上明示还有几期。
    val retainedLabel = if (!task.done && !RepeatFormat.isRepeating(task)) {
        RepeatFormat.retainedPendingLabel(repeatInfo)
    } else {
        null
    }

    // 样式 1：外发光（深色彩色阴影 / 浅色普通阴影，比 dock 淡一档）
    // 样式 2/3：浅色按 Q8 一律退化为中性阴影，彩色光只在深色保留（Q8/Q9）。
    val glowModifier = when {
        showGlow && glowStyle == 1 -> Modifier.shadow(
            // 深色品牌光小幅校准（M-U01-11/U01-41，≤30%）；浅色仍是普通阴影。
            elevation = if (dark) 18.dp else 4.dp,
            shape = CardShape,
            clip = false,
            ambientColor = if (dark) accentColor!!.copy(alpha = 0.34f) else Color.Black,
            spotColor = if (dark) accentColor.copy(alpha = 0.52f) else Color.Black
        )

        showGlow && !dark -> Modifier.shadow(
            elevation = 3.dp,
            shape = CardShape,
            clip = false,
            ambientColor = Color.Black,
            spotColor = Color.Black
        )

        else -> Modifier
    }

    val selectedColor = SelectedTokens.container(
        accent = MaterialTheme.colorScheme.primary,
        surface = MaterialTheme.colorScheme.surface,
        dark = dark
    )
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .then(glowModifier)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
                onLongClickLabel = if (onLongClick != null) "多选" else null
            ),
        shape = CardShape,
        color = if (selected) selectedColor else MaterialTheme.colorScheme.surface,
        border = if (selected) {
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f))
        } else if (overdueDays > 0) {
            // 逾期：警示色描边；多选选中时上面的主色描边优先，两者不叠加。
            BorderStroke(1.5.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.75f))
        } else {
            null
        },
        // 阴影交给上面的 modifier，避免叠两层
        shadowElevation = 0.dp
    ) {
        Box(Modifier.fillMaxWidth()) {
            // 样式 2：右缘线性渐变（右下最亮，向左上均匀变淡）；浅色不画彩色光（Q8）。
            if (showGlow && dark && glowStyle == 2) {
                Box(
                    Modifier
                        .matchParentSize()
                        .background(
                            Brush.horizontalGradient(
                                0.68f to Color.Transparent,
                                1f to accentColor!!.copy(alpha = 0.32f)
                            )
                        )
                )
            }
            // 样式 3：右下角光弧（贴右下圆角的一段光，往左上淡出）；浅色不画彩色光（Q8）。
            if (showGlow && dark && glowStyle == 3) {
                val lineGlow = remember { LineGlowShader() }
                Box(
                    Modifier
                        .matchParentSize()
                        .clip(CardShape)
                        .drawBehind {
                            // 线光源 + 二次衰减，交给 AGSL 距离场算；
                            // RuntimeShader 是 API 33+，低版本设备退回横向线性渐变（形状差一点，但不会崩）
                            val brush = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                lineGlow.brush(
                                    color = accentColor!!,
                                    size = size
                                )
                            } else {
                                null
                            }
                            if (brush != null) {
                                drawRect(brush = brush, size = size)
                            } else {
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        0.55f to Color.Transparent,
                                        1f to accentColor.copy(alpha = 0.32f)
                                    ),
                                    size = size
                                )
                            }
                        }
                )
            }
            Row(
                modifier = Modifier
                    .heightIn(min = Space.rowMinHeight)
                    // 勾选圈外层可点区 44dp（视觉圆仍 28dp）：左侧少让 8dp，让圆和标题的位置保持不变
                    .padding(
                        start = Space.xs,
                        top = Space.rowPaddingV,
                        end = Space.m,
                        bottom = Space.rowPaddingV
                    ),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (selectionMode) {
                    SelectionCheck(checked = selected, onClick = onClick)
                } else {
                    CircleCheck(
                        checked = task.done,
                        color = colors.accent,
                        onColor = colors.onAccent,
                        backgroundColor = if (selected) selectedColor else MaterialTheme.colorScheme.surface,
                        onClick = onToggleDone
                    )
                }
                Spacer(Modifier.width(Space.xs))
                Column(Modifier.weight(1f)) {
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.bodyLarge,
                    textDecoration = if (task.done) TextDecoration.LineThrough else null,
                    color = MaterialTheme.colorScheme.onSurface.copy(
                        alpha = if (task.done) 0.45f else 1f
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(Space.xxs))
                Text(
                    text = metaText(task, showDate, today),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (overdueDays > 0 || backlogLabel != null || retainedLabel != null) {
                    Spacer(Modifier.height(Space.xxs))
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(Space.s),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (overdueDays > 0) {
                            Text(
                                text = "已逾期 $overdueDays 天",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        if (backlogLabel != null) {
                            Text(
                                text = backlogLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.85f)
                            )
                        }
                        if (retainedLabel != null) {
                            Text(
                                text = retainedLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
                }
            }
        }
    }
}

/**
 * 圆形勾选框：边框用象限色，勾选后整圆填色。
 *
 * 视觉圆仍是 [size]（默认 28dp，番茄钟里 22dp），但外层可点区域至少 44dp，
 * 保证手指点得中；外层透明、不画背景，所以视觉位置/大小不变。
 */
@Composable
fun CircleCheck(
    checked: Boolean,
    color: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    /** 圆的直径，默认和日程行一致；番茄钟里用更小的一号。 */
    size: Dp = 28.dp,
    /** 外层可点区域的最小边长（无障碍触控目标 ≥44dp）。 */
    touchTarget: Dp = Space.touchMin,
    /** 可选的无障碍标签；不传时保持旧页面的现有语义不变。 */
    accessibilityLabel: String? = null,
    /** 勾选后的对勾色；不传时按填充色自动取可读前景。象限场景传各自 onAccent。 */
    onColor: Color? = null,
    /** 未选中描边所压的背景；默认页面 surface，用于派生 ≥3:1 的边界色。 */
    backgroundColor: Color = MaterialTheme.colorScheme.surface
) {
    val stroke = if (size >= 26.dp) 2.dp else 1.5.dp
    val outer = maxOf(size, touchTarget)
    val checkColor = onColor ?: readableOnColor(color)
    // 未选中环不再用 75% 透明（会掉到 3:1 以下）；保留色相并校正到至少 3:1。
    val boundaryColor = readableBoundary(color, backgroundColor)
    Box(
        modifier = modifier
            .size(outer)
            // 先裁成圆形，水波纹才会跟着圆走；否则波纹是外接矩形
            .clip(CircleShape)
            // 用 toggleable 暴露「复选框 + 已勾选/未勾选」语义，TalkBack 能读出来
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onClick() })
            .then(
                if (accessibilityLabel != null) {
                    Modifier.semantics { contentDescription = accessibilityLabel }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .then(
                    if (checked) {
                        Modifier.background(color, CircleShape)
                    } else {
                        Modifier.border(stroke, boundaryColor, CircleShape)
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            if (checked) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = "已完成",
                    tint = checkColor,
                    modifier = Modifier.size(size * 0.57f)
                )
            }
        }
    }
}

/**
 * 多选态选择框：灰色圆角方形（不再用象限色圆圈），未选灰描边、选中灰底白勾。
 * 外层 44dp 触控，视觉框 22dp；与 [CircleCheck] 占同一个左侧位置，切换选择态时行不跳动。
 */
@Composable
fun SelectionCheck(
    checked: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
    touchTarget: Dp = Space.touchMin,
    /** 可选的无障碍标签；不传时保持旧页面的现有语义不变。 */
    accessibilityLabel: String? = null
) {
    val outer = maxOf(size, touchTarget)
    val shape = RoundedCornerShape(7.dp)
    val gray = Color(0xFF8E8E93)
    val surface = MaterialTheme.colorScheme.surface
    // 中性选择框也要满足非文字边界：描边 ≥3:1；选中填充上的勾 ≥4.5:1。
    val fillColor = readableBoundary(gray, surface, minRatio = 3f)
    val borderColor = readableBoundary(Color(0xFF9A9AA0), surface, minRatio = 3f)
    val checkColor = readableOnColor(fillColor, minRatio = 4.5f)
    Box(
        modifier = modifier
            .size(outer)
            .clip(CircleShape)
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onClick() })
            .then(
                if (accessibilityLabel != null) {
                    Modifier.semantics { contentDescription = accessibilityLabel }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(size)
                .clip(shape)
                .then(
                    if (checked) {
                        Modifier.background(fillColor, shape)
                    } else {
                        Modifier.border(2.dp, borderColor, shape)
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            if (checked) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = null,
                    tint = checkColor,
                    modifier = Modifier.size(size * 0.62f)
                )
            }
        }
    }
}

private fun metaText(
    task: Task,
    showDate: Boolean,
    today: java.time.LocalDate
): androidx.compose.ui.text.AnnotatedString {
    return buildAnnotatedString {
        val timeStyle = SpanStyle(fontWeight = FontWeight.SemiBold, fontFeatureSettings = "tnum")
        val dueAt = task.dueAt
        if (dueAt != null) {
            withStyle(timeStyle) {
                if (showDate) append("${DateLabels.dayTitle(DateLabels.toDate(dueAt), today)} ")
                append(DateLabels.time(dueAt))
            }
        } else {
            append("未安排")
        }
        append("  ·  ")
        append(task.listLabel())
    }
}

/** 清单展示名：没有归属清单的日程（listId 为空）统一显示成「收件箱」。 */
fun Task.listLabel(): String =
    if (listId == null || listName.isBlank()) "收件箱" else listName

/**
 * 逾期/积压小标签（自绘任务行的页面共用）：未完成且到期日早于今天 →「已逾期 N 天」；
 * 重复任务还有多期逾期 → 追加「积压 M 次」。没有内容时不占位。
 */
@Composable
fun OverdueTag(
    task: Task,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.labelMedium
) {
    val today = LocalToday.current
    val info = LocalRepeatCardInfo.current[task.id] ?: RepeatCardInfo.EMPTY
    if (task.done) return
    val days = RepeatFormat.overdueDays(task.dueAt, today)
    val backlog = RepeatFormat.backlogLabel(info.pendingOverdue)
    if (days <= 0 && backlog == null) return
    Text(
        text = listOfNotNull(
            if (days > 0) "已逾期 $days 天" else null,
            backlog
        ).joinToString(" · "),
        style = style,
        color = MaterialTheme.colorScheme.error,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
    )
}

/** 空状态：图标圆底 + 两级文字，居中。 */
@Composable
fun EmptyHint(
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    /** 传了就变成可点的"新建"入口，和右下角的 + 一样。 */
    onAdd: (() -> Unit)? = null
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Space.l, vertical = 56.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer, CircleShape)
                .then(
                    if (onAdd != null) {
                        Modifier.clickable(onClick = onAdd)
                    } else {
                        Modifier
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "＋",
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                fontSize = 28.sp,
                fontWeight = FontWeight.Light
            )
        }
        Spacer(Modifier.height(Space.l))
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 280.dp)
        )
        Spacer(Modifier.height(Space.xs))
        Text(
            text = description,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.widthIn(max = 280.dp)
        )
    }
}

/** 日期分组标题：小方块色标 + 标题 + 计数。 */
@Composable
fun DayHeader(title: String, count: Int) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.background)
            .heightIn(min = 36.dp)
            .padding(top = Space.m, bottom = Space.xs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(width = 3.dp, height = 14.dp)
                .background(MaterialTheme.colorScheme.primary, CircleShape)
        )
        Spacer(Modifier.width(Space.s))
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = "$count 项",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
