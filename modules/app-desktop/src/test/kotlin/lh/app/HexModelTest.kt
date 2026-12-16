package lh.app

import lh.app.ui.ArrayByteSource
import lh.app.ui.CopyFormat
import lh.app.ui.FileByteSource
import lh.app.ui.HexCopy
import lh.app.ui.HexFind
import lh.app.ui.HexInspector
import lh.app.ui.HexLayout
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HexModelTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun aFullRowHasOffsetTwoGroupsOfEightAndTheAsciiColumn() {
        val data = ByteArray(16) { (0x41 + it).toByte() }   // A..P
        data[3] = 0; data[10] = 0x7f
        val row = HexLayout(16).format(0x10, data, 16)
        assertEquals("00000010  41 42 43 00 45 46 47 48  49 4A 7F 4C 4D 4E 4F 50  ABC.EFGHIJ.LMNOP", row)
    }

    @Test
    fun theLastPartialRowIsPaddedSoTheAsciiColumnStaysAligned() {
        val full = HexLayout(16).format(0, ByteArray(16) { 0x41 }, 16)
        val partial = HexLayout(16).format(16, ByteArray(3) { 0x42 }, 3)
        assertEquals(full.length, partial.length)
        assertEquals(full.indexOf("AAAA"), partial.indexOf("BBB"))
        assertTrue(partial.startsWith("00000010  42 42 42   "))
    }

    @Test
    fun columnGeometryMatchesTheFormattedText() {
        for (bpr in intArrayOf(8, 16, 32)) {
            val g = HexLayout(bpr)
            val data = ByteArray(bpr) { (0x30 + it % 10).toByte() }
            val row = g.format(0, data, bpr)
            assertEquals(g.columns, row.length)
            for (i in 0 until bpr) {
                assertEquals(String.format("%02X", data[i]), row.substring(g.hexCol(i), g.hexCol(i) + 2))
                assertEquals(data[i].toInt().toChar(), row[g.asciiCol(i)])
                assertEquals(i, g.hexByteAt(g.hexCol(i)))
                assertEquals(i, g.hexByteAt(g.hexCol(i) + 1))
            }
        }
    }

    @Test
    fun copyFormats() {
        val b = bytes(0xDE, 0xAD, 0xBE, 0xEF)
        assertEquals("DE AD BE EF", HexCopy.format(b, CopyFormat.HEX))
        assertEquals("3q2+7w==", HexCopy.format(b, CopyFormat.BASE64))
        assertEquals("hi é", HexCopy.format("hi é".toByteArray(), CopyFormat.TEXT))
        val c = HexCopy.format(b, CopyFormat.C_ARRAY)
        assertTrue(c.contains("0xde, 0xad, 0xbe, 0xef"), c)
        assertTrue(c.contains("data_len = 4;"), c)
        assertEquals("", HexCopy.format(ByteArray(0), CopyFormat.HEX))
    }

    @Test
    fun findLocatesAMatchThatStraddlesTwoWindows() {
        val size = (1 shl 20) * 2 + 100
        val data = ByteArray(size)
        val pattern = bytes(0xCA, 0xFE, 0xBA, 0xBE, 0x01)
        val at = (1 shl 20) - 2        // crosses the first window edge
        pattern.copyInto(data, at)
        val src = ArrayByteSource(data)
        assertEquals(at.toLong(), HexFind.find(src, pattern, 0, true))
        assertEquals(-1, HexFind.find(src, pattern, at + 1L, true))
        assertEquals(at.toLong(), HexFind.find(src, pattern, size.toLong(), false))
        assertEquals(-1, HexFind.find(src, pattern, at - 1L, false))
        // at the very end and the very start
        pattern.copyInto(data, size - pattern.size); pattern.copyInto(data, 0)
        assertEquals((size - pattern.size).toLong(), HexFind.find(src, pattern, (at + 1).toLong(), true))
        assertEquals(0L, HexFind.find(src, pattern, 5, false))
    }

    @Test
    fun findCanBeCancelled() {
        val src = ArrayByteSource(ByteArray(4 shl 20))
        var calls = 0
        assertEquals(-1, HexFind.find(src, bytes(1, 2, 3), 0, true) { ++calls > 1 })
    }

    @Test
    fun patternParsing() {
        assertContentEquals(bytes(0xDE, 0xAD, 0xBE, 0xEF), HexFind.parseHex("DE AD be ef"))
        assertContentEquals(bytes(0xDE, 0xAD), HexFind.parseHex("0xde,0xad"))
        assertContentEquals(bytes(0x01, 0x02), HexFind.parseHex("0102"))
        assertNull(HexFind.parseHex("DE A")); assertNull(HexFind.parseHex("zz")); assertNull(HexFind.parseHex(""))
        assertEquals(255L, HexFind.parseOffset("0xFF")); assertEquals(255L, HexFind.parseOffset("ff")); assertEquals(100L, HexFind.parseOffset("100"))
        assertNull(HexFind.parseOffset("-1")); assertNull(HexFind.parseOffset("xyz"))
    }

    @Test
    fun inspectorShowsWidthsThatFit() {
        val src = ArrayByteSource(bytes(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08))
        val one = HexInspector.describe(src, 0, 1).joinToString("\n")
        assertTrue("u8 1" in one && "i16 513 / 258" in one && "i32 67305985 / 16909060" in one && "i64" in one, one)
        val two = HexInspector.describe(src, 0, 2).joinToString("\n")
        assertTrue("i16" in two && "i32" !in two, two)
        val tail = HexInspector.describe(src, 7, 1).joinToString("\n")
        assertTrue("u8 8" in tail && "i16" !in tail, tail)
        assertTrue("float" in HexInspector.describe(src, 0, 4)[0])
    }

    @Test
    fun aSparse64MbFileIsReadInWindowsNeverWhole() {
        val f = Files.createTempFile("lh-hex-", ".bin")
        try {
            RandomAccessFile(f.toFile(), "rw").use { it.setLength(64L * 1024 * 1024); it.seek(40L * 1024 * 1024 + 5); it.write(bytes(0xDE, 0xAD, 0xBE, 0xEF)) }
            FileByteSource(f).use { src ->
                assertEquals(64L * 1024 * 1024, src.size)
                assertContentEquals(bytes(0xDE, 0xAD, 0xBE, 0xEF), src.readRange(40L * 1024 * 1024 + 5, 4))
                assertContentEquals(ByteArray(16), src.readRange(0, 16))
                assertEquals(0, src.read(src.size, ByteArray(4)))
                assertTrue(src.bytesRead <= 3 * 64 * 1024, "only the touched blocks were read: ${src.bytesRead}")
                // a search reads the whole file window by window; the cache stays bounded (the count is what came off disk)
                val at = HexFind.find(src, bytes(0xDE, 0xAD, 0xBE, 0xEF), 0, true)
                assertEquals(40L * 1024 * 1024 + 5, at)
                assertNotNull(src)
            }
        } finally { Files.deleteIfExists(f) }   // would fail on Windows if the channel were still open
    }
}
