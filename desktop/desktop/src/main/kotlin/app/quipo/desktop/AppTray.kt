package app.quipo.desktop

import java.awt.AWTEvent
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.GraphicsDevice
import java.awt.GraphicsEnvironment
import java.awt.Image
import java.awt.MouseInfo
import java.awt.Point
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.Toolkit
import java.awt.TrayIcon
import java.awt.event.AWTEventListener
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseListener
import java.awt.event.MouseMotionListener
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import javax.swing.Icon
import javax.swing.JPanel
import javax.swing.JWindow
import javax.swing.SwingUtilities
import javax.swing.Timer

// ---------------------------------------------------------------------------
// 托盘右键菜单（Swing 自绘，保证中文字形 + 圆角面板）
// ---------------------------------------------------------------------------

/**
 * 托盘菜单动作。菜单模型、Swing 菜单和单测都按这个枚举分发。
 */
enum class TrayMenuAction {
    OPEN,
    SYNC_NOW,
    REMINDER_SETTINGS,
    COMPLETE_LATEST,
    SNOOZE_LATEST,
    AUTOSTART,
    QUIT
}

/**
 * 托盘右键菜单的一项（纯数据，方便单测）。
 *
 * [Item] 普通菜单项；[Check] 带勾选的菜单项（开机自启）；[Separator] 分隔线。
 */
sealed interface TrayMenuEntry {
    data class Item(
        val action: TrayMenuAction,
        val label: String,
        val enabled: Boolean = true
    ) : TrayMenuEntry

    data class Check(
        val action: TrayMenuAction,
        val label: String,
        val checked: Boolean
    ) : TrayMenuEntry

    data object Separator : TrayMenuEntry
}

/**
 * 右键菜单模型：顺序、分隔线位置、开机自启是否出现以及勾选状态都由这里决定。
 *
 * 与旧 Compose `Tray { ... }` DSL 保持一致：打开 / 同步 / 提醒设置 / 完成最近提醒 /
 * 稍后 N 分钟 / （支持时）开机自启 / 退出。连续分隔线会合并成一条。
 */
fun trayMenuEntries(
    autostartSupported: Boolean,
    autostart: Boolean,
    snoozeMinutes: Int
): List<TrayMenuEntry> {
    val entries = mutableListOf<TrayMenuEntry>()
    fun separator() {
        if (entries.isNotEmpty() && entries.last() !is TrayMenuEntry.Separator) {
            entries += TrayMenuEntry.Separator
        }
    }

    entries += TrayMenuEntry.Item(TrayMenuAction.OPEN, "打开 Quipo")
    entries += TrayMenuEntry.Item(TrayMenuAction.SYNC_NOW, "立即同步")
    entries += TrayMenuEntry.Item(TrayMenuAction.REMINDER_SETTINGS, "提醒设置…")
    entries += TrayMenuEntry.Item(TrayMenuAction.COMPLETE_LATEST, "完成最近提醒")
    entries += TrayMenuEntry.Item(TrayMenuAction.SNOOZE_LATEST, "稍后 $snoozeMinutes 分钟")
    separator()
    if (autostartSupported) {
        entries += TrayMenuEntry.Check(TrayMenuAction.AUTOSTART, "开机自启", autostart)
    }
    separator()
    entries += TrayMenuEntry.Item(TrayMenuAction.QUIT, "退出")
    return entries
}

/**
 * 托盘菜单字体：优先系统中文字体，避免默认字体缺中文字形出现豆腐块。
 * 纯函数便于单测；[available] 是系统字体族名集合。
 */
internal fun pickTrayFontFamily(available: Set<String>): String =
    listOf("Microsoft YaHei UI", "Microsoft YaHei", "Segoe UI", "Dialog")
        .firstOrNull { it in available }
        ?: Font.DIALOG

/** 菜单与触发点之间的间隙（像素）。 */
internal const val TRAY_MENU_GAP = 8

/**
 * 托盘菜单定位：默认在触发点**左上方**展开（菜单右下角离触发点 [gap] 像素），
 * 贴屏幕边时夹回可用区域，保证整块菜单可见、不盖住触发点。
 *
 * 纯函数，方便单测。
 */
internal fun placeTrayMenu(
    trigger: Point,
    menuSize: Dimension,
    bounds: Rectangle,
    gap: Int = TRAY_MENU_GAP
): Point {
    val maxX = (bounds.x + bounds.width - menuSize.width).coerceAtLeast(bounds.x)
    val maxY = (bounds.y + bounds.height - menuSize.height).coerceAtLeast(bounds.y)
    val x = (trigger.x - menuSize.width - gap).coerceIn(bounds.x, maxX)
    val y = (trigger.y - menuSize.height - gap).coerceIn(bounds.y, maxY)
    return Point(x, y)
}

