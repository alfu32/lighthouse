package lh.app.ui

import com.github.weisj.jsvg.SVGDocument
import com.github.weisj.jsvg.parser.LoaderContext
import com.github.weisj.jsvg.parser.SVGLoader
import com.github.weisj.jsvg.parser.resources.ResourcePolicy
import lh.content.ImageFormat
import lh.content.BodySniffer
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.net.URI
import javax.imageio.IIOException
import javax.imageio.ImageIO
import javax.imageio.ImageReadParam
import javax.imageio.ImageReader
import javax.imageio.event.IIOReadProgressListener
import javax.imageio.stream.ImageInputStream
import javax.imageio.stream.ImageInputStreamImpl

/** What an attempt to decode a body as an image produced. */
sealed interface ImageResult {
    /** A raster ([image], possibly [step]-times subsampled) or a vector ([svg]) picture. [width]/[height] are the picture's real size. */
    class Ok(
        val image: BufferedImage?, val svg: SVGDocument?, val format: String, val width: Int, val height: Int,
        val depth: String?, val sizeBytes: Long, val step: Int = 1, val note: String? = null,
    ) : ImageResult {
        val infoLine: String get() = buildList {
            add(format); add("$width × $height"); depth?.let { add(it) }; add(ResponseSize.of(sizeBytes))
            if (step > 1) add("shown at 1/$step size"); note?.let { add(it) }
        }.joinToString("  ·  ")
    }
    /** No built-in decoder for this format (WebP, AVIF, HEIC). */
    class Unsupported(val message: String) : ImageResult
    /** Refused on purpose (pixel budget, entity declarations in an SVG). */
    class Refused(val message: String) : ImageResult
    /** Truncated, corrupt, or a colour model the JDK cannot read. */
    class Failed(val message: String) : ImageResult
    object Cancelled : ImageResult
}

/**
 * Decodes bodies into pictures with the safety limits of a viewer that opens whatever a server sends: dimensions are read from the header
 * first and anything above [MAX_PIXELS] is refused, large pictures are decoded subsampled, nothing is fetched (SVG external resources are
 * denied), and any failure becomes a message instead of an exception.
 */
object ImageDecoder {
    /** Above this many pixels a picture is refused (a decompression bomb needs a multiplier far beyond this). */
    const val MAX_PIXELS = 100_000_000L
    /** Pictures with more pixels than this are decoded subsampled. */
    const val DISPLAY_PIXELS = 16_000_000L
    /** SVG documents larger than this are not parsed. */
    const val MAX_SVG_BYTES = 8L * 1024 * 1024

