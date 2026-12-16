package lh.app.ui

import java.awt.Image
import java.awt.RenderingHints
import java.awt.Taskbar
import java.awt.Window
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import javax.swing.ImageIcon

/**
 * The application icon: a lighthouse with two beams on a night-blue tile.
 * The master is `docs/assets/lighthouse-icon.svg`; the PNGs under `lh/app/icons` are rendered from it (`:app-desktop:generateIcons`),
 * together with the black and white one-colour variants ([mono]).
 */
object AppIcon {
    /** Sizes shipped as resources; the window system picks the best match for title bars, task switchers and docks. */
    val SIZES = listOf(16, 20, 24, 32, 40, 48, 64, 128, 256, 512)

    private val cache = HashMap<Int, BufferedImage>()
    private val monoCache = HashMap<String, BufferedImage>()

    /** All shipped sizes, smallest first: pass to `Window.setIconImages`. */
    fun images(): List<Image> = SIZES.map(::image)

    /** The icon at [size] pixels: the shipped rendering when there is one, otherwise the next larger one scaled down. */
    @Synchronized fun image(size: Int): BufferedImage = cache.getOrPut(size) {
        load(size) ?: scale(load(SIZES.firstOrNull { it >= size } ?: SIZES.last()) ?: fallback(size), size)
    }

    /**
     * The one-colour glyph on a transparent background, for trays, toolbars and other chrome: white for a [dark] surface,
     * black for a light one. Renderings up to 24 px come from the simplified `-small` masters.
     */
    @Synchronized fun mono(size: Int, dark: Boolean): BufferedImage = monoCache.getOrPut("${if (dark) "white" else "black"}-$size") {
        val variant = if (dark) "white" else "black"
        loadAs("lighthouse-$variant-$size")
            ?: scale(loadAs("lighthouse-$variant-${SIZES.firstOrNull { it >= size } ?: SIZES.last()}") ?: fallback(size), size)
    }

    fun icon(size: Int): ImageIcon = ImageIcon(image(size))

    /** Title bar and task switcher icons for [window]; dialogs owned by it inherit them. */
    fun applyTo(window: Window) { window.iconImages = images() }

    /** Dock/taskbar icon where the platform has one that is set per application (macOS; some Linux desktops). */
    fun applyToTaskbar() {
        runCatching {
            if (Taskbar.isTaskbarSupported()) Taskbar.getTaskbar().takeIf { it.isSupported(Taskbar.Feature.ICON_IMAGE) }?.iconImage = image(512)
        }
    }

    private fun load(size: Int): BufferedImage? = loadAs("lighthouse-$size")

    private fun loadAs(name: String): BufferedImage? =
        AppIcon::class.java.getResourceAsStream("/lh/app/icons/$name.png")?.use { runCatching { ImageIO.read(it) }.getOrNull() }

    private fun scale(src: BufferedImage, size: Int): BufferedImage {
        if (src.width == size && src.height == size) return src
        val out = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = out.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g.drawImage(src, 0, 0, size, size, null); g.dispose()
        return out
    }

    /** Only if the resources are missing from the classpath: a plain tile, so a window never ends up with no icon. */
    private fun fallback(size: Int): BufferedImage {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = java.awt.Color(0x1f5fd0); g.fillRoundRect(0, 0, size, size, size / 5, size / 5); g.dispose()
        return img
    }
}
