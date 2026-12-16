package lh.icons

import com.github.weisj.jsvg.SVGDocument
import com.github.weisj.jsvg.view.ViewBox
import com.github.weisj.jsvg.parser.LoaderContext
import com.github.weisj.jsvg.parser.SVGLoader
import com.github.weisj.jsvg.parser.resources.ResourcePolicy
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO

/**
 * Build-time icon pipeline, pure JVM (JSVG + Java2D): SVG masters in `docs/assets` -> PNGs, multi-size `.ico` and `.icns`.
 * Run through `:app-desktop:renderIcons`; the tests use the same code to check what is committed.
 */
object IconTools {
    /** A design: [name] is the file part (`lighthouse-<name>.ico`, `png/<name>/`), [master] the SVG stem in docs/assets. */
    data class Variant(val name: String, val master: String, val committedPng: Boolean)

    val VARIANTS = listOf(
        Variant("colour", "lighthouse-icon", true),
        Variant("black", "lighthouse-icon-black", true),
        Variant("white", "lighthouse-icon-white", true),
        Variant("mono-tile", "lighthouse-icon-mono-tile", false),
        Variant("mono-tile-light", "lighthouse-icon-mono-tile-light", false),
    )
    val PNG_SIZES = listOf(16, 20, 24, 32, 40, 48, 64, 128, 256, 512, 1024)
    val ICO_SIZES = listOf(16, 20, 24, 32, 40, 48, 64, 128, 256)
    /** Up to this size the `-small` master (no stripes, bolder beams) is rendered when there is one. */
    const val SMALL_MAX = 24

    fun masterFile(assets: File, v: Variant, size: Int): File {
        val small = File(assets, v.master + "-small.svg")
        return if (size <= SMALL_MAX && small.isFile) small else File(assets, v.master + ".svg")
    }

    private val docCache = HashMap<String, SVGDocument>()
    private fun load(file: File): SVGDocument = synchronized(docCache) {
        docCache.getOrPut(file.absolutePath + file.lastModified() + file.length()) {
            val ctx = LoaderContext.builder().externalResourcePolicy(ResourcePolicy.DENY_ALL).build()
            file.inputStream().use { SVGLoader().load(it, URI("about:blank"), ctx) } ?: error("cannot parse ${file.name}")
        }
    }

