package lh.app

import lh.icons.IconTools
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The committed icon files (the window icon PNGs under the app resources and the .ico files in docs/assets) must be what the SVG masters render to.
 * Fix a failure with `./gradlew :app-desktop:generateIcons`.
 *
 * Compared by decoded pixels with a small tolerance, not by bytes: PNG encoders and anti-aliasing arithmetic may differ between JDK
 * versions, and CI runs Linux, macOS and Windows. A changed design differs by far more than the tolerance.
 */
class IconsUpToDateTest {
    private val root = File(System.getProperty("lh.repo.root") ?: error("lh.repo.root is not set"))
    private val tolerance = 12

    private fun fresh(): File = Files.createTempDirectory("lh-icons").toFile().also { IconTools.generate(File(root, "docs/assets"), it) }

    @Test fun committedIconsMatchTheMasters() {
        val out = fresh()
        try {
            val res = File(root, "modules/app-desktop/src/main/resources/lh/app/icons")
            var checked = 0
            for ((variant, prefix) in listOf("colour" to "lighthouse-", "black" to "lighthouse-black-", "white" to "lighthouse-white-")) {
                for (size in IconTools.PNG_SIZES.filter { it != 1024 }) {
                    val committed = File(res, "$prefix$size.png")
                    assertTrue(committed.isFile, "missing ${committed.name}; run :app-desktop:generateIcons")
                    val d = IconTools.maxDiff(ImageIO.read(committed), ImageIO.read(File(out, "png/$variant/$size.png")))
                    assertTrue(d <= tolerance, "${committed.name} differs from its master by $d (run :app-desktop:generateIcons)"); checked++
                }
            }
            for (f in File(out, "ico").listFiles()!!.sortedBy { it.name }) {
                val committed = File(root, "docs/assets/${f.name}")
                assertTrue(committed.isFile, "missing docs/assets/${f.name}; run :app-desktop:generateIcons")
                val a = IconTools.readIco(committed.readBytes()); val b = IconTools.readIco(f.readBytes())
                assertEquals(b.map { it.width }, a.map { it.width }, "${f.name} entry sizes")
                for ((x, y) in a.zip(b)) {
                    val d = IconTools.maxDiff(x.image, y.image)
                    assertTrue(d <= tolerance, "docs/assets/${f.name} ${x.width} px differs from its master by $d (run :app-desktop:generateIcons)"); checked++
                }
            }
            assertEquals(30 + 45, checked, "checked every committed PNG and ICO picture")
        } finally { out.deleteRecursively() }
    }

    @Test fun renderingIsDeterministicWithinOneRun() {
        val a = IconTools.render(IconTools.masterFile(File(root, "docs/assets"), IconTools.VARIANTS.first(), 48), 48)
        val b = IconTools.render(IconTools.masterFile(File(root, "docs/assets"), IconTools.VARIANTS.first(), 48), 48)
        assertEquals(0, IconTools.maxDiff(a, b))
        assertTrue((0 until 48).all { a.getRGB(it, 5) == b.getRGB(it, 5) })
    }
}
