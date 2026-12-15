package lh.app.ui

import java.awt.BasicStroke
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import javax.swing.Icon

/** A small gear, drawn so it takes the text colour of whatever it sits in (tab headers, the strip's settings button). */
class GearIcon(private val size: Int = 14) : Icon {
    override fun getIconWidth() = size
    override fun getIconHeight() = size

    override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g2.color = c?.foreground ?: java.awt.Color.GRAY
            val cx = x + size / 2.0
            val cy = y + size / 2.0
            val outer = size / 2.0 - 0.5
            val inner = outer * 0.74
            val gear = Path2D.Double(Path2D.WIND_EVEN_ODD)
            val teeth = 8
            for (i in 0 until teeth * 2) {
                val a0 = Math.PI * 2 * i / (teeth * 2) - Math.PI / (teeth * 4)
                val a1 = a0 + Math.PI * 2 / (teeth * 2)
                val r = if (i % 2 == 0) outer else inner
                val p0x = cx + r * Math.cos(a0); val p0y = cy + r * Math.sin(a0)
                val p1x = cx + r * Math.cos(a1); val p1y = cy + r * Math.sin(a1)
                if (i == 0) gear.moveTo(p0x, p0y) else gear.lineTo(p0x, p0y)
                gear.lineTo(p1x, p1y)
            }
            gear.closePath()
            gear.append(Ellipse2D.Double(cx - outer * 0.32, cy - outer * 0.32, outer * 0.64, outer * 0.64), false)
            g2.fill(gear)
        } finally { g2.dispose() }
    }
}