/**
 * 触发点所在屏幕的可用区域（扣掉任务栏等 insets）；找不到时退回主屏。
 */
internal fun availableScreenBoundsAt(point: Point): Rectangle {
    val environment = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val configuration = environment.screenDevices
        .firstOrNull { runCatching { it.defaultConfiguration.bounds.contains(point) }.getOrDefault(false) }
        ?.defaultConfiguration
        ?: environment.defaultScreenDevice.defaultConfiguration
    val bounds = configuration.bounds
    val insets = runCatching { Toolkit.getDefaultToolkit().getScreenInsets(configuration) }.getOrNull()
        ?: return bounds
    return Rectangle(
        bounds.x + insets.left,
        bounds.y + insets.top,
        bounds.width - insets.left - insets.right,
        bounds.height - insets.top - insets.bottom
    )
}

/** 托盘菜单/通知用到的颜色（与深色 UI 的 Ink 令牌一致）。 */
internal object TrayColors {
    val surface = Color(0x1D, 0x1E, 0x21)
    val hover = Color(0x26, 0x27, 0x2B)
    val outline = Color(0x3C, 0x3F, 0x44)
    val text = Color(0xED, 0xEE, 0xF0)
    val muted = Color(0xB0, 0xB4, 0xBA)
    val disabled = Color(0x7E, 0x83, 0x8C)
    val checkFill = Color(0x3A, 0x3D, 0x43)
    val checkMark = Color(0xED, 0xEE, 0xF0)
}

/**
 * 自绘勾选框：不依赖 Swing L&F 的 icon 颜色，深色菜单上也能清楚看出「开/关」。
 * 未勾选 = 灰描边空框；勾选 = 深灰填充 + 白色对勾。
 */
private class TrayCheckIcon(private val checked: Boolean) : Icon {
    override fun getIconWidth(): Int = 14
    override fun getIconHeight(): Int = 14

    override fun paintIcon(c: java.awt.Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = if (checked) TrayColors.checkFill else TrayColors.surface
            g2.fillRoundRect(x + 1, y + 1, 12, 12, 4, 4)
            g2.color = if (checked) TrayColors.checkMark else TrayColors.muted
            g2.stroke = BasicStroke(1.4f)
            g2.drawRoundRect(x + 1, y + 1, 12, 12, 4, 4)
            if (checked) {
                g2.color = TrayColors.checkMark
                g2.stroke = BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.drawLine(x + 4, y + 7, x + 6, y + 9)
                g2.drawLine(x + 6, y + 9, x + 10, y + 4)
            }
        } finally {
            g2.dispose()
        }
    }
}

/**
 * 菜单面板：自绘圆角背景、1px 描边、hover 高亮、分隔线、勾选框与文字。
 * 尺寸由内容决定（宽度 = 左右内边距 + 勾选列 + 最长文字），没有多余空白。
 */
