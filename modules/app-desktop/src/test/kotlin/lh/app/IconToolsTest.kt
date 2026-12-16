package lh.app

import lh.app.ui.ArrayByteSource
import lh.app.ui.ImageDecoder
import lh.app.ui.ImageResult
import lh.icons.IconTools
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The icon pipeline: renderer, ICO and ICNS containers, and what the masters look like. Headless. */
class IconToolsTest {
    private val assets = File(System.getProperty("lh.repo.root") ?: error("lh.repo.root is not set"), "docs/assets")

    private fun gradient(size: Int) = BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB).also { img ->
        for (y in 0 until size) for (x in 0 until size) img.setRGB(x, y, ((x * 255 / size) shl 24) or ((x * 3 and 0xff) shl 16) or ((y * 5 and 0xff) shl 8) or (x + y and 0xff))
    }

    @Test fun icoRoundTripKeepsCountSizesAndEveryPixel() {
        val images = IconTools.ICO_SIZES.map(::gradient)
        val bytes = IconTools.writeIco(images)
        val entries = IconTools.readIco(bytes)
        assertEquals(IconTools.ICO_SIZES, entries.map { it.width })
        assertEquals(9, entries.size)
        for ((e, src) in entries.zip(images)) {
            assertEquals(e.width, e.height); assertEquals(32, e.bitCount)
            assertEquals(e.width == 256, e.png, "only the 256 px picture is PNG-compressed")
            for (y in 0 until src.height) for (x in 0 until src.width) assertEquals(src.getRGB(x, y), e.image.getRGB(x, y), "${e.width} px at $x,$y")
        }
        // header: reserved 0, type 1, count; a 256 px entry is stored as width 0
        assertContentEquals(byteArrayOf(0, 0, 1, 0, 9, 0), bytes.copyOf(6))
        assertEquals(0, bytes[6 + 16 * 8].toInt())
        assertEquals(16, bytes[6].toInt())
    }

    @Test fun theAppsOwnIcoDecoderReadsWhatTheWriterWrites() {
        // 16..128 only: the largest entry is then a BMP picture; with 256 it is the embedded PNG.
        for (sizes in listOf(listOf(16, 32, 128), IconTools.ICO_SIZES)) {
            val src = gradient(sizes.max().let { if (it > 255) 256 else it })
            val bytes = IconTools.writeIco(sizes.map(::gradient))
            val r = ImageDecoder.decode(ArrayByteSource(bytes), null)
            assertIs<ImageResult.Ok>(r)
            assertEquals(src.width, r.width)
            val got = r.image!!
            for (y in 0 until src.height step 7) for (x in 0 until src.width step 5) assertEquals(src.getRGB(x, y), got.getRGB(x, y), "pixel $x,$y at ${src.width}")
        }
    }

    @Test fun icnsRoundTripAndLayout() {
        val pngs = IconTools.PNG_SIZES.associateWith { IconTools.png(gradient(it)) }
        val bytes = IconTools.writeIcns(pngs)
        val entries = IconTools.readIcns(bytes)
        assertEquals(IconTools.ICNS_TYPES.map { it.first }, entries.map { it.first })
        assertEquals(IconTools.ICNS_TYPES.map { it.second }, entries.map { it.second })
        assertEquals("icns", String(bytes, 0, 4, Charsets.US_ASCII))
    }

    @Test fun renderedMastersKeepTransparencyAndHaveTheRightSize() {
        for (v in IconTools.VARIANTS) for (size in listOf(16, 20, 64, 1024)) {
            val img = IconTools.render(IconTools.masterFile(assets, v, size), size)
            assertEquals(size, img.width); assertEquals(size, img.height)
            if (v.name.startsWith("mono-tile") || v.name == "colour") assertEquals(0, img.getRGB(0, 0) ushr 24, "${v.name} $size px: the tile corner is transparent")
            else assertEquals(0, img.getRGB(0, 0) ushr 24, "${v.name} $size px: the glyph sits on a transparent background")
            assertTrue((0 until size).any { img.getRGB(size / 2, it) ushr 24 == 255 }, "${v.name} $size px has opaque pixels")
        }
    }

    @Test fun monochromeVariantsUseOneColourAndAlphaOnly() {
        val allowed = mapOf("black" to setOf(0x000000), "white" to setOf(0xffffff), "mono-tile" to setOf(0x000000, 0xffffff), "mono-tile-light" to setOf(0x000000, 0xffffff))
        for (v in IconTools.VARIANTS.filter { it.name != "colour" }) for (size in listOf(16, 24, 32, 256)) {
            val img = IconTools.render(IconTools.masterFile(assets, v, size), size)
            val colours = HashSet<Int>()
            for (y in 0 until size) for (x in 0 until size) {
                val p = img.getRGB(x, y)
                if (p ushr 24 != 0) colours += p and 0xffffff
            }
            // antialiasing between black and white on the tiles is grey, which is still no colour: r == g == b
            for (c in colours) assertTrue(c in allowed.getValue(v.name) || (v.name.startsWith("mono-tile") && (c shr 16) == ((c shr 8) and 0xff) && (c shr 8 and 0xff) == (c and 0xff)), "${v.name} $size px has colour %06x".format(c))
            if (!v.name.startsWith("mono-tile")) assertEquals(allowed.getValue(v.name), colours, "${v.name} $size px")
        }
    }

    @Test fun smallMastersAreUsedUpToTwentyFourPixels() {
        for (v in IconTools.VARIANTS.filter { it.name != "colour" }) {
            assertTrue(IconTools.masterFile(assets, v, 16).name.endsWith("-small.svg"), v.name)
            assertTrue(IconTools.masterFile(assets, v, 24).name.endsWith("-small.svg"), v.name)
            assertFalse(IconTools.masterFile(assets, v, 32).name.endsWith("-small.svg"), v.name)
        }
        assertEquals("lighthouse-icon.svg", IconTools.masterFile(assets, IconTools.VARIANTS.first(), 16).name)
    }

    @Test fun symbolicMasterThemesThroughCurrentColor() {
        val svg = File(assets, "lighthouse-icon-symbolic.svg").readText()
        assertTrue("currentColor" in svg)
        assertFalse(Regex("""(fill|stroke|stop-color|color)\s*=\s*"#""").containsMatchIn(svg), "no hard-coded colour")
        assertFalse(Regex("""(fill|stroke)\s*=\s*"(black|white|red|rgb)""").containsMatchIn(svg))
        assertTrue("""viewBox="0 0 512 512"""" in svg)
        val img = IconTools.render(File(assets, "lighthouse-icon-symbolic.svg"), 128)
        assertTrue((0 until 128).any { img.getRGB(64, it) ushr 24 == 255 })
    }

    @Test fun everyMasterIsWellFormedAndSharesTheColourIconsViewBox() {
        val names = assets.listFiles { f -> f.name.startsWith("lighthouse-icon") && f.name.endsWith(".svg") }!!.map { it.name }.sorted()
        assertTrue(names.size == 10, "$names")
        for (n in names) {
            val text = File(assets, n).readText()
            assertTrue("""viewBox="0 0 512 512"""" in text, n)
            assertFalse(Regex("<(filter|script|image|foreignObject)").containsMatchIn(text), "$n uses a feature the renderer or a plain viewer may not support")
            Files.newInputStream(File(assets, n).toPath()).use { assertTrue(javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement.tagName == "svg") }
        }
    }

    @Test fun pngOutputIsAPlainPng() {
        val b = IconTools.png(gradient(20))
        val img = ImageIO.read(ByteArrayInputStream(b))
        assertEquals(20, img.width); assertTrue(img.colorModel.hasAlpha())
    }
}