    fun decode(src: ByteSource, declared: ImageFormat?, maxPixels: Long = MAX_PIXELS, cancelled: () -> Boolean = { false }): ImageResult {
        return try {
            val head = src.readRange(0, 64)
            val format = BodySniffer.imageByMagic(head, head.size) ?: declared
            when (format) {
                ImageFormat.WEBP, ImageFormat.AVIF, ImageFormat.HEIC -> ImageResult.Unsupported("No built-in decoder for ${format.label}. Use the Hex viewer or Save the body to open it elsewhere.")
                ImageFormat.SVG -> decodeSvg(src)
                ImageFormat.ICO -> decodeIco(src, maxPixels, cancelled)
                else -> decodeRaster(src, format, maxPixels, cancelled)
            }
        } catch (t: Throwable) {
            if (cancelled()) ImageResult.Cancelled
            else ImageResult.Failed("Could not decode the image: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun decodeRaster(src: ByteSource, format: ImageFormat?, maxPixels: Long, cancelled: () -> Boolean): ImageResult {
        ByteSourceImageStream(src).use { stream ->
            var readers = ImageIO.getImageReaders(stream).asSequence().toList()
            if (readers.isEmpty() && format != null) readers = ImageIO.getImageReadersByFormatName(format.name.lowercase()).asSequence().toList()
            val reader = readers.firstOrNull() ?: return ImageResult.Failed("Not a picture the JDK can read (${format?.label ?: "unknown signature"}). Use the Hex viewer or Save the body.")
            try {
                stream.seek(0)
                reader.setInput(stream, true, true)
                val w = reader.getWidth(0); val h = reader.getHeight(0)
                if (w <= 0 || h <= 0) return ImageResult.Failed("The image header reports no size.")
                val pixels = w.toLong() * h
                if (pixels > maxPixels) return ImageResult.Refused("Refusing to decode a $w × $h image (${pixels / 1_000_000} megapixels, limit ${maxPixels / 1_000_000}): it may be a decompression bomb. Use the Hex viewer or Save the body.")
                val step = if (pixels > DISPLAY_PIXELS) Math.ceil(Math.sqrt(pixels.toDouble() / DISPLAY_PIXELS)).toInt() else 1
                val param = reader.defaultReadParam.apply { if (step > 1) setSourceSubsampling(step, step, 0, 0) }
                reader.addIIOReadProgressListener(object : IIOReadProgressListener {
                    override fun sequenceStarted(source: ImageReader?, minIndex: Int) {}
                    override fun sequenceComplete(source: ImageReader?) {}
                    override fun imageStarted(source: ImageReader?, imageIndex: Int) {}
                    override fun imageProgress(source: ImageReader, percentageDone: Float) { if (cancelled()) source.abort() }
                    override fun imageComplete(source: ImageReader?) {}
                    override fun thumbnailStarted(source: ImageReader?, imageIndex: Int, thumbnailIndex: Int) {}
                    override fun thumbnailProgress(source: ImageReader?, percentageDone: Float) {}
                    override fun thumbnailComplete(source: ImageReader?) {}
                    override fun readAborted(source: ImageReader?) {}
                })
                val img = reader.read(0, param)
                if (cancelled()) return ImageResult.Cancelled
                var note: String? = null
                val fmtName = format?.label ?: reader.formatName.uppercase()
                if (format == ImageFormat.GIF && src.size <= 8L * 1024 * 1024) {
                    val frames = runCatching { reader.getNumImages(true) }.getOrDefault(1)
                    if (frames > 1) note = "animated GIF, $frames frames: showing the first"
                }
                return ImageResult.Ok(img, null, fmtName, w, h, depthOf(img), src.size, step, note)
            } finally { reader.dispose() }
        }
    }

    fun depthOf(img: BufferedImage): String {
        val cm = img.colorModel
        val kind = when {
            cm is java.awt.image.IndexColorModel -> "indexed"
            cm.colorSpace.type == java.awt.color.ColorSpace.TYPE_GRAY -> "grey"
            else -> "RGB"
        }
        return "${cm.pixelSize}-bit $kind" + if (cm.hasAlpha()) " + alpha" else ""
    }

    /** ICO: the largest entry, either an embedded PNG or an uncompressed 24/32-bit bitmap; other depths are reported as unsupported. */
    private fun decodeIco(src: ByteSource, maxPixels: Long, cancelled: () -> Boolean): ImageResult {
        val head = src.readRange(0, 6 + 16 * 256)
        if (head.size < 22) return ImageResult.Failed("Truncated ICO file.")
        fun le16(o: Int) = (head[o].toInt() and 0xff) or ((head[o + 1].toInt() and 0xff) shl 8)
        fun le32(b: ByteArray, o: Int) = le16Of(b, o) or (le16Of(b, o + 2) shl 16)
        val count = le16(4)
        var best = -1; var bestPixels = -1L
        for (i in 0 until minOf(count, (head.size - 6) / 16)) {
            val o = 6 + i * 16
            val w = (head[o].toInt() and 0xff).let { if (it == 0) 256 else it }; val h = (head[o + 1].toInt() and 0xff).let { if (it == 0) 256 else it }
            if (w.toLong() * h > bestPixels) { bestPixels = w.toLong() * h; best = i }
        }
        if (best < 0) return ImageResult.Failed("An ICO file with no pictures.")
        val o = 6 + best * 16
        val size = le32(head, o + 8); val offset = le32(head, o + 12)
        if (size <= 0 || size > 16 * 1024 * 1024 || offset < 0 || offset.toLong() + size > src.size) return ImageResult.Failed("Truncated ICO file.")
        val data = src.readRange(offset.toLong(), size)
        if (BodySniffer.imageByMagic(data, data.size) == ImageFormat.PNG) {
            val inner = decodeRaster(ArrayByteSource(data), ImageFormat.PNG, maxPixels, cancelled)
            return if (inner is ImageResult.Ok) ImageResult.Ok(inner.image, null, "ICO", inner.width, inner.height, inner.depth, src.size, 1, "$count image(s), largest shown") else inner
        }
        if (data.size < 40) return ImageResult.Failed("Truncated ICO file.")
        val w = le32(data, 4); val hh = le32(data, 8) / 2; val bits = le16Of(data, 14); val comp = le32(data, 16)
        if (w !in 1..1024 || hh !in 1..1024) return ImageResult.Failed("Unexpected ICO picture size.")
        if (comp != 0 || (bits != 32 && bits != 24)) return ImageResult.Unsupported("This ICO picture is $bits-bit${if (comp != 0) ", compressed" else ""}: only 24 and 32-bit icons are drawn. Use the Hex viewer or Save the body.")
        val stride = ((w * bits + 31) / 32) * 4
        val pixelsAt = le32(data, 0) // header size
        if (pixelsAt + stride * hh > data.size) return ImageResult.Failed("Truncated ICO file.")
        val img = BufferedImage(w, hh, BufferedImage.TYPE_INT_ARGB)
        for (y in 0 until hh) for (x in 0 until w) {
            val p = pixelsAt + (hh - 1 - y) * stride + x * (bits / 8)
            val b = data[p].toInt() and 0xff; val g = data[p + 1].toInt() and 0xff; val r = data[p + 2].toInt() and 0xff
            val a = if (bits == 32) data[p + 3].toInt() and 0xff else 255
            img.setRGB(x, y, (a shl 24) or (r shl 16) or (g shl 8) or b)
        }
        return ImageResult.Ok(img, null, "ICO", w, hh, "$bits-bit RGB" + if (bits == 32) " + alpha" else "", src.size, 1, "$count image(s), largest shown")
    }

    private fun le16Of(b: ByteArray, o: Int) = (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8)

    /** SVG through JSVG with every external reference denied; documents that declare entities are not parsed at all. */
    fun decodeSvg(src: ByteSource): ImageResult {
        if (src.size > MAX_SVG_BYTES) return ImageResult.Refused("The SVG is larger than ${ResponseSize.of(MAX_SVG_BYTES)}; showing it as text instead.")
        val bytes = src.readRange(0, src.size.toInt())
        val text = String(bytes, BodySniffer.bomCharset(bytes) ?: Charsets.UTF_8)
        if (text.contains("<!ENTITY", true)) return ImageResult.Refused("The SVG declares XML entities; it is not rendered. Use the Pretty or Raw viewer to read it.")
        val ctx = LoaderContext.builder().externalResourcePolicy(ResourcePolicy.DENY_ALL).build()
        val doc = SVGLoader().load(ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)), URI("about:blank"), ctx)
            ?: return ImageResult.Failed("The SVG could not be parsed.")
        val s = doc.size()
        val w = Math.round(s.width).coerceIn(1, 20000); val h = Math.round(s.height).coerceIn(1, 20000)
        return ImageResult.Ok(null, doc, "SVG", w, h, "vector", src.size, 1, "scripts and external references are not loaded")
    }
}

/** Presents a [ByteSource] to ImageIO as an image stream, reading windows on demand (no cache file, no whole-body copy for spilled bodies). */
class ByteSourceImageStream(private val src: ByteSource) : ImageInputStreamImpl() {
    override fun read(): Int {
        val v = src.byteAt(streamPos)
        if (v >= 0) { streamPos++; bitOffset = 0 }
        return v
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        val n = src.read(streamPos, b, off, len)
        if (n <= 0) return -1
        streamPos += n; bitOffset = 0
        return n
    }

    override fun length(): Long = src.size
}