private class TrayMenuPanel(
    private val entries: List<TrayMenuEntry>,
    private val menuFont: Font,
    private val onChoose: (TrayMenuEntry) -> Unit
) : JPanel(), MouseListener, MouseMotionListener {

    private companion object {
        const val ROW_HEIGHT = 34
        const val SEPARATOR_HEIGHT = 9
        const val PAD_V = 6
        const val PAD_LEFT = 12
        const val PAD_RIGHT = 14
        const val CHECK_WIDTH = 14
        const val CHECK_GAP = 8
        const val ARC = 12
    }

    private data class Row(val entry: TrayMenuEntry, val y: Int, val height: Int)

    private val hasCheck = entries.any { it is TrayMenuEntry.Check }
    private val textLeft = PAD_LEFT + if (hasCheck) CHECK_WIDTH + CHECK_GAP else 0
    private val metrics: FontMetrics = getFontMetrics(menuFont)
    private val rows: List<Row>
    private var hoverRow = -1

    /** 面板应有的宽度（紧凑，随内容自适应）。 */
    val contentWidth: Int
    /** 面板应有的高度（行高 + 分隔线 + 上下内边距）。 */
    val contentHeight: Int

    init {
        isOpaque = false
        isFocusable = true
        addMouseListener(this)
        addMouseMotionListener(this)
        var y = PAD_V
        rows = entries.map { entry ->
            val height = if (entry is TrayMenuEntry.Separator) SEPARATOR_HEIGHT else ROW_HEIGHT
            Row(entry, y, height).also { y += height }
        }
        contentHeight = y + PAD_V
        val widest = entries.maxOfOrNull { entry ->
            when (entry) {
                is TrayMenuEntry.Item -> metrics.stringWidth(entry.label)
                is TrayMenuEntry.Check -> metrics.stringWidth(entry.label)
                TrayMenuEntry.Separator -> 0
            }
        } ?: 0
        contentWidth = textLeft + widest + PAD_RIGHT
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            g2.color = TrayColors.surface
            g2.fillRoundRect(0, 0, width - 1, height - 1, ARC, ARC)
            g2.color = TrayColors.outline
            g2.stroke = BasicStroke(1f)
            g2.drawRoundRect(0, 0, width - 1, height - 1, ARC, ARC)

            rows.forEachIndexed { index, row ->
                when (val entry = row.entry) {
                    TrayMenuEntry.Separator -> {
                        g2.color = TrayColors.outline
                        g2.drawLine(10, row.y + row.height / 2, width - 10, row.y + row.height / 2)
                    }

                    is TrayMenuEntry.Item -> paintRow(g2, row, entry.label, index, entry.enabled)

                    is TrayMenuEntry.Check -> {
                        paintRow(g2, row, entry.label, index, enabled = true)
                        TrayCheckIcon(entry.checked).paintIcon(
                            this, g2, PAD_LEFT, row.y + (row.height - 14) / 2
                        )
                    }
                }
            }
        } finally {
            g2.dispose()
        }
    }

    private fun paintRow(g2: Graphics2D, row: Row, label: String, index: Int, enabled: Boolean) {
        if (index == hoverRow) {
            g2.color = TrayColors.hover
            g2.fillRoundRect(4, row.y + 2, width - 8, row.height - 4, 8, 8)
        }
        g2.font = menuFont
        g2.color = if (enabled) TrayColors.text else TrayColors.disabled
        val fm = g2.fontMetrics
        val baseline = row.y + (row.height - fm.height) / 2 + fm.ascent
        g2.drawString(label, textLeft, baseline)
    }

    private fun rowIndexAt(y: Int): Int =
        rows.indexOfFirst { y in it.y until it.y + it.height }

    private fun entryAt(y: Int): TrayMenuEntry? =
        rows.getOrNull(rowIndexAt(y))?.entry?.takeIf { it !is TrayMenuEntry.Separator }

    override fun mouseMoved(e: MouseEvent) {
        val index = rowIndexAt(e.y)
        if (index != hoverRow) {
            hoverRow = index
            repaint()
        }
    }

    override fun mouseExited(e: MouseEvent) {
        if (hoverRow != -1) {
            hoverRow = -1
            repaint()
        }
    }

    override fun mouseClicked(e: MouseEvent) {
        if (e.button == MouseEvent.BUTTON1) entryAt(e.y)?.let(onChoose)
    }

    override fun mousePressed(e: MouseEvent) = Unit
    override fun mouseReleased(e: MouseEvent) = Unit
    override fun mouseEntered(e: MouseEvent) = Unit
    override fun mouseDragged(e: MouseEvent) = Unit
}

/**
 * 自绘的托盘菜单窗口：无边框 `JWindow`，圆角面板，在触发点左上方展开。
 *
 * 透明背景优先（per-pixel translucency，圆角外直接透出桌面）；不支持时退回
 * `setShape(RoundRectangle2D)` 裁圆角，绝不留下黑色底块。
 */
