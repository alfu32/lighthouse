package lh.net

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class ToolsTest {
    private val check = "123456789".toByteArray()
    private fun hex(b: ByteArray) = ByteCodec.bytesToHex(b)
    private fun render(t: String) = PayloadTemplate.render(t)

    @Test
    fun crcCheckValues() {
        assertEquals(0x4B37, Checksums.crc16Modbus(check))
        assertEquals(0x29B1, Checksums.crc16CcittFalse(check))
        assertEquals(0x31C3, Checksums.crc16Xmodem(check))
        assertEquals(0xCBF43926L, Checksums.crc32(check))
        assertEquals(0x11E60398L, Checksums.adler32("Wikipedia".toByteArray()))
    }

    @Test
    fun xorAndLrc() {
        assertEquals(0x01 xor 0x02 xor 0x04, Checksums.xor(byteArrayOf(1, 2, 4)))
        assertEquals(0xFA, Checksums.lrc(byteArrayOf(1, 2, 3)))   // -(6) & 0xFF
        assertEquals(0, Checksums.lrc(ByteArray(0)))
    }

    @Test
    fun digestsAndHmac() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", hex(Checksums.digest("MD5", ByteArray(0))))
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", hex(Checksums.digest("sha-1", "abc".toByteArray())))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", hex(Checksums.digest("sha256", "abc".toByteArray())))
        assertEquals(
            "f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8",
            hex(Checksums.hmac("sha256", "key".toByteArray(), "The quick brown fox jumps over the lazy dog".toByteArray())),
        )
        // empty key behaves like a zero byte key (HMAC pads keys with zeros)
        assertContentEquals(Checksums.hmac("sha256", ByteArray(0), "x".toByteArray()), Checksums.hmac("sha256", ByteArray(1), "x".toByteArray()))
        assertFailsWith<IllegalArgumentException> { Checksums.digest("crc", ByteArray(0)) }
    }

    @Test
    fun packers() {
        assertEquals("0102", hex(Pack.u16(0x0102)))
        assertEquals("0201", hex(Pack.u16(0x0102, Endian.LITTLE)))
        assertEquals("010203", hex(Pack.u24(0x010203)))
        assertEquals("0a0b0c0d", hex(Pack.u32(0x0A0B0C0D)))
        assertEquals("0d0c0b0a", hex(Pack.u32(0x0A0B0C0D, Endian.LITTLE)))
        assertEquals("ff", hex(Pack.u8(255)))
        assertEquals("ff", hex(Pack.u8(-1)))              // signed values wrap to two's complement
        assertEquals("0102030405060708", hex(Pack.u64(0x0102030405060708)))
        assertEquals("ffffffffffffffff", hex(Pack.u64(-1)))
        assertFailsWith<IllegalArgumentException> { Pack.u8(256) }
        assertFailsWith<IllegalArgumentException> { Pack.u16(70000) }
        assertEquals(0x0102, Pack.readUInt(byteArrayOf(1, 2), 0, 2))
        assertEquals(0x0201, Pack.readUInt(byteArrayOf(1, 2), 0, 2, Endian.LITTLE))
        assertFailsWith<IllegalArgumentException> { Pack.readUInt(byteArrayOf(1), 0, 2) }
    }

    @Test
    fun varints() {
        assertEquals("00", hex(Pack.varint(0)))
        assertEquals("01", hex(Pack.varint(1)))
        assertEquals("7f", hex(Pack.varint(127)))
        assertEquals("8001", hex(Pack.varint(128)))
        assertEquals("ac02", hex(Pack.varint(300)))
        assertEquals(10, Pack.varint(-1).size)
        for (v in listOf(0L, 1, 127, 128, 300, 16383, 16384, Int.MAX_VALUE.toLong(), Long.MAX_VALUE, -1L, Long.MIN_VALUE)) {
            val enc = Pack.varint(v)
            assertEquals(v to enc.size, Pack.readVarint(enc))
        }
        assertFailsWith<IllegalArgumentException> { Pack.readVarint(byteArrayOf(0x80.toByte())) }
        assertEquals(0L, Pack.zigzag(0)); assertEquals(1L, Pack.zigzag(-1)); assertEquals(2L, Pack.zigzag(1))
        for (v in listOf(0L, -1, 1, -64, 63, Long.MIN_VALUE, Long.MAX_VALUE)) assertEquals(v, Pack.unzigzag(Pack.zigzag(v)))
    }

    @Test
    fun codecs() {
        assertContentEquals(byteArrayOf(1, 2, 0xAB.toByte()), ByteCodec.hexToBytes("01 02:0xAB"))
        assertContentEquals(byteArrayOf(1, 2), ByteCodec.hexToBytes("0x01,0x02"))
        assertFailsWith<IllegalArgumentException> { ByteCodec.hexToBytes("abc") }
        assertFailsWith<IllegalArgumentException> { ByteCodec.hexToBytes("zz") }
        assertEquals("aGVsbG8=", ByteCodec.bytesToBase64("hello".toByteArray()))
        assertEquals("hello", String(ByteCodec.decode("aGVsbG8=", "base64")))
        assertEquals("hi", String(ByteCodec.decode("6869", "hex")))
        assertFailsWith<IllegalArgumentException> { ByteCodec.decode("x", "rot13") }
    }

    @Test
    fun escapes() {
        assertContentEquals(byteArrayOf(13, 10, 9, 0, '\\'.code.toByte(), 0x7f), Escapes.decode("\\r\\n\\t\\0\\\\\\x7f"))
        assertEquals("a\\qb", String(Escapes.decode("a\\qb")))     // unknown escapes are kept verbatim
        assertEquals("tail\\", String(Escapes.decode("tail\\")))
        assertFailsWith<IllegalArgumentException> { Escapes.decode("\\xZZ") }
        assertFailsWith<IllegalArgumentException> { Escapes.decode("\\x4") }
    }

    @Test
    fun hexdumpFormat() {
        val d = Hexdump.format("Hello, World!\n\u0000\u00ff\u0001".toByteArray(Charsets.ISO_8859_1))
        val lines = d.trimEnd('\n').split('\n')
        assertEquals(2, lines.size)
        assertEquals("00000000  48 65 6c 6c 6f 2c 20 57  6f 72 6c 64 21 0a 00 ff  |Hello, World!...|", lines[0])
        assertEquals("00000010  01                                                |.|", lines[1])
        assertEquals("", Hexdump.format(ByteArray(0)))
        assertTrue(Hexdump.format(byteArrayOf(1), baseOffset = 0x1000).startsWith("00001000  01"))
    }

    @Test
    fun templateLiteralsAndEscapes() {
        assertEquals("GET /\r\n\r\n", String(render("GET /\\r\\n\\r\\n")))
        assertEquals("a@b", String(render("a@@b")))
        assertEquals("mail@example", String(render("mail@example")))   // lone @ stays literal
    }

    @Test
    fun templateLengthPrefixAndChecksum() {
        // [len u16 of what follows][payload "abc"][crc16 modbus of payload, little endian]
        val out = render("@{u16(len(\$next))}abc@{u16le(crc16(\"abc\"))}")
        val crc = Checksums.crc16Modbus("abc".toByteArray())
        val expected = Pack.u16(5) + "abc".toByteArray() + Pack.u16(crc.toLong(), Endian.LITTLE)
        assertContentEquals(expected, out)
    }

    @Test
    fun templateRegionsAndPrev() {
        // STX, region body, ETX, LRC over everything between STX and ETX (inclusive of ETX)
        val out = render("\\x02@[body]hello@[/body]\\x03@{u8(xor(concat(\$body, h(\"03\"))))}")
        val inner = "hello".toByteArray() + 3.toByte()
        assertContentEquals(byteArrayOf(2) + inner + Checksums.xor(inner).toByte(), out)
        // $prev = everything before this segment
        assertContentEquals("ab".toByteArray() + Pack.u32(Checksums.crc32("ab".toByteArray())), render("ab@{u32(crc32(\$prev))}"))
    }

    @Test
    fun templateLengthCoveringChecksumCoveringHeader() {
        // header "H" | len(u8) covering "body"+crc | body | crc32 of header+body (lazy evaluation resolves the dependency order)
        val out = render("H@{u8(len(\$next))}@[b]body@[/b]@{u32(crc32(concat(\"H\", \$b)))}")
        val crc = Checksums.crc32("Hbody".toByteArray())
        assertContentEquals("H".toByteArray() + byteArrayOf(8) + "body".toByteArray() + Pack.u32(crc), out)
    }

    @Test
    fun templateDigestsAndEncodings() {
        assertEquals(hex(Checksums.digest("sha256", "abc".toByteArray())), String(render("@{hex(sha256(\"abc\"))}")))
        assertEquals("aGVsbG8=", String(render("@{base64(\"hello\")}")))
        assertContentEquals(byteArrayOf(1, 2, 3), render("@{h(\"01 02 03\")}"))
        assertEquals("hello", String(render("@{unbase64(\"aGVsbG8=\")}")))
        assertEquals("abab", String(render("@{repeat(\"ab\", 2)}")))
        assertEquals("42", String(render("@{str(42)}")))
        assertEquals("0x1f", "0x" + hex(render("@{u8(0x1f)}")))
        assertContentEquals(Checksums.hmac("sha1", "k".toByteArray(), "d".toByteArray()), render("@{hmac(\"sha1\", \"k\", \"d\")}"))
        assertContentEquals(Pack.varint(300), render("@{varint(300)}"))
        assertContentEquals(Pack.u64(5, Endian.LITTLE), render("@{u64le(5)}"))
        assertContentEquals(Pack.u24(0x010203), render("@{u24be(0x010203)}"))
        assertContentEquals("a}b".toByteArray(), render("@{\"a}b\"}"))   // closing brace inside a string literal
    }

    @Test
    fun templateErrors() {
        assertFailsWith<IllegalArgumentException> { render("@{nope(1)}") }
        assertFailsWith<IllegalArgumentException> { render("@{len(1)}") }          // number where bytes expected
        assertFailsWith<IllegalArgumentException> { render("@{len(\"a\")}") }       // number result at top level
        assertFailsWith<IllegalArgumentException> { render("@{u8(\"a\")}") }
        assertFailsWith<IllegalArgumentException> { render("@{u8(300)}") }
        assertFailsWith<IllegalArgumentException> { render("@{u8(1)") }            // unterminated
        assertFailsWith<IllegalArgumentException> { render("@{\$missing}") }
        assertFailsWith<IllegalArgumentException> { render("@[a]x") }              // unclosed region
        assertFailsWith<IllegalArgumentException> { render("@[/a]") }
        val cycle = assertFailsWith<IllegalStateException> { render("@{u8(len(\$next))}@{u8(len(\$prev))}") }
        assertTrue(cycle.message!!.contains("cycle"))
    }
}
