package lh.content

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BodySnifferTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun pad(b: ByteArray, to: Int = 64) = b + ByteArray(maxOf(0, to - b.size))

    @Test
    fun everyImageMagicIsRecognisedWhateverTheDeclaredType() {
        val samples = mapOf(
            ImageFormat.PNG to bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13),
            ImageFormat.JPEG to bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 16),
            ImageFormat.GIF to "GIF89a\u0001\u0000".toByteArray(Charsets.ISO_8859_1),
            ImageFormat.TIFF to bytes(0x49, 0x49, 0x2A, 0x00, 8, 0, 0, 0),
            ImageFormat.ICO to bytes(0, 0, 1, 0, 1, 0, 16, 16, 0, 0, 1, 0, 32, 0, 0, 0, 0, 0, 22, 0, 0, 0),
            ImageFormat.WEBP to "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1),
            ImageFormat.AVIF to bytes(0, 0, 0, 0x1c) + "ftypavif".toByteArray() + ByteArray(8),
            ImageFormat.HEIC to bytes(0, 0, 0, 0x1c) + "ftypheic".toByteArray() + ByteArray(8),
            ImageFormat.BMP to bytes(0x42, 0x4D, 0x46, 0, 0, 0, 0, 0, 0, 0, 0x36, 0, 0, 0, 40, 0, 0, 0, 1, 0),
        )
        for ((fmt, head) in samples) {
            for (ct in listOf("application/octet-stream", null, "text/plain", "image/jpeg")) {
                val k = BodySniffer.sniff(ct, pad(head))
                assertEquals(fmt, k.image, "$fmt declared as $ct")
                assertEquals(Viewer.IMAGE, k.preferred)
                assertTrue(k.binary)
            }
        }
    }

    @Test
    fun aTextFileStartingWithBMIsNotABitmap() {
        val k = BodySniffer.sniff("text/plain", "BMW is a car maker, 2024 report".toByteArray())
        assertNull(k.image); assertFalse(k.binary); assertEquals(Viewer.PRETTY, k.preferred)
    }

    @Test
    fun svgIsRecognisedByTypeAndByContentAndIsStillText() {
        val svg = """<?xml version="1.0"?><!-- c --><svg xmlns="http://www.w3.org/2000/svg" width="1" height="1"/>""".toByteArray()
        val byContent = BodySniffer.sniff("text/xml", svg)
        assertEquals(ImageFormat.SVG, byContent.image); assertFalse(byContent.binary)
        assertEquals(ImageFormat.SVG, BodySniffer.sniff("image/svg+xml", "<svg/>".toByteArray()).image)
        assertNull(BodySniffer.sniff("text/html", "<svgfoo>".toByteArray()).image)
    }

    @Test
    fun declaredTextThatIsNotDecodableIsBinary() {
        val k = BodySniffer.sniff("text/plain; charset=utf-8", bytes(0xC3, 0x28, 0xA0, 0xA1, 0x41, 0x42))
        assertTrue(k.binary); assertEquals(Viewer.HEX, k.preferred)
        assertTrue(BodySniffer.sniff("text/plain", ByteArray(100) { (it * 37).toByte() }).binary)
    }

    @Test
    fun octetStreamHoldingJsonIsText() {
        val k = BodySniffer.sniff("application/octet-stream", """{"a":[1,2,3],"b":"café"}""".toByteArray())
        assertFalse(k.binary); assertEquals(Viewer.PRETTY, k.preferred)
        assertTrue(Viewer.HEX in k.available)
    }

    @Test
    fun randomBytesAreBinaryAndNoTextTypeSaysOtherwiseForStronglyBinaryTypes() {
        assertTrue(BodySniffer.sniff("application/octet-stream", ByteArray(500) { (it * 131 + 7).toByte() }).binary)
        assertTrue(BodySniffer.sniff("application/pdf", "%PDF-1.4 plain looking".toByteArray()).binary)
        assertTrue(BodySniffer.sniff("application/zip", "just ascii".toByteArray()).binary)
    }

    @Test
    fun nulBytesMakeItBinaryButTabsAndNewlinesDoNot() {
        assertTrue(BodySniffer.sniff(null, "ab\u0000cd".toByteArray()).binary)
        assertFalse(BodySniffer.sniff(null, "a\tb\r\nc\n".toByteArray()).binary)
    }

    @Test
    fun byteOrderMarksSelectTheCharsetAndKeepTheBodyText() {
        val u8 = BodySniffer.sniff("text/plain", bytes(0xEF, 0xBB, 0xBF) + "hi".toByteArray())
        assertEquals(Charsets.UTF_8, u8.charset); assertFalse(u8.binary)
        val u16 = BodySniffer.sniff("application/octet-stream", bytes(0xFF, 0xFE) + "hello".toByteArray(Charsets.UTF_16LE))
        assertEquals(Charsets.UTF_16LE, u16.charset); assertFalse(u16.binary)
        val be = BodySniffer.sniff(null, bytes(0xFE, 0xFF) + "hello".toByteArray(Charsets.UTF_16BE))
        assertEquals(Charsets.UTF_16BE, be.charset); assertFalse(be.binary)
        assertEquals("UTF-32LE", BodySniffer.sniff(null, bytes(0xFF, 0xFE, 0, 0, 0x41, 0, 0, 0)).charset.name())
    }

    @Test
    fun utf16WithoutBomIsGuessedFromTheZeroPattern() {
        val k = BodySniffer.sniff(null, "{\"key\": \"value\"}".toByteArray(Charsets.UTF_16LE))
        assertEquals(Charsets.UTF_16LE, k.charset); assertFalse(k.binary)
        assertEquals(Charsets.UTF_16BE, BodySniffer.sniff(null, "hello world".toByteArray(Charsets.UTF_16BE)).charset)
    }

    @Test
    fun emptyBodyIsTextAndPrefersPretty() {
        val k = BodySniffer.sniff("application/octet-stream", ByteArray(0))
        assertTrue(k.empty); assertFalse(k.binary); assertEquals(Viewer.PRETTY, k.preferred)
    }

    @Test
    fun declaredImageWithoutSignatureStaysAnImageAttemptButTextIsText() {
        val bin = BodySniffer.sniff("image/png", ByteArray(40) { (it * 3 + 1).toByte() } + bytes(0))
        assertEquals(ImageFormat.PNG, bin.image); assertEquals(Viewer.IMAGE, bin.preferred)
        val html = BodySniffer.sniff("image/png", "<html>not found</html>".toByteArray())
        assertNull(html.image); assertEquals(Viewer.PRETTY, html.preferred)
    }

    @Test
    fun aMultiByteCharacterCutByTheWindowDoesNotMakeTextBinary() {
        val text = "é".repeat(5000).toByteArray()   // 10000 bytes, the 8192 window ends mid-way through a character pair? 8192 is even; shift by one
        val k = BodySniffer.sniff("text/plain", "x".toByteArray() + text)
        assertFalse(k.binary)
    }

    @Test
    fun declaredCharsetIsHonoured() {
        val k = BodySniffer.sniff("text/plain; charset=ISO-8859-1", "café".toByteArray(Charsets.ISO_8859_1))
        assertEquals(Charsets.ISO_8859_1, k.charset); assertFalse(k.binary)
    }
}