private class TrayMenuWindow(
    entries: List<TrayMenuEntry>,
    font: Font,
    onAction: (TrayMenuAction) -> Unit,
    onAutostartToggle: (Boolean) -> Result<Unit>,
    onNotify: (String, String, Boolean) -> Unit,
    private val onDismissed: (TrayMenuWindow) -> Unit
) : JWindow() {

    private val panel = TrayMenuPanel(entries, font) { entry ->
        when (entry) {
            is TrayMenuEntry.Item -> if (entry.enabled) {
                onAction(entry.action)
                dismiss()
            }

            is TrayMenuEntry.Check -> {
                onAutostartToggle(!entry.checked).exceptionOrNull()?.let { error ->
                    onNotify("开机自启", error.message ?: "设置失败", true)
                }
                dismiss()
            }

            TrayMenuEntry.Separator -> Unit
        }
    }

    /** 点菜单外（应用内任意窗口）或按 Esc 时关闭；跨应用点击由失焦关闭兜底。 */
    private val outsideListener = AWTEventListener { event ->
        when {
            event is MouseEvent && event.id == MouseEvent.MOUSE_PRESSED -> {
                val point = event.locationOnScreen
                if (point != null && !bounds.contains(point)) dismiss()
            }

            event is KeyEvent && event.id == KeyEvent.KEY_PRESSED && event.keyCode == KeyEvent.VK_ESCAPE -> dismiss()
        }
    }

    private var dismissed = false

    init {
        isAlwaysOnTop = true
        focusableWindowState = true
        contentPane = panel
        setSize(panel.contentWidth, panel.contentHeight)
        addWindowFocusListener(object : WindowAdapter() {
            override fun windowLostFocus(e: WindowEvent) = dismiss()
        })
        configureRoundedBackground()
    }

    private fun configureRoundedBackground() {
        val device = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice
        val translucent = runCatching {
            device.isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT)
        }.getOrDefault(false)
        if (translucent) {
            // 圆角外完全透明，露出的就是桌面，不会出现黑边。
            background = Color(0, 0, 0, 0)
        } else {
            background = TrayColors.surface
            runCatching {
                shape = RoundRectangle2D.Float(0f, 0f, width.toFloat(), height.toFloat(), 12f, 12f)
            }
        }
    }

    /** 在触发点 [trigger] 的左上方显示菜单（贴边时自动夹回屏幕可用区域）。 */
    fun openAt(trigger: Point) {
        val bounds = availableScreenBoundsAt(trigger)
        setLocation(placeTrayMenu(trigger, size, bounds))
        isVisible = true
        toFront()
        panel.requestFocusInWindow()
        runCatching {
            Toolkit.getDefaultToolkit().addAWTEventListener(
                outsideListener,
                AWTEvent.MOUSE_EVENT_MASK or AWTEvent.KEY_EVENT_MASK
            )
        }
    }

    fun dismiss() {
        if (dismissed) return
        dismissed = true
        runCatching {
            Toolkit.getDefaultToolkit().removeAWTEventListener(outsideListener)
        }
        isVisible = false
        dispose()
        onDismissed(this)
    }
}

/**
 * 系统托盘控制器：替代 Compose Desktop 的 `Tray`。
 *
 * 根因：Compose 1.7.3 的 `Tray` 在 Windows 上最终是 `java.awt.PopupMenu` 原生菜单，
 * 字体不受控、中文缺字形。这里改用 `java.awt.TrayIcon` + 自绘的 Swing 圆角菜单，
 * 显式指定中文字体；通知走 `TrayIcon.displayMessage`。
 *
 * 生命周期：[install] 注册唯一一个托盘图标，[close] 在退出时移除，不会重复注册。
 */
