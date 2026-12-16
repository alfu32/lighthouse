package lh.app.ui

import com.github.weisj.jsvg.view.ViewBox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import lh.content.ImageFormat
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.Point
import java.awt.RenderingHints
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.MouseWheelEvent
import java.awt.image.BufferedImage
import javax.swing.AbstractAction
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import javax.swing.UIManager

/**
 * Image viewer: decodes off the EDT (with cancel and the pixel budget of [ImageDecoder]), fits the picture to the window by default,
 * zooms with the buttons, Ctrl+wheel and Ctrl +/-/0 (while the viewer has focus), pans by dragging, and draws a checkerboard behind
 * transparency. Zoomed in past 400% the pixels are drawn nearest-neighbour.
 */
class ImageView : JPanel(BorderLayout()) {
    private val canvas = Canvas()
    private val scroll = JScrollPane(canvas).apply { name = "image-scroll"; border = null; viewport.addChangeListener { if (fit) applyFit() } }
    private val info = JLabel(" ").apply { name = "image-info"; border = javax.swing.BorderFactory.createEmptyBorder(2, 6, 2, 6) }
    private val zoomLabel = JLabel("Fit").apply { name = "image-zoom-label" }
    private val message = JLabel(" ", JLabel.CENTER).apply { name = "image-message" }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var result: ImageResult.Ok? = null
    private var fit = true
    private var scale = 1.0
    private var cachedScaled: BufferedImage? = null
    private var cachedScale = 0.0
    private var source: ByteSource? = null
    private var ownsSource = false
    private val fallbackBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2))

    /** Asked to switch to the hex viewer / save the body from a failure message; wired by [BodyViewer]. */
    var onShowHex: () -> Unit = {}
    var onSave: () -> Unit = {}
    var clipboardSetter: (Transferable) -> Unit = { Toolkit.getDefaultToolkit().systemClipboard.setContents(it, null) }

    /** The zoom factor in effect (1.0 = actual pixels of the decoded picture). */
    val zoom: Double get() = scale
    val isFit: Boolean get() = fit
    val infoText: String get() = info.text
    val messageText: String get() = message.text
    val decoded: ImageResult.Ok? get() = result

    private val cards = JPanel(java.awt.CardLayout())

    init {
        name = "image-view"
        canvas.name = "image-canvas"
        val bar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            add(JButton("−").apply { name = "image-zoom-out"; toolTipText = "Zoom out (Ctrl+-)"; addActionListener { zoomBy(1 / 1.25) } })
            add(zoomLabel)
            add(JButton("+").apply { name = "image-zoom-in"; toolTipText = "Zoom in (Ctrl+=)"; addActionListener { zoomBy(1.25) } })
            add(JButton("100%").apply { name = "image-zoom-100"; toolTipText = "Actual pixels (Ctrl+0)"; addActionListener { setZoom(1.0) } })
            add(JButton("Fit").apply { name = "image-zoom-fit"; toolTipText = "Fit to window"; addActionListener { fitToWindow() } })
            add(JButton("Copy image").apply { name = "image-copy"; addActionListener { copyImage() } })
            add(JButton("Save…").apply { name = "image-save"; addActionListener { onSave() } })
        }
        add(bar, BorderLayout.NORTH)
        cards.add(scroll, "image")
        cards.add(JPanel(BorderLayout()).apply {
            add(message, BorderLayout.CENTER)
            add(fallbackBar.apply {
                add(JButton("Show hex").apply { name = "image-fallback-hex"; addActionListener { onShowHex() } })
                add(JButton("Save…").apply { addActionListener { onSave() } })
            }, BorderLayout.SOUTH)
        }, "message")
        add(cards, BorderLayout.CENTER)
        add(info, BorderLayout.SOUTH)
        installInput()
    }

    // ---- content ----------------------------------------------------------------------------

    /** Decodes [src] in the background and shows it; [owned] sources are closed by [release]. */
    fun show(src: ByteSource, declared: ImageFormat?, owned: Boolean = false) {
        release()
        source = src; ownsSource = owned
        fit = true; result = null; cachedScaled = null
        info.text = "Decoding…"; zoomLabel.text = "Fit"
        (cards.layout as java.awt.CardLayout).show(cards, "image")
        canvas.revalidate(); canvas.repaint()
        job = scope.launch {
            val r = ImageDecoder.decode(src, declared, cancelled = { !isActive })
            SwingUtilities.invokeLater { if (source === src) present(r) }
        }
    }

    fun show(bytes: ByteArray, declared: ImageFormat? = null) = show(ArrayByteSource(bytes), declared, owned = true)

    private fun present(r: ImageResult) {
        when (r) {
            is ImageResult.Ok -> {
                result = r
                info.text = r.infoLine
                (cards.layout as java.awt.CardLayout).show(cards, "image")
                fit = true
                applyFit()
                canvas.revalidate(); canvas.repaint()
            }
            is ImageResult.Unsupported -> fail(r.message)
            is ImageResult.Refused -> fail(r.message)
            is ImageResult.Failed -> fail(r.message)
            ImageResult.Cancelled -> {}
        }
    }

    private fun fail(msg: String) {
        result = null
        message.text = "<html><div style='width:420px;text-align:center'>${msg.replace("&", "&amp;").replace("<", "&lt;")}</div></html>"
        info.text = msg
        (cards.layout as java.awt.CardLayout).show(cards, "message")
    }

    /** Cancels a running decode and drops the picture; closes the source when owned (so a spilled file can be deleted). */
    fun release() {
        job?.cancel(); job = null
        if (ownsSource) source?.close()
        source = null; ownsSource = false; result = null; cachedScaled = null
    }

    // ---- zoom -------------------------------------------------------------------------------

    private fun maxScale(): Double { val r = result ?: return 32.0; return minOf(32.0, 30000.0 / maxOf(r.width, r.height)) }

    private fun applyFit() {
        val r = result ?: return
        val vp = scroll.viewport.extentSize
        if (vp.width <= 0 || vp.height <= 0) return
        val s = minOf(1.0, vp.width.toDouble() / (r.width), vp.height.toDouble() / r.height).coerceAtLeast(0.01)
        if (Math.abs(s - scale) > 1e-9) { scale = s; cachedScaled = null; canvas.revalidate(); canvas.repaint() }
        zoomLabel.text = "Fit (${percent()})"
    }

    private fun percent() = "${Math.round(scale * 100)}%"

    fun fitToWindow() { fit = true; applyFit(); canvas.revalidate(); canvas.repaint() }

    fun setZoom(s: Double, around: Point? = null) {
        if (result == null) return
        fit = false
        val old = scale
        scale = s.coerceIn(0.02, maxScale()); cachedScaled = null
        zoomLabel.text = percent()
        // keep the point under the pointer (or the view centre) where it was
        val vp = scroll.viewport
        val anchor = around ?: Point(vp.viewPosition.x + vp.width / 2, vp.viewPosition.y + vp.height / 2)
        val k = scale / old
        canvas.revalidate()
        SwingUtilities.invokeLater {
            val px = anchor.x * k - (anchor.x - vp.viewPosition.x); val py = anchor.y * k - (anchor.y - vp.viewPosition.y)
            vp.viewPosition = Point(px.toInt().coerceAtLeast(0), py.toInt().coerceAtLeast(0))
        }
        canvas.repaint()
    }

    fun zoomBy(f: Double) = setZoom(scale * f)

    private fun installInput() {
        fun key(code: Int, mods: Int, a: () -> Unit) {
            val id = "img-$code-$mods"
            inputMap(this).put(KeyStroke.getKeyStroke(code, mods), id)
            actionMap.put(id, object : AbstractAction() { override fun actionPerformed(e: ActionEvent?) = a() })
        }
        val ctrl = runCatching { Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx }.getOrDefault(java.awt.event.InputEvent.CTRL_DOWN_MASK)
        key(KeyEvent.VK_EQUALS, ctrl) { zoomBy(1.25) }; key(KeyEvent.VK_PLUS, ctrl) { zoomBy(1.25) }; key(KeyEvent.VK_ADD, ctrl) { zoomBy(1.25) }
        key(KeyEvent.VK_EQUALS, ctrl or InputEvent.SHIFT_DOWN_MASK) { zoomBy(1.25) }
        key(KeyEvent.VK_MINUS, ctrl) { zoomBy(1 / 1.25) }; key(KeyEvent.VK_SUBTRACT, ctrl) { zoomBy(1 / 1.25) }
        key(KeyEvent.VK_0, ctrl) { setZoom(1.0) }; key(KeyEvent.VK_NUMPAD0, ctrl) { setZoom(1.0) }
        canvas.isFocusable = true
        val m = object : MouseAdapter() {
            var last: Point? = null
            override fun mousePressed(e: MouseEvent) { canvas.requestFocusInWindow(); if (SwingUtilities.isLeftMouseButton(e)) { last = SwingUtilities.convertPoint(canvas, e.point, scroll.parent ?: scroll); canvas.cursor = Cursor.getPredefinedCursor(Cursor.MOVE_CURSOR) } }
            override fun mouseDragged(e: MouseEvent) {
                val l = last ?: return
                val now = SwingUtilities.convertPoint(canvas, e.point, scroll.parent ?: scroll)
                val vp = scroll.viewport
                val p = vp.viewPosition
                val max = Point(maxOf(0, canvas.width - vp.width), maxOf(0, canvas.height - vp.height))
                vp.viewPosition = Point((p.x - (now.x - l.x)).coerceIn(0, max.x), (p.y - (now.y - l.y)).coerceIn(0, max.y))
                last = SwingUtilities.convertPoint(canvas, e.point, scroll.parent ?: scroll)
            }
            override fun mouseReleased(e: MouseEvent) { last = null; canvas.cursor = Cursor.getDefaultCursor() }
            override fun mouseWheelMoved(e: MouseWheelEvent) {
                if (e.isControlDown || e.isMetaDown) setZoom(scale * Math.pow(1.15, -e.preciseWheelRotation), e.point)
                else scroll.dispatchEvent(SwingUtilities.convertMouseEvent(canvas, e, scroll))
            }
        }
        canvas.addMouseListener(m); canvas.addMouseMotionListener(m); canvas.addMouseWheelListener(m)
    }

    private fun inputMap(c: JComponent) = c.getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)

    // ---- clipboard --------------------------------------------------------------------------

    /** The picture as an AWT image (rasterised for an SVG), or null when nothing is shown. */
    fun currentImage(): BufferedImage? {
        val r = result ?: return null
        r.image?.let { return it }
        val svg = r.svg ?: return null
        val img = BufferedImage(r.width, r.height, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try { g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON); svg.render(canvas, g, ViewBox(0f, 0f, r.width.toFloat(), r.height.toFloat())) } finally { g.dispose() }
        return img
    }

    fun copyImage() {
        val img = currentImage() ?: return
        runCatching {
            clipboardSetter(object : Transferable {
                override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
                override fun isDataFlavorSupported(f: DataFlavor) = f == DataFlavor.imageFlavor
                override fun getTransferData(f: DataFlavor): Any = if (f == DataFlavor.imageFlavor) img else throw UnsupportedFlavorException(f)
            })
        }
    }

    // ---- painting ---------------------------------------------------------------------------

    private inner class Canvas : JComponent() {
        override fun getPreferredSize(): Dimension {
            val r = result ?: return Dimension(1, 1)
            return Dimension(Math.round(r.width * scale).toInt().coerceAtLeast(1), Math.round(r.height * scale).toInt().coerceAtLeast(1))
        }

        override fun paintComponent(g: Graphics) {
            val r = result
            val g2 = g.create() as Graphics2D
            try {
                val bg = UIManager.getColor("Panel.background") ?: Color.GRAY
                g2.color = bg; g2.fillRect(0, 0, width, height)
                if (r == null) return
                val w = Math.round(r.width * scale).toInt().coerceAtLeast(1); val h = Math.round(r.height * scale).toInt().coerceAtLeast(1)
                val x = maxOf(0, (width - w) / 2); val y = maxOf(0, (height - h) / 2)
                val clip = g2.clipBounds ?: java.awt.Rectangle(0, 0, width, height)
                val vis = clip.intersection(java.awt.Rectangle(x, y, w, h))
                if (vis.isEmpty) return
                // checkerboard behind the picture, only where it is visible
                val dark = Themes.dark
                val c1 = if (dark) Color(0x3a3a3a) else Color(0xffffff); val c2 = if (dark) Color(0x2b2b2b) else Color(0xe6e6e6)
                val sq = 8
                val x0 = (vis.x - x) / sq * sq; val y0 = (vis.y - y) / sq * sq
                var yy = y0
                while (yy < vis.y - y + vis.height) {
                    var xx = x0
                    while (xx < vis.x - x + vis.width) {
                        g2.color = if (((xx / sq) + (yy / sq)) % 2 == 0) c1 else c2
                        g2.fillRect(x + xx, y + yy, sq, sq)
                        xx += sq
                    }
                    yy += sq
                }
                g2.clip = vis
                val img = r.image
                if (img != null) {
                    // pictures that were decoded subsampled still report their real size: scale to the logical box
                    val drawW = w; val drawH = h
                    when {
                        scale >= 4.0 -> g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR)
                        else -> g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                    }
                    val toDraw = if (drawW < img.width / 2 && drawH < img.height / 2) scaledDown(img, drawW, drawH) else img
                    g2.drawImage(toDraw, x, y, drawW, drawH, null)
                } else r.svg?.let { svg ->
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                    svg.render(this, g2, ViewBox(x.toFloat(), y.toFloat(), w.toFloat(), h.toFloat()))
                }
            } finally { g2.dispose() }
        }

        /** Halves repeatedly (box filtering through bilinear) so a big picture shown small is not aliased; cached per zoom. */
        private fun scaledDown(img: BufferedImage, w: Int, h: Int): BufferedImage {
            cachedScaled?.let { if (cachedScale == scale) return it }
            var cur = img
            while (cur.width / 2 >= w * 1 && cur.height / 2 >= h * 1 && cur.width > 1 && cur.height > 1) {
                val next = BufferedImage(maxOf(1, cur.width / 2), maxOf(1, cur.height / 2), BufferedImage.TYPE_INT_ARGB)
                val gg = next.createGraphics()
                gg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                gg.drawImage(cur, 0, 0, next.width, next.height, null); gg.dispose()
                cur = next
            }
            cachedScaled = cur; cachedScale = scale
            return cur
        }
    }
}
