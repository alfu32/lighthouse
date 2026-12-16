package lh.app

import com.sun.net.httpserver.HttpServer
import lh.app.ui.ArrayByteSource
import lh.app.ui.ImageDecoder
import lh.app.ui.ImageResult
import lh.content.ImageFormat
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ImageDecoderTest {
    private fun encode(w: Int, h: Int, fmt: String, type: Int = BufferedImage.TYPE_INT_ARGB): ByteArray {
        val img = BufferedImage(w, h, type)
        for (y in 0 until h) for (x in 0 until w) img.setRGB(x, y, 0xFF000000.toInt() or (x * 7 shl 16) or (y * 5 shl 8) or 0x40)
        return ByteArrayOutputStream().also { check(ImageIO.write(img, fmt, it)) { "no writer for $fmt" } }.toByteArray()
    }

    private fun decode(b: ByteArray, declared: ImageFormat? = null, max: Long = ImageDecoder.MAX_PIXELS) = ImageDecoder.decode(ArrayByteSource(b), declared, max)

    @Test
    fun pngJpegGifBmpAndTiffDecodeWithTheirRealSize() {
        for ((fmt, type) in listOf("png" to BufferedImage.TYPE_INT_ARGB, "jpg" to BufferedImage.TYPE_INT_RGB, "gif" to BufferedImage.TYPE_INT_RGB, "bmp" to BufferedImage.TYPE_INT_RGB, "tiff" to BufferedImage.TYPE_INT_ARGB)) {
            val r = decode(encode(40, 30, fmt, type))
            assertIs<ImageResult.Ok>(r, "$fmt: $r")
            assertEquals(40, r.width, fmt); assertEquals(30, r.height, fmt)
            assertTrue(r.infoLine.contains("40 × 30"), r.infoLine)
        }
    }

    @Test
    fun anImageAboveThePixelBudgetIsRefusedWithoutDecoding() {
        val r = decode(encode(300, 200, "png"), max = 50_000)
        assertIs<ImageResult.Refused>(r)
        assertTrue("300 × 200" in r.message, r.message)
    }

    @Test
    fun aHeaderClaimingHugeDimensionsIsRefusedNotAllocated() {
        // a tiny PNG whose IHDR says 60000 x 60000 (3.6 gigapixels)
        val png = encode(2, 2, "png")
        val big = png.copyOf()
        fun put(o: Int, v: Int) { big[o] = (v shr 24).toByte(); big[o + 1] = (v shr 16).toByte(); big[o + 2] = (v shr 8).toByte(); big[o + 3] = v.toByte() }
        put(16, 60000); put(20, 60000)
        // the IHDR CRC no longer matches; the reader still reports the size before it verifies pixels
        val r = decode(big)
        assertTrue(r is ImageResult.Refused || r is ImageResult.Failed, r.toString())
        if (r is ImageResult.Refused) assertTrue("60000" in r.message)
    }

    @Test
    fun largePicturesAreDecodedSubsampled() {
        val r = decode(encode(5000, 4000, "png", BufferedImage.TYPE_INT_RGB))   // 20 MP > 16 MP display budget
        assertIs<ImageResult.Ok>(r)
        assertEquals(5000, r.width); assertEquals(4000, r.height)
        assertTrue(r.step >= 2); assertTrue(r.image!!.width < 5000)
    }

    @Test
    fun truncatedAndCorruptFilesGiveAMessageNotAnException() {
        val png = encode(64, 64, "png")
        assertIs<ImageResult.Failed>(decode(png.copyOf(png.size / 2)).also { println(it) })
        assertIs<ImageResult.Failed>(decode(ByteArray(200) { 7 }, ImageFormat.PNG))
        assertIs<ImageResult.Failed>(decode(ByteArray(0), ImageFormat.PNG))
        assertIs<ImageResult.Failed>(decode(png.copyOf(20)))
    }

    @Test
    fun webpAvifAndHeicHaveNoBuiltInDecoder() {
        val webp = "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1) + ByteArray(20)
        val r = decode(webp)
        assertIs<ImageResult.Unsupported>(r)
        assertTrue("WebP" in r.message)
        assertIs<ImageResult.Unsupported>(decode(byteArrayOf(0, 0, 0, 0x1c) + "ftypavif".toByteArray() + ByteArray(16)))
    }

    @Test
    fun icoWithAnEmbeddedPngAndWithA32BitBitmapDraw() {
        val png = encode(16, 16, "png")
        val ico = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 1, 0, 1, 0, 16, 16, 0, 0, 1, 0, 32, 0))
            write(intLe(png.size)); write(intLe(22)); write(png)
        }.toByteArray()
        val r = decode(ico); assertIs<ImageResult.Ok>(r); assertEquals(16, r.width)
        // 32-bit DIB: 2x2
        val dib = ByteArrayOutputStream().apply {
            write(intLe(40)); write(intLe(2)); write(intLe(4)); write(byteArrayOf(1, 0, 32, 0)); write(intLe(0)); write(ByteArray(20))
            repeat(4) { write(byteArrayOf(0, 0, 0xFF.toByte(), 0xFF.toByte())) }   // red
            write(ByteArray(8))                                                    // AND mask
        }.toByteArray()
        val ico2 = ByteArrayOutputStream().apply { write(byteArrayOf(0, 0, 1, 0, 1, 0, 2, 2, 0, 0, 1, 0, 32, 0)); write(intLe(dib.size)); write(intLe(22)); write(dib) }.toByteArray()
        val r2 = decode(ico2)
        assertIs<ImageResult.Ok>(r2, r2.toString())
        assertEquals(0xFFFF0000.toInt(), r2.image!!.getRGB(1, 1))
    }

    private fun intLe(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())

    @Test
    fun anSvgDrawsAndNeverFollowsExternalReferences() {
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { e -> hits.incrementAndGet(); e.sendResponseHeaders(200, 2); e.responseBody.use { it.write("ok".toByteArray()) } }
            start()
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val svg = """<svg xmlns="http://www.w3.org/2000/svg" xmlns:xlink="http://www.w3.org/1999/xlink" width="40" height="20">
                <script>fetch('$base/script')</script>
                <style>@import url('$base/css'); rect { fill: url($base/paint#x) }</style>
                <image href="$base/img.png" width="10" height="10"/>
                <image xlink:href="$base/img2.png" width="10" height="10"/>
                <use xlink:href="$base/other.svg#a"/>
                <rect width="40" height="20" fill="red" onload="fetch('$base/onload')"/></svg>"""
            val r = decode(svg.toByteArray(), ImageFormat.SVG)
            assertIs<ImageResult.Ok>(r, r.toString())
            assertEquals(40, r.width); assertEquals(20, r.height)
            // draw it too: rendering is where a loader would fetch
            val out = BufferedImage(40, 20, BufferedImage.TYPE_INT_ARGB)
            val g = out.createGraphics()
            r.svg!!.render(null as java.awt.Component?, g, com.github.weisj.jsvg.view.ViewBox(0f, 0f, 40f, 20f)); g.dispose()
            Thread.sleep(300)
            assertEquals(0, hits.get(), "the SVG must not cause a single request")
        } finally { server.stop(0) }
    }

    @Test
    fun anSvgDeclaringEntitiesIsNotRendered() {
        val hits = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { e -> hits.incrementAndGet(); e.sendResponseHeaders(200, 0); e.close() }
            start()
        }
        try {
            val svg = """<?xml version="1.0"?><!DOCTYPE svg [<!ENTITY x SYSTEM "http://127.0.0.1:${server.address.port}/xxe">]><svg xmlns="http://www.w3.org/2000/svg" width="5" height="5"><text>&x;</text></svg>"""
            assertIs<ImageResult.Refused>(decode(svg.toByteArray(), ImageFormat.SVG))
            Thread.sleep(200)
            assertEquals(0, hits.get())
        } finally { server.stop(0) }
    }
}
