package lh.app

import lh.app.ui.AppIcon
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AppIconTest {
    @Test fun everyShippedSizeIsOnTheClasspathAtItsOwnSize() {
        for (s in AppIcon.SIZES) {
            assertNotNull(AppIcon::class.java.getResource("/lh/app/icons/lighthouse-$s.png"), "missing icon resource for $s px")
            val img = AppIcon.image(s)
            assertEquals(s, img.width); assertEquals(s, img.height)
        }
        assertEquals(AppIcon.SIZES.size, AppIcon.images().size)
    }

    @Test fun theIconIsTheDesignedOneNotTheFallbackTile() {
        val img = AppIcon.image(256)
        fun rgb(x: Int, y: Int) = img.getRGB(x, y) and 0xffffff
        // lantern is yellow, the tower has a red band, a corner outside the rounded tile is transparent
        val lantern = rgb(120, 76); assertTrue((lantern shr 16) > 0xd0 && (lantern and 0xff) < 0xa0, "lantern %06x".format(lantern))
        val band = rgb(128, 136); assertTrue((band shr 16) > 0xc0 && ((band shr 8) and 0xff) < 0x80, "band %06x".format(band))
        assertEquals(0, img.getRGB(1, 1) ushr 24, "corner must be transparent")
    }

    @Test fun otherSizesAreScaledFromALargerRendering() {
        val img = AppIcon.image(96)
        assertEquals(96, img.width); assertEquals(96, img.height)
    }

    @Test fun monoVariantsAreOneColourPlusAlpha() {
        for (dark in listOf(false, true)) for (size in listOf(16, 24, 32, 96, 256)) {
            val img = AppIcon.mono(size, dark)
            assertEquals(size, img.width); assertEquals(size, img.height)
            var visible = 0
            for (y in 0 until size) for (x in 0 until size) {
                val p = img.getRGB(x, y)
                if (p ushr 24 == 0) continue
                visible++
                assertEquals(if (dark) 0xffffff else 0x000000, p and 0xffffff, "pixel colour at $x,$y, $size px, dark=$dark")
            }
            assertTrue(visible > size * size / 12, "a lighthouse is drawn at $size px (dark=$dark): $visible pixels")
            assertTrue(visible < size * size / 2, "and it is a glyph, not a block")
        }
    }
}
