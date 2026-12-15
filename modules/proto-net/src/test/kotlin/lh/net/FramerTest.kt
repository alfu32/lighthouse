package lh.net

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FramerTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private fun Framer.feedAll(d: ByteArray) = feed(d, 0, d.size)

    /** Feeds [stream] in random-size slices (including 1-byte and whole-stream) and returns every frame produced. */
    private fun split(mk: () -> Framer, stream: ByteArray, rnd: Random): List<ByteArray> {
        val f = mk()
        val out = ArrayList<ByteArray>()
        var i = 0
        while (i < stream.size) {
            val n = when (rnd.nextInt(4)) { 0 -> 1; 1 -> rnd.nextInt(1, 4); 2 -> rnd.nextInt(1, 20); else -> stream.size - i }.coerceAtMost(stream.size - i)
            out += f.feed(stream, i, n)
            i += n
        }
        assertEquals(0, f.drain().size, "framer kept bytes after a complete stream")
        return out
    }

    /** Property: for any split of a stream of whole frames, the frames come out identical to the whole-stream feed. */
    private fun property(name: String, mk: () -> Framer, frames: (Random) -> List<ByteArray>) {
        var checked = 0
        for (seed in 1..300) {
            val rnd = Random(seed)
            val expected = frames(rnd)
            val stream = expected.fold(ByteArray(0)) { a, b -> a + b }
            val whole = mk().feedAll(stream)
            assertEquals(expected.size, whole.size, "$name seed=$seed whole feed")
            val got = split(mk, stream, rnd)
            assertEquals(expected.size, got.size, "$name seed=$seed frame count")
            expected.zip(got).forEachIndexed { k, (e, g) -> assertContentEquals(e, g, "$name seed=$seed frame $k") }
            checked++
        }
        assertEquals(300, checked)
    }

    @Test
    fun delimiterProperty() = property("delimiter", { DelimiterFramer("\r\n".toByteArray()) }) { rnd ->
        List(rnd.nextInt(1, 8)) {
            // payload without a CR LF pair, but allowing lone CR and LF to stress partial delimiter matches
            val body = ByteArray(rnd.nextInt(0, 30)) { listOf('a'.code, '\r'.code, '\n'.code, 'z'.code)[rnd.nextInt(4)].toByte() }
            val clean = String(body, Charsets.ISO_8859_1).replace("\r\n", "rn").toByteArray(Charsets.ISO_8859_1)
            val c2 = if (clean.isNotEmpty() && clean.last() == '\r'.code.toByte()) clean + 'x'.code.toByte() else clean
            c2 + "\r\n".toByteArray()
        }
    }

    @Test
    fun fixedProperty() = property("fixed", { FixedFramer(7) }) { rnd -> List(rnd.nextInt(1, 10)) { ByteArray(7) { rnd.nextInt().toByte() } } }

    @Test
    fun lengthFieldBigEndianProperty() = property("length-be", { LengthFieldFramer(0, 2, Endian.BIG) }) { rnd ->
        List(rnd.nextInt(1, 8)) { val p = ByteArray(rnd.nextInt(0, 40)) { rnd.nextInt().toByte() }; Pack.u16(p.size.toLong()) + p }
    }

    @Test
    fun lengthFieldWithOffsetLittleEndianAdjustProperty() =
        // [magic 2][len u32 LE counting everything after the 6-byte header + 1 trailing checksum byte]
        property("length-le-offset", { LengthFieldFramer(2, 4, Endian.LITTLE, adjust = 1) }) { rnd ->
            List(rnd.nextInt(1, 8)) {
                val p = ByteArray(rnd.nextInt(0, 40)) { rnd.nextInt().toByte() }
                bytes(0xCA, 0xFE) + Pack.u32(p.size.toLong(), Endian.LITTLE) + p + bytes(0x99)
            }
        }

    @Test
    fun tlvProperty() = property("tlv", { TlvFramer(1, 2, Endian.BIG) }) { rnd ->
        List(rnd.nextInt(1, 8)) { val v = ByteArray(rnd.nextInt(0, 50)) { rnd.nextInt().toByte() }; bytes(rnd.nextInt(0, 256)) + Pack.u16(v.size.toLong()) + v }
    }

    @Test
    fun stxEtxLrcProperty() = property("stxetx", { StxEtxFramer() }) { rnd ->
        List(rnd.nextInt(1, 8)) {
            // body avoids STX/ETX bytes
            val body = ByteArray(rnd.nextInt(0, 30)) { (rnd.nextInt(4, 256)).toByte() }
            val inner = body + 3.toByte()
            bytes(2) + inner + Checksums.xor(inner).toByte()
        }
    }

    @Test
    fun noneFramerReturnsEachChunk() {
        val f = NoneFramer()
        assertEquals(1, f.feed(bytes(1, 2, 3)).size)
        assertEquals(0, f.feed(ByteArray(0)).size)
    }

    @Test
    fun delimiterDropsDelimiterWhenAsked() {
        val f = DelimiterFramer(byteArrayOf(10), keepDelimiter = false)
        val out = f.feedAll("ab\ncd\nef".toByteArray())
        assertEquals(listOf("ab", "cd"), out.map { String(it) })
        assertEquals("ef", String(f.drain()))
    }

    @Test
    fun delimiterSplitInsideMultiByteDelimiter() {
        val f = DelimiterFramer("ABC".toByteArray())
        assertEquals(0, f.feedAll("xxAB".toByteArray()).size)
        assertEquals(0, f.feedAll("xAB".toByteArray()).size) // false start must not confuse the scan
        val out = f.feedAll("CAB".toByteArray())
        assertEquals(listOf("xxABxABC"), out.map { String(it) })
        assertEquals("AB", String(f.drain()))
    }

    @Test
    fun delimiterFrameLimit() {
        val f = DelimiterFramer(byteArrayOf(10), maxFrame = 16)
        assertFailsWith<FramingException> { f.feedAll(ByteArray(40) { 'a'.code.toByte() }) }
    }

    @Test
    fun lengthFieldNegativeAdjustCountsHeader() {
        // length byte counts the whole frame including itself
        val f = LengthFieldFramer(0, 1, adjust = -1)
        val out = f.feedAll(bytes(4, 9, 9, 9, 3, 7, 7, 5, 1))
        assertEquals(listOf(4, 3), out.map { it.size })
        assertContentEquals(bytes(5, 1), f.drain())
    }

    @Test
    fun lengthFieldRejectsFrameSmallerThanHeader() {
        val f = LengthFieldFramer(0, 2, Endian.BIG, adjust = -10)
        assertFailsWith<FramingException> { f.feedAll(bytes(0, 1)) }
    }

    @Test
    fun lengthFieldRejectsHugeLength() {
        val f = LengthFieldFramer(0, 4, Endian.BIG, maxFrame = 1000)
        assertFailsWith<FramingException> { f.feedAll(bytes(0xFF, 0xFF, 0xFF, 0xFF)) }
    }

    @Test
    fun stxEtxReportsBadLrcAndJunk() {
        val f = StxEtxFramer()
        val good = bytes(2, 0x41, 3, 0x41 xor 3)
        val bad = bytes(2, 0x41, 3, 0x00)
        val out = f.feedAll(bytes(0x99) + good + bad)
        assertEquals(2, out.size)
        val w = f.takeWarnings()
        assertEquals(2, w.size)
        assertTrue(w[0].contains("skipped 1"))
        assertTrue(w[1].contains("LRC mismatch"))
        assertEquals(0, f.takeWarnings().size)
    }

    @Test
    fun stxEtxWithoutLrc() {
        val f = StxEtxFramer(lrc = false)
        assertEquals(2, f.feedAll(bytes(2, 1, 3, 2, 5, 3)).size)
    }

    @Test
    fun shorthandParsing() {
        assertTrue(Framers.parse("none") is NoneFramer)
        assertTrue(Framers.parse("line") is DelimiterFramer)
        assertTrue(Framers.parse("fixed:12") is FixedFramer)
        assertTrue(Framers.parse("length:0,2,be,0") is LengthFieldFramer)
        assertTrue(Framers.parse("tlv:1,2") is LengthFieldFramer)
        assertTrue(Framers.parse("stxetx") is StxEtxFramer)
        assertEquals(1, Framers.parse("delimiter:\\r\\n").feedAll("a\r\n".toByteArray()).size)
        assertFailsWith<IllegalArgumentException> { Framers.parse("bogus") }
        assertFailsWith<IllegalArgumentException> { Framers.parse("fixed:x") }
    }
}

class ShorthandWhitespaceTest {
    @Test
    fun argumentWhitespaceIsPreserved() {
        val rule = Terminations.parse("regex:^250 ", 100)
        assertEquals("^250 ", (rule as TerminationRule.Regex).pattern.pattern)
        val d = Framers.parse("delimiter: ")
        assertEquals(listOf("a ", "b "), d.feed("a b ".toByteArray()).map { String(it) })
    }
}
