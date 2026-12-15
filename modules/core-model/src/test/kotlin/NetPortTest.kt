import lh.model.LhYaml
import lh.model.NetSpec
import lh.model.Request
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `net.port` is a number or an expression; old files with a numeric port read and write back unchanged. */
class NetPortTest {
    private fun decode(yaml: String): Request = LhYaml.decodeRequest(yaml)

    @Test fun anOldNumericPortIsReadAndWrittenBackAsANumber() {
        val r = decode("format: 1\nname: t\nprotocol: net\nnet:\n  host: h\n  port: 7001\n")
        assertEquals("7001", r.net!!.port)
        assertEquals(7001, r.net!!.portNumber)
        val text = LhYaml.encodeRequest(r)
        assertTrue(Regex("(?m)^  port: 7001$").containsMatchIn(text), text)
        assertEquals(r, decode(text))
    }

    @Test fun anExpressionIsKeptAsText() {
        val r = decode("format: 1\nname: t\nprotocol: net\nnet:\n  host: h\n  port: \"{{tcpPort}}\"\n")
        assertEquals("{{tcpPort}}", r.net!!.port)
        assertEquals(0, r.net!!.portNumber, "not a number until the variable is applied")
        val text = LhYaml.encodeRequest(r)
        assertTrue("{{tcpPort}}" in text, text)
        assertEquals(r, decode(text))
        assertEquals(8080, decode("format: 1\nname: t\nprotocol: net\nnet:\n  host: h\n  port: \"8080\"\n").net!!.portNumber)
    }

    @Test fun theIntConstructorStillWorksAndJsonRoundTrips() {
        val s = NetSpec(host = "h", port = 443)
        assertEquals("443", s.port)
        val json = kotlinx.serialization.json.Json
        val el = json.encodeToJsonElement(NetSpec.serializer(), s)
        assertEquals("443", (el as kotlinx.serialization.json.JsonObject)["port"].toString().trim('"'))
        assertEquals(s, json.decodeFromJsonElement(NetSpec.serializer(), el))
        assertEquals("{{p}}", json.decodeFromString(NetSpec.serializer(), """{"host":"h","port":"{{p}}"}""").port)
        assertEquals(9, json.decodeFromString(NetSpec.serializer(), """{"host":"h","port":9}""").portNumber)
    }
}
