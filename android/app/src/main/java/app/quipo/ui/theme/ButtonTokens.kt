package app.quipo.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Android 共享按钮角色（M-BTN-01 的 Android 对照）。
 *
 * Android 的 Material 组件已经比较统一，B0 只固定“语义 → 颜色/尺寸”的映射，
 * 供 B1–B6 替换真正误用的按钮；不要求所有页面立刻换控件。
 */
enum class ButtonRole {
    /** 每屏最多一个的主操作（保存/新建/确认）。 */
    Primary,

    /** 次操作（取消、返回、次要动作），用主色容器。 */
    Secondary,

    /** 轻量文字/图标动作，无容器。 */
    Tertiary,

    /** 危险操作：删除/清空/放弃修改。颜色必须来自 `colorScheme.error`，不得用 Q1。 */
    Danger,

    /** 可选中的 chip / 分段 / 筛选。 */
    Selectable,

    /** 纯图标按钮（触控 ≥48dp）。 */
    Icon,

    /** 菜单项/下拉项。 */
    Menu
}

/** 一个按钮角色的解析结果。 */
data class ButtonSpec(
    val role: ButtonRole,
    val minHeight: Dp,
    val corner: Dp,
    val filled: Boolean,
    /** 该角色是否允许用四象限色；危险角色必须为 false。 */
    val usesQuadrantAccent: Boolean = false
)

/** 按钮角色对应的容器/前景色。 */
data class ButtonRoleColors(
    val container: Color,
    val content: Color
)

object ButtonTokens {

    private val specs = mapOf(
        ButtonRole.Primary to ButtonSpec(ButtonRole.Primary, 48.dp, 18.dp, filled = true),
        ButtonRole.Secondary to ButtonSpec(ButtonRole.Secondary, 48.dp, 18.dp, filled = true),
        ButtonRole.Tertiary to ButtonSpec(ButtonRole.Tertiary, 44.dp, 12.dp, filled = false),
        // 危险色只来自 error；显式标记不允许象限色（Q1 红只是“重要且紧急”）。
        ButtonRole.Danger to ButtonSpec(ButtonRole.Danger, 48.dp, 18.dp, filled = true, usesQuadrantAccent = false),
        ButtonRole.Selectable to ButtonSpec(ButtonRole.Selectable, 44.dp, 20.dp, filled = true),
        ButtonRole.Icon to ButtonSpec(ButtonRole.Icon, 48.dp, 24.dp, filled = false),
        ButtonRole.Menu to ButtonSpec(ButtonRole.Menu, 48.dp, 12.dp, filled = false)
    )

    fun spec(role: ButtonRole): ButtonSpec = specs.getValue(role)

    /** 角色配色；Danger 引用 `colorScheme.error`，与四象限无关。 */
    @Composable
    fun colors(role: ButtonRole): ButtonRoleColors {
        val scheme = MaterialTheme.colorScheme
        return when (role) {
            ButtonRole.Primary -> ButtonRoleColors(scheme.primary, scheme.onPrimary)
            ButtonRole.Secondary -> ButtonRoleColors(scheme.primaryContainer, scheme.onPrimaryContainer)
            ButtonRole.Tertiary -> ButtonRoleColors(Color.Transparent, scheme.primary)
            ButtonRole.Danger -> ButtonRoleColors(scheme.error, scheme.onError)
            ButtonRole.Selectable -> ButtonRoleColors(scheme.primaryContainer, scheme.onPrimaryContainer)
            ButtonRole.Icon -> ButtonRoleColors(Color.Transparent, scheme.onSurfaceVariant)
            ButtonRole.Menu -> ButtonRoleColors(scheme.surfaceContainerHigh, scheme.onSurface)
        }
    }
}
