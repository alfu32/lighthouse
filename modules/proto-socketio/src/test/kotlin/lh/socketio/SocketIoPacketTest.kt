package lh.socketio

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class SocketIoPacketTest {
    private fun j(s: String) = Json.parseToJsonElement(s)

    @Test fun `packets encode exactly like the protocol examples`() {
        assertEquals("0", SocketIoPacket(SocketIoPacket.CONNECT).encode())
        assertEquals("""0/admin,{"token":"123"}""", SocketIoPacket(SocketIoPacket.CONNECT, "/admin", j("""{"token":"123"}""")).encode())
        assertEquals("1/admin,", SocketIoPacket(SocketIoPacket.DISCONNECT, "/admin").encode())
        assertEquals("""2["hello",1]""", SocketIoPacket(SocketIoPacket.EVENT, "/", j("""["hello",1]""")).encode())
        assertEquals("""2/admin,456["project:delete",123]""", SocketIoPacket(SocketIoPacket.EVENT, "/admin", j("""["project:delete",123]"""), 456).encode())
        assertEquals("""3/admin,456[]""", SocketIoPacket(SocketIoPacket.ACK, "/admin", j("[]"), 456).encode())
        assertEquals("""51-["hello",{"_placeholder":true,"num":0}]""", SocketIoPacket(SocketIoPacket.BINARY_EVENT, "/", j("""["hello",{"_placeholder":true,"num":0}]"""), null, 1).encode())
        assertEquals("""61-/admin,456[{"_placeholder":true,"num":0}]""", SocketIoPacket(SocketIoPacket.BINARY_ACK, "/admin", j("""[{"_placeholder":true,"num":0}]"""), 456, 1).encode())
    }

    @Test fun `every example decodes back to the same packet`() {
        for (text in listOf("0", """0/admin,{"sid":"x"}""", "1/admin,", """2["hello",1]""", """2/admin,456["project:delete",123]""", "3/admin,456[]", """312["a",{"b":[1,2]}]""",
            """4{"message":"Not authorized"}""", """4/admin,{"message":"no"}""", """51-["hello",{"_placeholder":true,"num":0}]""", """52-/admin,9["f",{"_placeholder":true,"num":0},{"_placeholder":true,"num":1}]""",
            """61-/admin,456[{"_placeholder":true,"num":0}]""")) assertEquals(text, SocketIoPacket.decode(text).encode(), text)
        val p = SocketIoPacket.decode("""2/admin,456["project:delete",123]""")
        assertEquals("/admin", p.namespace); assertEquals(456, p.id); assertEquals(SocketIoPacket.EVENT, p.type)
        assertEquals("/chat", SocketIoPacket.decode("1/chat").namespace)
        assertNull(SocketIoPacket.decode("""2["12"]""").id)
    }

    @Test fun `malformed packets are protocol errors`() {
        for (bad in listOf("", "9", "x", "2", "2[]", "2[1]", """2{"a":1}""", "2[oops", "5-[\"a\"]", "5x-[\"a\"]", "3[]", "312", "299999999999999[\"a\"]", "59999-[\"a\"]"))
            assertFailsWith<SocketIoProtocolException>(bad) { SocketIoPacket.decode(bad) }
    }

    @Test fun `binary placeholders are inlined as base64 wherever they are nested`() {
        val data = j("""["up",{"file":{"_placeholder":true,"num":1},"n":1},[{"_placeholder":true,"num":0}],{"_placeholder":true,"num":5},{"num":0}]""")
        val out = SocketIoPacket.inline(data, listOf(byteArrayOf(1, 2, 3), byteArrayOf(-1)))
        assertEquals("""["up",{"file":"base64:/w==","n":1},["base64:AQID"],null,{"num":0}]""", out.toString())
    }

    @Test fun `request file arguments accept arrays single values and plain text`() {
        assertEquals(emptyList(), SocketIoPacket.parseArgs("  "))
        assertEquals(listOf(JsonPrimitive("hi"), j("""{"a":1}"""), JsonPrimitive(2), JsonNull), SocketIoPacket.parseArgs("""["hi",{"a":1},2,null]"""))
        assertEquals(listOf(j("""{"a":[1]}""")), SocketIoPacket.parseArgs("""{"a":[1]}"""))
        assertEquals(listOf(JsonPrimitive("quoted")), SocketIoPacket.parseArgs("\"quoted\""))
        assertEquals(listOf(JsonPrimitive(42)), SocketIoPacket.parseArgs("42"))
        assertEquals(listOf(JsonPrimitive(true)), SocketIoPacket.parseArgs("true"))
        assertEquals(listOf(JsonPrimitive("hello world")), SocketIoPacket.parseArgs("hello world"))
        assertEquals(listOf(JsonPrimitive("[not json")), SocketIoPacket.parseArgs("[not json"))
        assertEquals(listOf(JsonPrimitive("12abc")), SocketIoPacket.parseArgs("12abc"))
        assertEquals(listOf(j("[]")), SocketIoPacket.parseArgs("[[]]"))
    }
}
