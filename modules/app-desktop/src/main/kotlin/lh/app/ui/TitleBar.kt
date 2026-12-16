package lh.app.ui

import java.awt.BasicStroke
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Path2D
import java.awt.geom.RoundRectangle2D
import javax.swing.AbstractButton
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.UIManager

/**
 * The small line icons of the title bar, drawn in code on a 16 x 16 grid (one stroke width, round caps and joins) so they stay crisp at any
 * display scale and take the foreground colour of the button they sit in (dimmed while it is disabled). No image files, no icon fonts.
 */
object TitleBarIcons {
    const val SIZE = 16

    fun open(): Icon = glyph { g ->
        val p = Path2D.Double()
        p.moveTo(2.0, 12.5); p.lineTo(2.0, 3.8); p.quadTo(2.0, 3.0, 2.8, 3.0); p.lineTo(6.0, 3.0); p.lineTo(7.6, 4.8); p.lineTo(12.2, 4.8); p.quadTo(13.0, 4.8, 13.0, 5.6); p.lineTo(13.0, 7.0)
        g.draw(p)
        val f = Path2D.Double()
        f.moveTo(2.0, 12.5); f.lineTo(4.0, 7.4); f.quadTo(4.2, 7.0, 4.7, 7.0); f.lineTo(14.4, 7.0); f.quadTo(15.0, 7.0, 14.8, 7.6); f.lineTo(13.0, 12.0); f.quadTo(12.8, 12.5, 12.3, 12.5); f.closePath()
        g.draw(f)
    }

    fun importIcon(): Icon = glyph { g -> tray(g); arrow(g, down = true) }

    fun export(): Icon = glyph { g -> tray(g); arrow(g, down = false) }

    fun save(): Icon = glyph { g ->
        val body = Path2D.Double()
        body.moveTo(3.0, 2.5); body.lineTo(11.4, 2.5); body.lineTo(13.5, 4.6); body.lineTo(13.5, 12.5); body.quadTo(13.5, 13.5, 12.5, 13.5); body.lineTo(3.5, 13.5); body.quadTo(2.5, 13.5, 2.5, 12.5); body.lineTo(2.5, 3.0); body.quadTo(2.5, 2.5, 3.0, 2.5); body.closePath()
        g.draw(body)
        val top = Path2D.Double(); top.moveTo(5.0, 2.5); top.lineTo(5.0, 5.8); top.lineTo(10.5, 5.8); top.lineTo(10.5, 2.5); g.draw(top)
        val bottom = Path2D.Double(); bottom.moveTo(5.0, 13.5); bottom.lineTo(5.0, 9.5); bottom.lineTo(11.0, 9.5); bottom.lineTo(11.0, 13.5); g.draw(bottom)
    }

    fun undo(): Icon = glyph { g -> turnArrow(g, mirrored = false) }

    fun redo(): Icon = glyph { g -> turnArrow(g, mirrored = true) }

    fun settings(): Icon = glyph { g ->
        val cx = 8.0; val cy = 8.0; val outer = 6.4; val inner = 4.9; val teeth = 8
        val gear = Path2D.Double()
        for (i in 0 until teeth * 2) {
            val a0 = Math.PI * 2 * i / (teeth * 2) - Math.PI / (teeth * 4)
            val a1 = a0 + Math.PI * 2 / (teeth * 2)
            val r = if (i % 2 == 0) outer else inner
            val x0 = cx + r * Math.cos(a0); val y0 = cy + r * Math.sin(a0)
            if (i == 0) gear.moveTo(x0, y0) else gear.lineTo(x0, y0)
            gear.lineTo(cx + r * Math.cos(a1), cy + r * Math.sin(a1))
        }
        gear.closePath()
        g.draw(gear)
        g.draw(Ellipse2D.Double(cx - 2.0, cy - 2.0, 4.0, 4.0))
    }

    /** The command palette: a prompt field holding a chevron and a cursor line. */
    fun palette(): Icon = glyph { g ->
        g.draw(RoundRectangle2D.Double(1.5, 3.0, 13.0, 10.0, 3.0, 3.0))
        val chev = Path2D.Double(); chev.moveTo(4.8, 6.2); chev.lineTo(7.2, 8.0); chev.lineTo(4.8, 9.8); g.draw(chev)
        val line = Path2D.Double(); line.moveTo(8.8, 10.0); line.lineTo(11.4, 10.0); g.draw(line)
    }

    private fun tray(g: Graphics2D) {
        val p = Path2D.Double()
        p.moveTo(2.5, 9.5); p.lineTo(2.5, 12.5); p.quadTo(2.5, 13.5, 3.5, 13.5); p.lineTo(12.5, 13.5); p.quadTo(13.5, 13.5, 13.5, 12.5); p.lineTo(13.5, 9.5)
        g.draw(p)
    }

    private fun arrow(g: Graphics2D, down: Boolean) {
        val shaft = Path2D.Double(); val head = Path2D.Double()
        if (down) {
            shaft.moveTo(8.0, 2.2); shaft.lineTo(8.0, 10.2)
            head.moveTo(4.9, 7.2); head.lineTo(8.0, 10.4); head.lineTo(11.1, 7.2)
        } else {
            shaft.moveTo(8.0, 10.4); shaft.lineTo(8.0, 2.4)
            head.moveTo(4.9, 5.4); head.lineTo(8.0, 2.2); head.lineTo(11.1, 5.4)
        }
        g.draw(shaft); g.draw(head)
    }

