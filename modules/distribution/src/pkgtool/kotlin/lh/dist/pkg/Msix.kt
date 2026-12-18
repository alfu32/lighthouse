package lh.dist.pkg

import com.github.weisj.jsvg.SVGDocument
import com.github.weisj.jsvg.parser.LoaderContext
import com.github.weisj.jsvg.parser.SVGLoader
import com.github.weisj.jsvg.parser.resources.ResourcePolicy
import com.github.weisj.jsvg.view.ViewBox
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import java.net.URI
import javax.imageio.ImageIO

/**
 * Builds the MSIX package LAYOUT (the folder `makeappx pack /d` turns into a package) on any OS: AppxManifest.xml from the
 * template, the tile/logo PNGs rendered from the SVG master (pure JVM, no external tools) and the jpackage app image under App/.
 * Only `makeappx.exe` itself needs Windows.
 */
object Msix {
    const val IDENTITY_NAME = "K3D0.lighthouse-ce"
    const val PUBLISHER = "CN=7F0CBC95-8035-4AF2-9B17-C38D58351CE5"
    const val PUBLISHER_DISPLAY_NAME = "K3D0"
    const val PACKAGE_FAMILY_NAME = "K3D0.lighthouse-ce_tfmtd4yrk952g"
    const val STORE_ID = "9PJMGHPS7DM2"
    /** Folder of the app image inside the package (lighthouse.exe and lh.exe sit directly in it). */
    const val APP_DIR = "App"

    /** An asset file: name inside Assets/, width x height, and how much of the shorter side the icon fills. */
    data class Asset(val name: String, val w: Int, val h: Int, val fill: Double)

    /** Scale and target-size variants MakeAppx and Windows pick from (names follow the resource-qualifier rules). */
    fun assets(): List<Asset> = buildList {
        for ((scale, f) in listOf(100 to 1, 200 to 2, 400 to 4)) {
            add(Asset("StoreLogo.scale-$scale.png", 50 * f, 50 * f, 1.0))
            add(Asset("Square44x44Logo.scale-$scale.png", 44 * f, 44 * f, 1.0))
            add(Asset("Square150x150Logo.scale-$scale.png", 150 * f, 150 * f, 0.8))
            add(Asset("Wide310x150Logo.scale-$scale.png", 310 * f, 150 * f, 0.8))
        }
        for (t in listOf(16, 24, 32, 48, 256)) {
            add(Asset("Square44x44Logo.targetsize-$t.png", t, t, 1.0))
            add(Asset("Square44x44Logo.targetsize-${t}_altform-unplated.png", t, t, 1.0))
        }
    }

    fun manifest(template: String, version: String, arch: String): String {
        require(arch == "x64" || arch == "arm64") { "arch must be x64 or arm64" }
        return Templates.render(template, mapOf("VERSION" to PackageVersion.msix(version), "ARCH" to arch))
    }

    private val docs = HashMap<String, SVGDocument>()
    fun renderSvg(svg: File, w: Int, h: Int, fill: Double): BufferedImage {
        val doc = docs.getOrPut(svg.absolutePath) {
            val ctx = LoaderContext.builder().externalResourcePolicy(ResourcePolicy.DENY_ALL).build()
            svg.inputStream().use { SVGLoader().load(it, URI("about:blank"), ctx) } ?: error("cannot parse ${svg.name}")
        }
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            val side = minOf(w, h) * fill
            doc.render(null, g, ViewBox(((w - side) / 2).toFloat(), ((h - side) / 2).toFloat(), side.toFloat(), side.toFloat()))
        } finally { g.dispose() }
        return img
    }

    /** Writes the layout. [assetsDir] is docs/assets (the SVG masters); the `-small` master is used up to 24 px, as elsewhere. */
    fun layout(appImage: File, out: File, version: String, arch: String, assetsDir: File, template: String) {
        require(appImage.isDirectory) { "app image folder not found: $appImage" }
        out.mkdirs()
        File(out, "AppxManifest.xml").writeText(manifest(template, version, arch))
        val assetsOut = File(out, "Assets").also { it.mkdirs() }
        val big = File(assetsDir, "lighthouse-icon.svg")
        val small = File(assetsDir, "lighthouse-icon-small.svg").takeIf { it.isFile } ?: big
        for (a in assets()) {
            val master = if (minOf(a.w, a.h) <= 24) small else big
            ImageIO.write(renderSvg(master, a.w, a.h, a.fill), "png", File(assetsOut, a.name))
        }
        val dest = File(out, APP_DIR)
        appImage.copyRecursively(dest, overwrite = true)
    }
}
