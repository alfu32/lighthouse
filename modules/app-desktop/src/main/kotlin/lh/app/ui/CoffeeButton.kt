package lh.app.ui

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Insets
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.Icon
import javax.swing.JButton

/** "Buy me a coffee": a yellow rounded button for the title bar (or the row under a native title bar). Same colours in light and dark themes. */
class CoffeeButton : JButton(LABEL) {
    /** True when only the cup is shown (the bar is too narrow for the label). */
    var compact: Boolean = false
        set(v) {
            if (v == field) return
            field = v
            text = if (v) "" else LABEL
            border = pad()
            revalidate(); repaint()
        }

    /** The focus ring shows only when focus arrived by Tab / Shift+Tab, not as the window's first focus owner or after a click. */
    private var byKeyboard = false

    init {
        addFocusListener(object : java.awt.event.FocusAdapter() {
            override fun focusGained(e: java.awt.event.FocusEvent) {
                byKeyboard = e.cause == java.awt.event.FocusEvent.Cause.TRAVERSAL_FORWARD || e.cause == java.awt.event.FocusEvent.Cause.TRAVERSAL_BACKWARD ||
                    e.cause == java.awt.event.FocusEvent.Cause.TRAVERSAL
                repaint()
            }
            override fun focusLost(e: java.awt.event.FocusEvent) { byKeyboard = false; repaint() }
        })
        name = "titlebar-coffee"
        icon = CoffeeCupIcon
        toolTipText = "Support Lighthouse"
        getAccessibleContext().accessibleName = "Buy me a coffee"
        getAccessibleContext().accessibleDescription = "Shows a QR code to support Lighthouse"
        isFocusable = true
        isContentAreaFilled = false; isBorderPainted = false; isOpaque = false
        isFocusPainted = false
        foreground = INK
        font = font.deriveFont(Font.BOLD)
        iconTextGap = 6
        margin = Insets(0, 0, 0, 0)
        border = pad()
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        alignmentY = 0.5f
    }

    override fun updateUI() {
        super.updateUI()
        // the look and feel resets these: the button paints itself
        isContentAreaFilled = false; isBorderPainted = false; isOpaque = false; isFocusPainted = false
        foreground = INK
        border = pad()
    }

    private fun pad() = javax.swing.BorderFactory.createEmptyBorder(3, if (compact) 8 else 10, 3, if (compact) 8 else 12)

    override fun getPreferredSize(): Dimension {
        val d = super.getPreferredSize()
        return Dimension(d.width, maxOf(d.height, 24))
    }
    override fun getMaximumSize() = preferredSize

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val fill = when { model.isPressed && model.isArmed -> PRESSED; model.isRollover -> HOVER; else -> YELLOW }
            val shape = RoundRectangle2D.Double(0.5, 0.5, width - 1.0, height - 1.0, 12.0, 12.0)
            g2.color = fill; g2.fill(shape)
            g2.color = EDGE; g2.stroke = BasicStroke(1f); g2.draw(shape)
            if (isFocusOwner && byKeyboard) {
                g2.color = INK; g2.stroke = BasicStroke(2f)
                g2.draw(RoundRectangle2D.Double(2.0, 2.0, width - 4.0, height - 4.0, 9.0, 9.0))
            }
        } finally { g2.dispose() }
        super.paintComponent(g)
    }

    companion object {
        const val LABEL = "Buy me a coffee"
        val YELLOW = Color(0xFFDD00)
        val HOVER = Color(0xFFE63D)
        val PRESSED = Color(0xF0C800)
        val EDGE = Color(0xD9BA00)
        val INK = Color(0x1A1A1A)
    }
}

/** A small coffee cup (16 x 16): steam, a brown cup with a handle on a saucer; drawn in code, no glyph font needed. */
object CoffeeCupIcon : Icon {
    override fun getIconWidth() = 16
    override fun getIconHeight() = 16
    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            g2.translate(x, y)
            val ink = Color(0x1A1A1A)
            g2.color = ink
            g2.stroke = BasicStroke(1.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            // steam
            for (sx in doubleArrayOf(5.2, 8.0)) {
                val p = Path2D.Double(); p.moveTo(sx, 4.6); p.curveTo(sx - 1.2, 3.6, sx + 1.2, 2.6, sx, 1.4); g2.draw(p)
            }
            // handle
            g2.draw(Ellipse2D.Double(11.0, 6.4, 3.4, 3.6))
            // cup
            val cup = Path2D.Double()
            cup.moveTo(2.8, 5.8); cup.lineTo(12.0, 5.8); cup.lineTo(11.4, 10.6); cup.quadTo(11.0, 12.6, 9.0, 12.6); cup.lineTo(5.8, 12.6); cup.quadTo(3.8, 12.6, 3.4, 10.6); cup.closePath()
            g2.color = Color(0x6F4E37); g2.fill(cup); g2.color = ink; g2.draw(cup)
            // saucer
            g2.draw(java.awt.geom.Line2D.Double(1.8, 14.4, 13.2, 14.4))
        } finally { g2.dispose() }
    }
}
