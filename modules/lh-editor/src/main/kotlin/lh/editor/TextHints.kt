package lh.editor

import java.awt.Font
import java.awt.FontMetrics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.font.FontRenderContext
import java.awt.image.BufferedImage
import java.util.Collections
import java.util.WeakHashMap
import javax.swing.JComponent
import javax.swing.SwingUtilities

/**
 * Text rendering shared by every custom-painted monospace text (the editor, graphs, popups).
 *
 * Quality: the platform's own hints (`awt.font.desktophints`: grayscale or LCD, contrast, per the desktop settings) are applied; when the
 * toolkit has none (xvfb, some Wayland sessions) plain grayscale antialiasing is used, never LCD. Changes of the desktop property are
 * followed and repaint every watching component.
 *
 * Grid: fractional metrics are always on, so a glyph advance is the font's real design advance (7.8 px for a 0.6 em face at 13 px) instead
 * of a whole pixel, and the editor places column `c` at `round(c * cellWidth)`. Painting, caret, selection, hit-testing and wrapping all go
 * through [columnX] / [columnAt], which are exact inverses.
 */
object TextHints {
    const val DESKTOP_HINTS = "awt.font.desktophints"

    @Volatile private var hints: Map<*, *>? = readDesktopHints()
    private val watchers: MutableSet<JComponent> = Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))
    private var listening = false

    /** Context for measuring: antialiased, fractional metrics, identity transform. */
    val measuringContext: FontRenderContext =
        FontRenderContext(null, RenderingHints.VALUE_TEXT_ANTIALIAS_ON, RenderingHints.VALUE_FRACTIONALMETRICS_ON)

    private val scratch: Graphics2D by lazy {
        BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics().also {
            it.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
            it.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
        }
    }

    private fun readDesktopHints(): Map<*, *>? = try {
        Toolkit.getDefaultToolkit().getDesktopProperty(DESKTOP_HINTS) as? Map<*, *>
    } catch (_: Throwable) {
        null
    }

    /** The desktop hints as last seen, or null when the platform gives none. */
    fun desktopHints(): Map<*, *>? = hints

    /** Sets the text hints on [g2] (platform hints or grayscale antialiasing, plus fractional metrics). */
    fun apply(g2: Graphics2D) {
        val h = hints
        if (h != null) {
            for ((k, v) in h) if (k is RenderingHints.Key && v != null) g2.setRenderingHint(k, v)
        } else {
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
        }
        g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON)
    }

    /** Repaints [c] whenever the desktop text settings change. Held weakly. */
    fun watch(c: JComponent) {
        watchers += c
        synchronized(this) {
            if (listening) return
            listening = true
        }
        try {
            Toolkit.getDefaultToolkit().addPropertyChangeListener(DESKTOP_HINTS) {
                hints = readDesktopHints()
                SwingUtilities.invokeLater { synchronized(watchers) { watchers.toList() }.forEach { it.repaint() } }
            }
        } catch (_: Throwable) {
        }
    }

    @Synchronized fun metricsFor(font: Font): FontMetrics = scratch.getFontMetrics(font)

    /** One column's width in (fractional) pixels for the monospaced [font]. */
    fun cellWidth(font: Font): Double {
        val n = 32
        val w = font.getStringBounds("M".repeat(n), measuringContext).width / n
        return if (w >= 1.0) w else 1.0
    }

    /** x of the left edge of [column] for a cell of [cell] pixels. */
    fun columnX(column: Int, cell: Double): Int = Math.round(column * cell).toInt()

    /** The column that contains pixel [x]: the largest c with [columnX]\(c) <= x. */
    fun columnAt(x: Int, cell: Double): Int {
        if (x <= 0) return 0
        var c = (x / cell).toInt()
        while (columnX(c + 1, cell) <= x) c++
        while (c > 0 && columnX(c, cell) > x) c--
        return c
    }
}