    /** Renders [svg] at [size] x [size] with fixed hints, on a transparent background. `currentColor` is black. */
    fun render(svg: File, size: Int): BufferedImage {
        val img = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
            g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            g.color = Color.BLACK
            load(svg).render(null, g, ViewBox(0f, 0f, size.toFloat(), size.toFloat()))
        } finally { g.dispose() }
        return img
    }

    fun png(img: BufferedImage): ByteArray = ByteArrayOutputStream().also { check(ImageIO.write(img, "png", it)) }.toByteArray()

    // ---- ICO -------------------------------------------------------------------------------------------------------

    /** One picture of an icon file. [png] true = stored PNG-compressed (256 px), false = 32-bit BGRA DIB with an all-opaque AND mask. */
    class IcoEntry(val width: Int, val height: Int, val bitCount: Int, val png: Boolean, val image: BufferedImage)

    /** Entries are stored as BMP below 256 px (understood by everything, including old shell code) and PNG at 256 px. */
    fun writeIco(images: List<BufferedImage>): ByteArray {
        val blobs = images.map { img ->
            require(img.width == img.height && img.width in 1..256) { "ICO pictures are square and at most 256 px" }
            if (img.width == 256) png(img) else dib(img)
        }
        val out = ByteBuffer.allocate(6 + 16 * images.size + blobs.sumOf { it.size }).order(ByteOrder.LITTLE_ENDIAN)
        out.putShort(0).putShort(1).putShort(images.size.toShort())
        var offset = 6 + 16 * images.size
        images.forEachIndexed { i, img ->
            val w = if (img.width == 256) 0 else img.width
            out.put(w.toByte()).put(w.toByte()).put(0).put(0).putShort(1).putShort(32).putInt(blobs[i].size).putInt(offset)
            offset += blobs[i].size
        }
        blobs.forEach { out.put(it) }
        return out.array()
    }

    private fun dib(img: BufferedImage): ByteArray {
        val w = img.width; val h = img.height
        val maskStride = ((w + 31) / 32) * 4
        val out = ByteBuffer.allocate(40 + w * h * 4 + maskStride * h).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(40).putInt(w).putInt(h * 2).putShort(1).putShort(32).putInt(0).putInt(w * h * 4 + maskStride * h).putInt(0).putInt(0).putInt(0).putInt(0)
        for (y in h - 1 downTo 0) for (x in 0 until w) out.putInt(img.getRGB(x, y))   // ARGB as little endian = B, G, R, A
        return out.array()   // the AND mask stays zero: alpha decides
    }

    fun readIco(bytes: ByteArray): List<IcoEntry> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(b.getShort(0).toInt() == 0 && b.getShort(2).toInt() == 1) { "not an ICO file" }
        return (0 until (b.getShort(4).toInt() and 0xffff)).map { i ->
            val o = 6 + i * 16
            val w = (b.get(o).toInt() and 0xff).let { if (it == 0) 256 else it }
            val h = (b.get(o + 1).toInt() and 0xff).let { if (it == 0) 256 else it }
            val bits = b.getShort(o + 6).toInt()
            val size = b.getInt(o + 8); val off = b.getInt(o + 12)
            require(off >= 6 + 16 * (b.getShort(4).toInt() and 0xffff) && off + size <= bytes.size) { "entry $i is outside the file" }
            val data = bytes.copyOfRange(off, off + size)
            if (data.size > 8 && data[1].toInt() == 'P'.code) IcoEntry(w, h, bits, true, ImageIO.read(ByteArrayInputStream(data)))
            else {
                val d = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
                val hdr = d.getInt(0); val dw = d.getInt(4); val dh = d.getInt(8) / 2; val bpp = d.getShort(14).toInt()
                require(hdr == 40 && bpp == 32 && d.getInt(16) == 0 && dw == w && dh == h) { "unsupported DIB in entry $i" }
                val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
                for (y in 0 until h) for (x in 0 until w) img.setRGB(x, h - 1 - y, d.getInt(hdr + (y * w + x) * 4))
                IcoEntry(w, h, bits, false, img)
            }
        }
    }

    // ---- ICNS ------------------------------------------------------------------------------------------------------

    /** Type code -> pixel size of the PNG stored under it (the `@2x` types repeat a size). */
    val ICNS_TYPES = listOf("icp4" to 16, "icp5" to 32, "icp6" to 64, "ic07" to 128, "ic08" to 256, "ic09" to 512, "ic10" to 1024,
        "ic11" to 32, "ic12" to 64, "ic13" to 256, "ic14" to 512)

    fun writeIcns(pngBySize: Map<Int, ByteArray>): ByteArray {
        val body = ByteArrayOutputStream()
        for ((type, size) in ICNS_TYPES) {
            val data = pngBySize[size] ?: error("missing $size px for $type")
            body.write(type.toByteArray(Charsets.US_ASCII)); body.write(ByteBuffer.allocate(4).putInt(8 + data.size).array()); body.write(data)
        }
        val all = ByteArrayOutputStream()
        all.write("icns".toByteArray(Charsets.US_ASCII)); all.write(ByteBuffer.allocate(4).putInt(8 + body.size()).array()); all.write(body.toByteArray())
        return all.toByteArray()
    }

    /** (type, pixel size, PNG bytes) of every entry; fails on a bad container. */
    fun readIcns(bytes: ByteArray): List<Triple<String, Int, ByteArray>> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        require(String(bytes, 0, 4, Charsets.US_ASCII) == "icns" && b.getInt(4) == bytes.size) { "bad icns header" }
        val out = ArrayList<Triple<String, Int, ByteArray>>()
        var p = 8
        while (p < bytes.size) {
            val type = String(bytes, p, 4, Charsets.US_ASCII); val len = b.getInt(p + 4)
            require(len >= 8 && p + len <= bytes.size) { "bad icns entry $type" }
            val data = bytes.copyOfRange(p + 8, p + len)
            val img = ImageIO.read(ByteArrayInputStream(data)) ?: error("entry $type is not a PNG")
            out += Triple(type, img.width, data); p += len
        }
        return out
    }

    // ---- everything ------------------------------------------------------------------------------------------------

    /** Writes `png/<variant>/<size>.png`, `ico/lighthouse[-variant].ico`, `icns/lighthouse[-variant].icns` under [out]. */
    fun generate(assets: File, out: File) {
        for (v in VARIANTS) {
            val rendered = (PNG_SIZES).associateWith { render(masterFile(assets, v, it), it) }
            val pngs = rendered.mapValues { png(it.value) }
            val stem = if (v.name == "colour") "lighthouse" else "lighthouse-${v.name}"
            pngs.forEach { (s, data) -> File(out, "png/${v.name}/$s.png").also { it.parentFile.mkdirs() }.writeBytes(data) }
            File(out, "ico/$stem.ico").also { it.parentFile.mkdirs() }.writeBytes(writeIco(ICO_SIZES.map { rendered.getValue(it) }))
            File(out, "icns/$stem.icns").also { it.parentFile.mkdirs() }.writeBytes(writeIcns(pngs))
        }
    }

    /** Largest per-channel difference between two images of equal size. */
    fun maxDiff(a: BufferedImage, b: BufferedImage): Int {
        require(a.width == b.width && a.height == b.height) { "sizes differ: ${a.width}x${a.height} vs ${b.width}x${b.height}" }
        var m = 0
        for (y in 0 until a.height) for (x in 0 until a.width) {
            val p = a.getRGB(x, y); val q = b.getRGB(x, y)
            // fully transparent pixels have no colour
            if (p ushr 24 == 0 && q ushr 24 == 0) continue
            for (s in intArrayOf(24, 16, 8, 0)) m = maxOf(m, Math.abs(((p ushr s) and 0xff) - ((q ushr s) and 0xff)))
        }
        return m
    }

    /** Variants x sizes on a white and a dark background, for looking at the result. */
    fun contactSheet(assets: File, out: File, sizes: List<Int> = listOf(16, 32, 64, 256)) {
        val pad = 12; val cell = 256 + pad
        val rows = VARIANTS.size
        val perBg = sizes.sumOf { it + pad } + pad
        val sheet = BufferedImage(perBg * 2, rows * cell + pad, BufferedImage.TYPE_INT_RGB)
        val g = sheet.createGraphics()
        g.color = Color.WHITE; g.fillRect(0, 0, perBg, sheet.height)
        g.color = Color(0x22, 0x24, 0x28); g.fillRect(perBg, 0, perBg, sheet.height)
        VARIANTS.forEachIndexed { r, v ->
            for (bg in 0..1) {
                var x = bg * perBg + pad
                for (s in sizes) { g.drawImage(render(masterFile(assets, v, s), s), x, pad + r * cell, null); x += s + pad }
            }
        }
        g.dispose(); out.parentFile?.mkdirs(); ImageIO.write(sheet, "png", out)
    }
}

/** `renderIcons <assetsDir> <outDir>` or `sheet <assetsDir> <png>`. */
fun main(args: Array<String>) {
    System.setProperty("java.awt.headless", "true")
    when (args.getOrNull(0)) {
        "sheet" -> IconTools.contactSheet(File(args[1]), File(args[2]))
        else -> IconTools.generate(File(args[0]), File(args[1]))
    }
}
