package lh.dist

import java.io.File
import java.util.zip.ZipFile
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Content listing of lighthouse-icons-<version>.zip (run by `:distribution:verifyIconsZip`). */
class IconsZipTest {
    private val zipFile = File(System.getProperty("lh.icons.zip") ?: error("lh.icons.zip is not set"))
    private val variants = listOf("colour", "black", "white", "mono-tile", "mono-tile-light")
    private val sizes = listOf(16, 20, 24, 32, 40, 48, 64, 128, 256, 512, 1024)

    @Test fun zipIsNamedForTheVersionAndHoldsEveryVariantInEveryFormat() {
        assertEquals("lighthouse-icons-${System.getProperty("lh.icons.version")}.zip", zipFile.name)
        ZipFile(zipFile).use { z ->
            val names = z.entries().asSequence().map { it.name }.toSet()
            for (v in variants) {
                for (s in sizes) assertTrue("png/$v/$s.png" in names, "png/$v/$s.png")
                val stem = if (v == "colour") "lighthouse" else "lighthouse-$v"
                assertTrue("ico/$stem.ico" in names, "ico/$stem.ico"); assertTrue("icns/$stem.icns" in names, "icns/$stem.icns")
                val svg = if (v == "colour") "lighthouse-icon" else "lighthouse-icon-$v"
                assertTrue("svg/$svg.svg" in names, "svg/$svg.svg")
            }
            assertTrue("svg/lighthouse-icon-symbolic.svg" in names)
            assertTrue("svg/lighthouse-icon-black-small.svg" in names)
            assertTrue("README.txt" in names)
            assertTrue(names.all { it == "README.txt" || it.substringBefore('/') in setOf("svg", "png", "ico", "icns") }, "unexpected top-level entries: $names")
            val readme = z.getInputStream(z.getEntry("README.txt")).readBytes().toString(Charsets.UTF_8)
            assertTrue("Licence:" in readme); for (v in variants) assertTrue(v in readme, "README names $v")
        }
    }

    @Test fun picturesInsideHaveTheirNamedSize() {
        ZipFile(zipFile).use { z ->
            for (s in listOf(16, 256, 1024)) for (v in variants) {
                val img = ImageIO.read(z.getInputStream(z.getEntry("png/$v/$s.png")))
                assertEquals(s, img.width, "$v $s"); assertEquals(s, img.height)
            }
            val ico = z.getInputStream(z.getEntry("ico/lighthouse.ico")).readBytes()
            assertEquals(9, (ico[4].toInt() and 0xff), "nine pictures in the ICO")
            val icns = z.getInputStream(z.getEntry("icns/lighthouse.icns")).readBytes()
            assertEquals("icns", String(icns, 0, 4, Charsets.US_ASCII))
        }
    }
}
