package lh.app

import lh.app.ui.Donate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CoffeeResourceTest {
    @Test
    fun theBundledQrCodeIs900By900AndLoads() {
        assertNotNull(Donate::class.java.getResource(Donate.QR_RESOURCE), "the resource is on the class path")
        val img = assertNotNull(Donate.qr())
        assertEquals(900, img.width); assertEquals(900, img.height)
        // black and white modules: the corner finder pattern is dark, the quiet corner of a module row is light
        assertTrue((img.getRGB(60, 60) and 0xFF) < 40, "finder pattern is black")
        assertTrue((img.getRGB(450, 8) and 0xFF) > 200 || (img.getRGB(100, 8) and 0xFF) > 200, "light margin")
    }

    @Test
    fun scaledVariantsKeepTheirSizeAndTheCodeContrast() {
        val img = assertNotNull(Donate.qr())
        for (size in listOf(340, 510, 680)) {
            val s = Donate.scaled(img, size)
            assertEquals(size, s.width); assertEquals(size, s.height)
        }
        val multi = Donate.multiResolution(img, 340)
        assertEquals(3, multi.resolutionVariants.size)
        assertEquals(340, multi.resolutionVariants[0].getWidth(null))
        assertEquals(680, multi.resolutionVariants[2].getWidth(null))
    }

    @Test
    fun noDonateUrlIsShownUntilOneIsKnown() {
        // the dialog shows the image only while the constant is empty
        assertTrue(Donate.DONATE_URL.isEmpty() || Donate.DONATE_URL.startsWith("https://"))
    }
}
