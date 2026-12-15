package lh.app.ui

import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage

/** Drawn at runtime so the jar carries no image assets: a small lighthouse beam. */
object AppIcon {
    fun image(size: Int): BufferedImage {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        val s = size.toDouble()
        g.color = Color(0x1f6feb)
        g.fillRoundRect(0, 0, size, size, (s * 0.22).toInt(), (s * 0.22).toInt())
        g.color = Color.WHITE
        g.fillPolygon(intArrayOf((s * .42).toInt(), (s * .58).toInt(), (s * .66).toInt(), (s * .34).toInt()), intArrayOf((s * .30).toInt(), (s * .30).toInt(), (s * .80).toInt(), (s * .80).toInt()), 4)
        g.color = Color(0xffd33d)
        g.fillOval((s * .40).toInt(), (s * .16).toInt(), (s * .20).toInt(), (s * .20).toInt())
        g.dispose()
        return img
    }
}
