package lh.report

import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.exec.Direction
import lh.exec.ExecEvent
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Streamed frames (WebSocket, SSE, gRPC, TCP/UDP, subscriptions) appear in every report format. */
class StreamMessagesTest {
    private fun collect(vararg events: ExecEvent) = runBlocking { ReportCollector.collect("stream", flowOf(*events, ExecEvent.Completed)) }
    private fun msg(d: Direction, s: String, at: Long = 1) = ExecEvent.Message(d, s.toByteArray(Charsets.UTF_8), at)
    private fun report(item: ItemResult) = RunReport("r", 0, listOf(item))

    @Test fun collectorKeepsFramesInOrderWithDirectionAndTotals() {
        val item = collect(msg(Direction.OUT, "ping", 1), msg(Direction.IN, "pong", 5), msg(Direction.IN, "pong2", 9))
        assertEquals(listOf("out" to "ping", "in" to "pong", "in" to "pong2"), item.messages.map { it.direction to it.data })
        assertEquals(2, item.messagesIn); assertEquals(1, item.messagesOut)
        assertEquals(listOf(1L, 5L, 9L), item.messages.map { it.atMs })
        assertTrue(item.messages.all { it.encoding == "text" && !it.truncated })
    }

    @Test fun binaryFramesAreBase64AndLongFramesAreTruncatedButSizedInFull() {
        val bin = byteArrayOf(0xff.toByte(), 0x00, 0x7f)
        val long = "x".repeat(StreamMessage.MAX_PAYLOAD_CHARS + 50)
        val item = collect(ExecEvent.Message(Direction.IN, bin, 1), msg(Direction.IN, long))
        val (b, t) = item.messages
        assertEquals("base64", b.encoding); assertEquals(java.util.Base64.getEncoder().encodeToString(bin), b.data); assertEquals(3, b.sizeBytes)
        assertTrue(t.truncated); assertEquals(StreamMessage.MAX_PAYLOAD_CHARS, t.data.length); assertEquals(long.length, t.sizeBytes)
    }

    @Test fun aChattyStreamKeepsAtMostMaxFramesButCountsAll() {
        val events = (1..StreamMessage.MAX_KEPT + 25).map { msg(Direction.IN, "m$it") }.toTypedArray()
        val item = collect(*events)
        assertEquals(StreamMessage.MAX_KEPT, item.messages.size)
        assertEquals(StreamMessage.MAX_KEPT + 25, item.messagesIn)
        assertEquals("m1", item.messages.first().data)
    }

    @Test fun jsonReportCarriesMessagesOnlyWhenThereAreSome() {
        val withFrames = Json.parseToJsonElement(JsonReporter().render(report(collect(msg(Direction.OUT, "a"), msg(Direction.IN, "b"))))).jsonObject["items"]!!.jsonArray.single().jsonObject
        assertEquals(1, withFrames["messagesIn"]!!.jsonPrimitive.content.toInt()); assertEquals(1, withFrames["messagesOut"]!!.jsonPrimitive.content.toInt())
        val m = withFrames["messages"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("out", "in"), m.map { it["direction"]!!.jsonPrimitive.content })
        assertEquals(setOf("direction", "atMs", "sizeBytes", "encoding", "data", "truncated"), m.first().keys)
        val none = Json.parseToJsonElement(JsonReporter().render(report(collect()))).jsonObject["items"]!!.jsonArray.single().jsonObject
        assertFalse("messages" in none, "request/response items keep their old shape")
    }

    @Test fun consoleShowsCountsAndAShortPreviewWithTheDirectionArrows() {
        val text = ConsoleReporter().render(report(collect(msg(Direction.OUT, "hi\nthere"), msg(Direction.IN, "x".repeat(300)))))
        assertTrue("1 message(s) received, 1 sent" in text, text)
        assertTrue("-> hi\\nthere" in text, text)
        assertTrue(text.lines().any { it.trim().startsWith("<- xxx") && it.trim().endsWith("...") && it.length < 130 }, text)
        val many = ConsoleReporter().render(report(collect(*(1..15).map { msg(Direction.IN, "m$it") }.toTypedArray())))
        assertTrue("... 5 more (see the json report)" in many, many)
    }

    @Test fun junitStaysWellFormedXmlWithHostileFrames() {
        val hostile = collect(msg(Direction.IN, "</system-out><x a=\"1\">&"), ExecEvent.Message(Direction.IN, byteArrayOf(0x00, 0x01, 0xff.toByte()), 2), msg(Direction.IN, "ctrl\u0000\u0008char"))
        val xml = JUnitReporter().render(report(hostile))
        DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))   // throws when malformed
        assertTrue("[message in +1ms" in xml, xml)
        assertTrue("base64" in xml)
    }

    @Test fun htmlEscapesFramesAndSummarisesThem() {
        val html = HtmlReporter().render(report(collect(msg(Direction.IN, "<script>alert(1)</script>"))))
        assertTrue("messages (1 in, 0 out)" in html)
        assertFalse("<script>alert(1)</script>" in html, "frame must be escaped")
        assertTrue("&lt;script&gt;" in html)
    }
}