    /** A curved arrow: the shaft leaves the head, runs right and comes back below (redo is the mirror image). */
    private fun turnArrow(g: Graphics2D, mirrored: Boolean) {
        if (mirrored) { g.translate(SIZE.toDouble(), 0.0); g.scale(-1.0, 1.0) }
        val head = Path2D.Double(); head.moveTo(5.6, 2.8); head.lineTo(2.6, 6.0); head.lineTo(5.6, 9.2)
        val tail = Path2D.Double()
        tail.moveTo(2.9, 6.0); tail.lineTo(9.0, 6.0); tail.curveTo(12.6, 6.0, 12.6, 12.6, 9.0, 12.6); tail.lineTo(5.5, 12.6)
        g.draw(head); g.draw(tail)
    }

    private fun glyph(draw: (Graphics2D) -> Unit): Icon = object : Icon {
        override fun getIconWidth() = SIZE
        override fun getIconHeight() = SIZE
        override fun paintIcon(c: Component?, g: Graphics, x: Int, y: Int) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
                g2.translate(x, y)
                g2.stroke = BasicStroke(1.35f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                g2.color = tint(c)
                draw(g2)
            } finally { g2.dispose() }
        }
    }

    private fun tint(c: Component?): Color {
        val fg = c?.foreground ?: UIManager.getColor("Label.foreground") ?: Color.DARK_GRAY
        val on = (c as? AbstractButton)?.isEnabled ?: c?.isEnabled ?: true
        return if (on) fg else Color(fg.red, fg.green, fg.blue, 90)
    }
}

/**
 * The collection name and folder in the title bar. Drawn in one piece so the path can be shortened in the middle when the bar is
 * narrow; below a minimum width nothing is drawn at all (the label is the first thing to give way).
 */
class WorkspaceLabel : javax.swing.JLabel() {
    var collectionName: String = ""
        private set
    var folderPath: String = ""
        private set
    private var shown = ""

    /** What is painted right now (for tests); empty when the label has given way. */
    val displayedText: String get() = shown

    init {
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        isOpaque = false
        isFocusable = false
    }

    fun setWorkspace(name: String, path: String) {
        collectionName = name; folderPath = path
        getAccessibleContext().accessibleName = if (path.isEmpty()) name else "Collection $name, $path"
        toolTipText = if (path.isEmpty()) "Open a collection folder" else "$path (click to open another collection)"
        revalidate(); repaint()
    }

    private fun full() = if (folderPath.isEmpty()) collectionName else "$collectionName   $folderPath"

    private var budget = Int.MAX_VALUE

    /** The most width the bar can spare for this label; it asks for no more, and for nothing when that is too little to read. */
    fun setBudget(px: Int) {
        val b = px.coerceAtLeast(0)
        if (b != budget) { budget = b; revalidate(); repaint() }
    }

    /** True while the label asks for less than its whole text. */
    fun isShortened(): Boolean = preferredSize.width < getFontMetrics(font).stringWidth(full()) + 4

    override fun getPreferredSize(): Dimension {
        val fm = getFontMetrics(font)
        val want = fm.stringWidth(full()) + 4
        val w = if (budget < MIN_VISIBLE) 0 else minOf(want, budget)
        return Dimension(w, fm.height + 2)
    }
    override fun getMaximumSize() = preferredSize
    override fun getMinimumSize() = Dimension(0, super.getPreferredSize().height.coerceAtLeast(16))

    override fun paintComponent(g: java.awt.Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            lh.editor.TextHints.apply(g2)
            g2.font = font
            val fm = g2.fontMetrics
            val avail = width - 4
            shown = fit(fm, avail)
            if (shown.isEmpty()) return
            val y = (height - fm.height) / 2 + fm.ascent
            g2.color = Themes.muted()
            if (folderPath.isEmpty() || !shown.startsWith(collectionName)) { g2.drawString(shown, 2, y); return }
            // the name in the normal text colour, the path muted
            g2.color = foreground
            g2.drawString(collectionName, 2, y)
            g2.color = Themes.muted()
            g2.drawString(shown.substring(collectionName.length).trimStart(), 2 + fm.stringWidth(collectionName) + fm.stringWidth("   "), y)
        } finally { g2.dispose() }
    }

    private fun fit(fm: java.awt.FontMetrics, avail: Int): String {
        if (avail < MIN_VISIBLE) return ""
        val whole = full()
        if (fm.stringWidth(whole) <= avail) return whole
        if (folderPath.isEmpty()) return end(fm, collectionName, avail)
        val room = avail - fm.stringWidth(collectionName) - fm.stringWidth("   ")
        if (room < fm.stringWidth("a…b")) return end(fm, collectionName, avail)
        return "$collectionName   ${middle(fm, folderPath, room)}"
    }

    companion object {
        const val MIN_VISIBLE = 48

        /** [s] shortened in the middle ("/home/me/…/project") to fit [room] pixels. */
        fun middle(fm: java.awt.FontMetrics, s: String, room: Int): String {
            if (fm.stringWidth(s) <= room) return s
            var keep = s.length
            while (keep > 2) {
                keep--
                val head = (keep + 1) / 2
                val tail = keep - head
                val t = s.substring(0, head) + "…" + s.substring(s.length - tail)
                if (fm.stringWidth(t) <= room) return t
            }
            return "…"
        }

        fun end(fm: java.awt.FontMetrics, s: String, room: Int): String {
            if (fm.stringWidth(s) <= room) return s
            var n = s.length
            while (n > 1 && fm.stringWidth(s.substring(0, n) + "…") > room) n--
            return s.substring(0, n) + "…"
        }
    }
}