class TrayController(
    private val entries: () -> List<TrayMenuEntry>,
    private val onAction: (TrayMenuAction) -> Unit,
    private val onAutostartToggle: (Boolean) -> Result<Unit>,
    private val tooltip: String = "Quipo",
    icon: Image = loadTrayImage()
) : AutoCloseable {

    private val systemTray: SystemTray? =
        runCatching { if (SystemTray.isSupported()) SystemTray.getSystemTray() else null }.getOrNull()

    private val trayIcon = TrayIcon(icon, tooltip).apply {
        isImageAutoSize = true
        // 双击（Windows 上托盘图标默认激活方式）显示主窗口。
        addActionListener { onAction(TrayMenuAction.OPEN) }
        addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.button == MouseEvent.BUTTON1 && !recentlyDismissed()) {
                    onAction(TrayMenuAction.OPEN)
                }
            }

            override fun mousePressed(e: MouseEvent) = maybePopup(e)

            override fun mouseReleased(e: MouseEvent) = maybePopup(e)

            private fun maybePopup(e: MouseEvent) {
                // 只在真正的 popup 触发时机弹一次：Windows 上按下/释放都可能带 button=3，
                // 若两边都弹会重建菜单；用 isPopupTrigger 或「右键释放」兜底。
                val trigger = e.isPopupTrigger ||
                    (e.button == MouseEvent.BUTTON3 && e.id == MouseEvent.MOUSE_RELEASED)
                if (!trigger) return
                if (menuWindow != null || recentlyDismissed()) return
                // TrayIcon 的 MouseEvent 坐标不可靠，直接取当前鼠标屏幕坐标。
                val location = runCatching { MouseInfo.getPointerInfo()?.location }.getOrNull()
                showMenuAt(location ?: Point(e.x, e.y))
            }
        })
    }

    private val font: Font by lazy {
        val available = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toSet()
        }.getOrDefault(emptySet())
        Font(pickTrayFontFamily(available), Font.PLAIN, 13)
    }

    private var installed = false
    private var qaTimer: Timer? = null
    private var menuWindow: TrayMenuWindow? = null
    private var menuDismissedAt = 0L

    /** 刚关掉菜单的 300ms 内不再响应托盘点击，避免右键「关掉又立刻打开」。 */
    private fun recentlyDismissed(): Boolean =
        menuDismissedAt != 0L && System.currentTimeMillis() - menuDismissedAt < 300

    /** 注册托盘图标；重复调用无副作用。 */
    fun install() {
        val tray = systemTray ?: return
        if (installed) return
        runCatching { tray.add(trayIcon) }.onSuccess { installed = true }
        scheduleQaPopup()
    }

    /** 显示托盘通知（提醒、关闭到托盘提示、开机自启失败等）。 */
    fun notify(title: String, body: String, warning: Boolean = false) {
        if (!installed) return
        runCatching {
            trayIcon.displayMessage(
                title,
                body,
                if (warning) TrayIcon.MessageType.WARNING else TrayIcon.MessageType.INFO
            )
        }
    }

    /** 在屏幕坐标 [location] 处弹出右键菜单（也在 QA 截图开关下复用）。 */
    fun showMenuAt(location: Point) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater { showMenuAt(location) }
            return
        }
        closeMenu()
        val current = entries()
        if (current.none { it is TrayMenuEntry.Item || it is TrayMenuEntry.Check }) return
        val window = TrayMenuWindow(
            entries = current,
            font = font,
            onAction = onAction,
            onAutostartToggle = onAutostartToggle,
            onNotify = { title, body, warning -> notify(title, body, warning) },
            onDismissed = { dismissed ->
                menuDismissedAt = System.currentTimeMillis()
                if (menuWindow === dismissed) menuWindow = null
            }
        )
        menuWindow = window
        window.openAt(location)
    }

    private fun closeMenu() {
        val window = menuWindow ?: return
        menuWindow = null
        window.dismiss()
    }

    /**
     * QA 验证专用：`SM_TRAY_QA_SHOW=1` 时在任务栏通知区域（右下角）模拟触发点自动弹出菜单。
     * `SM_TRAY_QA_DELAY_MS` 可调延迟（默认 4000ms），方便配合全屏截图。
     */
    private fun scheduleQaPopup() {
        if (System.getenv("SM_TRAY_QA_SHOW") != "1") return
        val delay = System.getenv("SM_TRAY_QA_DELAY_MS")?.toIntOrNull()?.coerceIn(500, 120_000) ?: 4000
        qaTimer = Timer(delay) {
            val screen = GraphicsEnvironment.getLocalGraphicsEnvironment()
                .defaultScreenDevice.defaultConfiguration.bounds
            // 模拟任务栏托盘图标位置：屏幕右下角。
            showMenuAt(Point(screen.x + screen.width - 60, screen.y + screen.height - 50))
        }.apply {
            isRepeats = false
            start()
        }
    }

    override fun close() {
        qaTimer?.stop()
        qaTimer = null
        closeMenu()
        if (installed) {
            runCatching { systemTray?.remove(trayIcon) }
            installed = false
        }
    }
}

/** 托盘图标：沿用打包资源里的 tray.png；缺失时给一个纯色占位，绝不让托盘注册失败。 */
private fun loadTrayImage(): Image =
    runCatching {
        ImageIO.read(TrayController::class.java.getResourceAsStream("/icon/tray.png"))
    }.getOrNull() ?: BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB).apply {
        val g = createGraphics()
        g.color = Color(0x6E, 0x56, 0xCF)
        g.fillRoundRect(0, 0, 16, 16, 4, 4)
        g.dispose()
    }

/**
 * Windows 窗口/任务栏图标：显式使用水印 Logo 的 256px 版本，不能只换打包用的 app.ico，
 * 否则通过调试 classpath 启动时窗口仍会沿用 Java 默认图标。
 */
internal fun loadWindowIconImages(): List<Image> =
    listOfNotNull(
        runCatching {
            TrayController::class.java.getResourceAsStream("/icon/app-256.png")?.use { ImageIO.read(it) }
        }.getOrNull()
    )
