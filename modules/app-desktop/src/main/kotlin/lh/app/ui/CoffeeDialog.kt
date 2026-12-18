package lh.app.ui

import lh.app.vm.AwtBrowserLauncher
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.Frame
import java.awt.RenderingHints
import java.awt.event.KeyEvent
import java.awt.image.BaseMultiResolutionImage
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import javax.swing.BorderFactory
import javax.swing.ImageIcon
import javax.swing.JButton
import javax.swing.SwingUtilities
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.KeyStroke

/** The donation QR code (a bundled resource, nothing is fetched) and the page it leads to. */
object Donate {
    /** The donation page, shown under the QR code as a link that opens it in the browser. */
    const val DONATE_URL = "https://buymeacoffee.com/alfu32"

    /** Opens a page in the browser; true when it was handed over. Replaced in tests, which must never start a browser. */
    @Volatile var opener: (String) -> Boolean = { AwtBrowserLauncher.open(it) }

    const val QR_RESOURCE = "/lh/app/coffee/donate-qr.png"
    const val QR_SIZE = 900

    /** The bundled 900 x 900 image, or null when it is missing. */
    fun qr(): BufferedImage? = Donate::class.java.getResourceAsStream(QR_RESOURCE)?.use { ImageIO.read(it) }

    /** [src] scaled to [size] pixels: halved while more than twice too big, then one bicubic step, so the QR modules stay crisp. */
    fun scaled(src: BufferedImage, size: Int): BufferedImage {
        var cur = src
        while (cur.width >= size * 2) cur = step(cur, cur.width / 2)
        return if (cur.width == size) cur else step(cur, size)
    }

    private fun step(src: BufferedImage, size: Int): BufferedImage {
        val out = BufferedImage(size, size, BufferedImage.TYPE_INT_RGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(src, 0, 0, size, size, null); g.dispose()
        return out
    }

    /** A multi-resolution image of [size] logical pixels (variants at 1x, 1.5x and 2x) so it is sharp on HiDPI screens. */
    fun multiResolution(src: BufferedImage, size: Int): BaseMultiResolutionImage =
        BaseMultiResolutionImage(scaled(src, size), scaled(src, size * 3 / 2), scaled(src, size * 2))
}

/** The "Buy me a coffee" window: the QR code to scan with a phone. One window at a time; asking again brings it to the front. */
object CoffeeDialog {
    const val SHOWN_SIZE = 340
    private var open: JDialog? = null

    fun show(owner: Frame?): JDialog {
        open?.takeIf { it.isDisplayable }?.let { it.isVisible = true; it.toFront(); it.requestFocus(); return it }
        val dlg = JDialog(owner, "Buy me a coffee", false)
        dlg.name = "coffee.dialog"
        val content = JPanel(BorderLayout(0, 10)).apply { border = BorderFactory.createEmptyBorder(14, 16, 12, 16) }
        val qr = Donate.qr()
        val qrView: JComponent = if (qr == null) JLabel("The QR code is not available.") else {
            // a white card around the code: a scanner needs a light margin, also in the dark theme
            JPanel(BorderLayout()).apply {
                background = Color.WHITE
                border = BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Color(0xD0D0D0)), BorderFactory.createEmptyBorder(10, 10, 10, 10))
                add(JLabel(ImageIcon(Donate.multiResolution(qr, SHOWN_SIZE))).apply {
                    name = "coffee.qr"
                    accessibleContext.accessibleName = "QR code to support Lighthouse"
                })
            }
        }
        val center = JPanel(BorderLayout(0, 10))
        center.add(JPanel(FlowLayout(FlowLayout.CENTER, 0, 0)).apply { add(qrView) }, BorderLayout.CENTER)
        val texts = JPanel(BorderLayout(0, 6))
        texts.add(JLabel("Scan with your phone to support Lighthouse. Thank you!", JLabel.CENTER).apply { name = "coffee.text" }, BorderLayout.NORTH)
        if (Donate.DONATE_URL.isNotEmpty()) {
            val note = JLabel(" ", JLabel.CENTER).apply { name = "coffee.note"; foreground = Themes.muted() }
            fun copy(): Boolean = runCatching { java.awt.Toolkit.getDefaultToolkit().systemClipboard.setContents(java.awt.datatransfer.StringSelection(Donate.DONATE_URL), null) }.isSuccess
            val link = JButton("<html><a href=''>" + Donate.DONATE_URL + "</a></html>").apply {
                name = "coffee.url"
                isBorderPainted = false; isContentAreaFilled = false; isFocusPainted = true
                margin = java.awt.Insets(0, 0, 0, 0)
                cursor = java.awt.Cursor.getPredefinedCursor(java.awt.Cursor.HAND_CURSOR)
                toolTipText = "Open " + Donate.DONATE_URL + " in the browser"
                accessibleContext.accessibleName = "Open the Buy me a coffee page"
                addActionListener {
                    // off the event thread: handing a page to the desktop can take a moment
                    Thread({
                        val ok = runCatching { Donate.opener(Donate.DONATE_URL) }.getOrDefault(false)
                        SwingUtilities.invokeLater {
                            note.text = if (ok) "Opened in the browser." else if (copy()) "No browser could be opened; the link was copied instead." else "No browser could be opened."
                        }
                    }, "lh-open-donate").apply { isDaemon = true }.start()
                }
            }
            val row = JPanel(FlowLayout(FlowLayout.CENTER, 6, 0)).apply {
                add(link)
                add(JButton("Copy link").apply { name = "coffee.copy"; addActionListener { note.text = if (copy()) "Link copied." else "The link could not be copied." } })
            }
            texts.add(row, BorderLayout.CENTER)
            texts.add(note, BorderLayout.SOUTH)
        }
        center.add(texts, BorderLayout.SOUTH)
        content.add(center, BorderLayout.CENTER)
        val close = JButton("Close").apply { name = "coffee.close"; addActionListener { dlg.dispose() } }
        content.add(JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply { add(close) }, BorderLayout.SOUTH)
        dlg.contentPane = content
        dlg.rootPane.defaultButton = close
        dlg.rootPane.registerKeyboardAction({ dlg.dispose() }, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), JComponent.WHEN_IN_FOCUSED_WINDOW)
        dlg.addWindowListener(object : java.awt.event.WindowAdapter() { override fun windowClosed(e: java.awt.event.WindowEvent) { if (open === dlg) open = null } })
        dlg.defaultCloseOperation = javax.swing.WindowConstants.DISPOSE_ON_CLOSE
        dlg.isResizable = false
        dlg.pack()
        dlg.setLocationRelativeTo(owner)
        open = dlg
        dlg.isVisible = true
        return dlg
    }
}
