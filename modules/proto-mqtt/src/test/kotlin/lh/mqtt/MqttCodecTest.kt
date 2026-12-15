package lh.mqtt

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MqttCodecTest {
    private fun varInt(v: Int) = ByteArrayOutputStream().also { MqttCodec.writeVarInt(it, v) }.toByteArray()

    @Test fun `variable byte integers use the spec boundaries`() {
        assertContentEquals(byteArrayOf(0), varInt(0))
        assertContentEquals(byteArrayOf(0x7F), varInt(127))
        assertContentEquals(byteArrayOf(0x80.toByte(), 0x01), varInt(128))
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0x7F), varInt(16383))
        assertContentEquals(byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x01), varInt(16384))
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F), varInt(268_435_455))
        assertFailsWith<IllegalArgumentException> { varInt(268_435_456) }
        for (v in listOf(0, 127, 128, 16383, 16384, 2_097_151, 2_097_152, 268_435_455)) assertEquals(v, MqttReader(varInt(v)).varInt())
    }

    @Test fun `packets round trip and large bodies get a multi byte length`() {
        val p = MqttPacket(MqttCodec.PUBLISH, 0x0B, ByteArray(300) { it.toByte() })
        val bytes = p.bytes()
        assertEquals(0x3B, bytes[0].toInt() and 0xFF); assertEquals(303, bytes.size)
        val back = MqttCodec.read(ByteArrayInputStream(bytes + MqttPacket(MqttCodec.PINGREQ, 0, ByteArray(0)).bytes()).also { stream ->
            val first = MqttCodec.read(stream)!!
            assertEquals(MqttCodec.PUBLISH, first.type); assertEquals(0x0B, first.flags); assertContentEquals(p.body, first.body)
        })
        assertNotNull(back); assertEquals(MqttCodec.PINGREQ, back.type); assertEquals(0, back.body.size)
    }

    @Test fun `end of stream is clean only at a packet boundary and oversized packets are refused before allocation`() {
        assertNull(MqttCodec.read(ByteArrayInputStream(ByteArray(0))))
        assertFailsWith<EOFException> { MqttCodec.read(ByteArrayInputStream(byteArrayOf(0x30))) }
        assertFailsWith<EOFException> { MqttCodec.read(ByteArrayInputStream(byteArrayOf(0x30, 5, 1, 2))) }
        assertFailsWith<MqttProtocolException> { MqttCodec.read(ByteArrayInputStream(byteArrayOf(0x30, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 1))) }
        val huge = byteArrayOf(0x30, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F)
        assertTrue(assertFailsWith<MqttProtocolException> { MqttCodec.read(ByteArrayInputStream(huge), maxSize = 1024) }.message!!.contains("exceeds"))
    }

    @Test fun `properties of every kind round trip in order`() {
        val props = MqttProps.Builder()
            .add(MqttCodec.P_PAYLOAD_FORMAT, 1).add(MqttCodec.P_SERVER_KEEP_ALIVE, 600).add(MqttCodec.P_SESSION_EXPIRY, 4_000_000_000L)
            .add(MqttCodec.P_SUBSCRIPTION_ID, 200_000).add(MqttCodec.P_CONTENT_TYPE, "application/json").add(MqttCodec.P_CORRELATION_DATA, byteArrayOf(1, 2, 3))
            .add(MqttCodec.P_RESPONSE_TOPIC, null).user(listOf("a" to "1", "a" to "2", "ü" to "é")).build()
        val back = MqttReader(MqttWriter().props(props).u8(0x42).out.toByteArray()).let { r -> r.props().also { assertEquals(0x42, r.u8()); assertEquals(0, r.remaining) } }
        assertEquals(1, back.int(MqttCodec.P_PAYLOAD_FORMAT)); assertEquals(600, back.int(MqttCodec.P_SERVER_KEEP_ALIVE))
        assertEquals(4_000_000_000L, back.long(MqttCodec.P_SESSION_EXPIRY)); assertEquals(200_000, back.int(MqttCodec.P_SUBSCRIPTION_ID))
        assertEquals("application/json", back.string(MqttCodec.P_CONTENT_TYPE)); assertNull(back.string(MqttCodec.P_RESPONSE_TOPIC))
        assertEquals(listOf("a" to "1", "a" to "2", "ü" to "é"), back.userProperties)
        assertEquals(9, back.entries.size)
        assertEquals(0, MqttReader(MqttWriter().props(MqttProps.NONE).out.toByteArray()).props().entries.size)
    }

    @Test fun `malformed bodies are protocol errors not index errors`() {
        assertFailsWith<MqttProtocolException> { MqttReader(byteArrayOf(0, 5, 'a'.code.toByte())).str() }
        assertFailsWith<MqttProtocolException> { MqttReader(byteArrayOf(1)).u16() }
        assertFailsWith<MqttProtocolException> { MqttReader(byteArrayOf(9, 1)).props() }
        assertFailsWith<MqttProtocolException> { MqttReader(byteArrayOf(2, 0x7E, 0)).props() } // unknown property id
    }

    @Test fun `topic filters match like the specification examples`() {
        fun m(f: String, t: String) = MqttCodec.topicMatches(f, t)
        assertTrue(m("sport/tennis/player1/#", "sport/tennis/player1"))
        assertTrue(m("sport/tennis/player1/#", "sport/tennis/player1/ranking"))
        assertTrue(m("sport/tennis/player1/#", "sport/tennis/player1/score/wimbledon"))
        assertTrue(m("sport/#", "sport")); assertTrue(m("#", "a/b/c"))
        assertTrue(m("sport/tennis/+", "sport/tennis/player1")); assertFalse(m("sport/tennis/+", "sport/tennis/player1/ranking"))
        assertFalse(m("sport/+", "sport")); assertTrue(m("sport/+", "sport/"))
        assertTrue(m("+/+", "/finance")); assertTrue(m("/+", "/finance")); assertFalse(m("+", "/finance"))
        assertFalse(m("#", "\$SYS/broker")); assertFalse(m("+/monitor/Clients", "\$SYS/monitor/Clients")); assertTrue(m("\$SYS/#", "\$SYS/broker"))
        assertTrue(m("a/b", "a/b")); assertFalse(m("a/b", "a/B")); assertFalse(m("a/b", "a/b/c")); assertFalse(m("a/b/c", "a/b"))
    }

    @Test fun `invalid filters and publish topics are explained`() {
        assertNull(MqttCodec.filterProblem("a/+/b/#")); assertNull(MqttCodec.filterProblem("#")); assertNull(MqttCodec.filterProblem("+"))
        assertNotNull(MqttCodec.filterProblem("")); assertNotNull(MqttCodec.filterProblem("a/#/b")); assertNotNull(MqttCodec.filterProblem("a/b#")); assertNotNull(MqttCodec.filterProblem("a+/b"))
        assertNull(MqttCodec.topicProblem("a/b")); assertNotNull(MqttCodec.topicProblem("")); assertNotNull(MqttCodec.topicProblem("a/+")); assertNotNull(MqttCodec.topicProblem("a/#"))
    }

    @Test fun `urls map to transports and default ports`() {
        assertEquals(MqttEndpoint("mqtt", "broker.example", 1883, ""), MqttEndpoint.parse("mqtt://broker.example"))
        assertEquals(MqttEndpoint("mqtt", "127.0.0.1", 1884, ""), MqttEndpoint.parse("tcp://127.0.0.1:1884"))
        assertEquals(MqttEndpoint("mqtts", "b", 8883, ""), MqttEndpoint.parse("ssl://b"))
        assertEquals(MqttEndpoint("ws", "b", 80, "/mqtt"), MqttEndpoint.parse("ws://b"))
        assertEquals(MqttEndpoint("wss", "b", 8443, "/x?y=1"), MqttEndpoint.parse("wss://b:8443/x?y=1"))
        assertEquals("::1", MqttEndpoint.parse("mqtt://[::1]:1883").host)
        assertTrue(MqttEndpoint.parse("mqtts://b").tls && !MqttEndpoint.parse("mqtts://b").webSocket && MqttEndpoint.parse("wss://b").webSocket)
        for (bad in listOf("broker:1883", "http://b", "mqtt://", "mqtt:// spaces")) assertFailsWith<IllegalArgumentException>(bad) { MqttEndpoint.parse(bad) }
    }
}
