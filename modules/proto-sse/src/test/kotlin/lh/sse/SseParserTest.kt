package lh.sse

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SseParserTest {
    private fun events(items: List<SseItem>) = items.filterIsInstance<SseItem.Event>().map { it.event }

    @Test fun simpleEvent() {
        val e = events(SseParser().feed("data: hello\n\n")).single()
        assertEquals("message", e.type); assertEquals("hello", e.data); assertNull(e.id); assertEquals(1, e.seq)
    }

    @Test fun multiLineDataJoinedWithLf() {
        assertEquals("a\nb\n\nd", events(SseParser().feed("data: a\ndata: b\ndata:\ndata: d\n\n")).single().data)
    }

    @Test fun emptyDataLineStillDispatches() {
        assertEquals("", events(SseParser().feed("data\n\n")).single().data)
        assertEquals("", events(SseParser().feed("data:\n\n")).single().data)
    }

    @Test fun onlyOneLeadingSpaceStripped() {
        assertEquals("  x", events(SseParser().feed("data:   x\n\n")).single().data)
        assertEquals("x", events(SseParser().feed("data:x\n\n")).single().data)
    }

    @Test fun eventTypeAppliesToOneEventOnly() {
        val es = events(SseParser().feed("event: update\ndata: 1\n\ndata: 2\n\n"))
        assertEquals(listOf("update", "message"), es.map { it.type })
    }

    @Test fun idPersistsAcrossEventsAndCanReset() {
        val p = SseParser()
        val es = events(p.feed("id: 7\ndata: a\n\ndata: b\n\nid\ndata: c\n\n"))
        assertEquals(listOf("7", "7", ""), es.map { it.id })
        assertEquals("", p.lastEventId)
    }

    @Test fun idWithNulIsIgnored() {
        val es = events(SseParser().feed("id: a\u0000b\ndata: x\n\n"))
        assertNull(es.single().id)
    }

    @Test fun idOnlyBlockUpdatesLastEventIdWithoutDispatch() {
        val p = SseParser()
        assertEquals(0, events(p.feed("id: 9\n\n")).size)
        assertEquals("9", p.lastEventId)
    }

    @Test fun blockWithoutDataDoesNotDispatchAndClearsType() {
        val es = events(SseParser().feed("event: x\n\ndata: y\n\n"))
        assertEquals("message", es.single().type)
    }

    @Test fun retryValidAndInvalid() {
        val p = SseParser()
        val items = p.feed("retry: 1500\nretry: abc\nretry: 12x\nretry:\n\n")
        assertEquals(listOf(1500L), items.filterIsInstance<SseItem.Retry>().map { it.ms })
        assertEquals(1500L, p.retryMs)
    }

    @Test fun commentsReported() {
        val items = SseParser().feed(": ping\n:no-space\ndata: x\n\n")
        assertEquals(listOf("ping", "no-space"), items.filterIsInstance<SseItem.Comment>().map { it.text })
        assertEquals(1, events(items).size)
    }

    @Test fun unknownFieldsIgnored() {
        assertEquals("v", events(SseParser().feed("foo: bar\nbaz\ndata: v\n\n")).single().data)
    }

    @Test fun bomStrippedAtStartOnly() {
        assertEquals("a", events(SseParser().feed("\uFEFFdata: a\n\n")).single().data)
        val p = SseParser()
        p.feed("data: a\n\n")
        // a BOM in the middle of a stream is data, not stripped
        assertEquals("\uFEFFb", events(p.feed("data: \uFEFFb\n\n")).single().data)
    }

    @Test fun bomSplitAcrossChunks() {
        val p = SseParser()
        val bytes = "\uFEFFdata: z\n\n".toByteArray()
        val items = ArrayList<SseItem>()
        for (b in bytes) items += p.feed(byteArrayOf(b))
        assertEquals("z", events(items).single().data)
    }

    @Test fun lineEndingsCrLfLfCr() {
        for (nl in listOf("\n", "\r\n", "\r")) {
            val es = events(SseParser().feed("event: t${nl}data: a${nl}data: b$nl$nl"))
            assertEquals("a\nb", es.single().data, "newline ${nl.replace("\r", "\\r").replace("\n", "\\n")}")
            assertEquals("t", es.single().type)
        }
    }

    @Test fun mixedLineEndingsInOneStream() {
        val es = events(SseParser().feed("data: 1\r\n\r\ndata: 2\n\ndata: 3\r\rdata: 4\r\n\n"))
        assertEquals(listOf("1", "2", "3", "4"), es.map { it.data })
    }

    @Test fun crlfSplitBetweenChunksIsOneBreak() {
        val p = SseParser()
        val items = p.feed("data: a\r") + p.feed("\ndata: b\r\n\r") + p.feed("\n")
        // "data: a\r\n" then "data: b\r\n" then "\r\n" blank => one event "a\nb"
        assertEquals(listOf("a\nb"), events(items).map { it.data })
    }

    @Test fun everyPossibleSingleByteSplitYieldsSameEvents() {
        val text = "\uFEFF: hi\r\nevent: u\r\nid: 5\r\ndata: héllo ✓ 😀\r\ndata: second\r\n\r\ndata: x\n\nretry: 20\n\n"
        val bytes = text.toByteArray(Charsets.UTF_8)
        val expected = events(SseParser().feed(bytes)).map { Triple(it.type, it.data, it.id) }
        // 1 byte at a time
        val p = SseParser(); val one = ArrayList<SseItem>()
        for (b in bytes) one += p.feed(byteArrayOf(b))
        assertEquals(expected, events(one).map { Triple(it.type, it.data, it.id) })
        // every two-way split
        for (i in 1 until bytes.size) {
            val q = SseParser()
            val items = q.feed(bytes, 0, i) + q.feed(bytes, i, bytes.size - i)
            assertEquals(expected, events(items).map { Triple(it.type, it.data, it.id) }, "split at $i")
        }
        assertEquals(listOf(Triple("u", "héllo ✓ 😀\nsecond", "5"), Triple("message", "x", "5")), expected)
    }

    @Test fun multiByteSequenceSplitMidCharacter() {
        val bytes = "data: 😀\n\n".toByteArray(Charsets.UTF_8)   // 4-byte code point
        val p = SseParser()
        val items = p.feed(bytes, 0, 8) + p.feed(bytes, 8, bytes.size - 8)
        assertEquals("😀", events(items).single().data)
    }

    @Test fun invalidUtf8ReplacedNotFatal() {
        val p = SseParser()
        val items = p.feed(byteArrayOf('d'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte(), ':'.code.toByte(), 0xFF.toByte(), '\n'.code.toByte(), '\n'.code.toByte()))
        assertEquals("\uFFFD", events(items).single().data)
    }

    @Test fun incompleteTrailingEventNotDispatched() {
        assertEquals(0, events(SseParser().feed("data: unfinished\n")).size)
    }

    @Test fun sequenceNumbersIncreaseAcrossReset() {
        val p = SseParser()
        assertEquals(1, events(p.feed("id: 1\ndata: a\n\n")).single().seq)
        p.reset()
        assertEquals("1", p.lastEventId)
        assertEquals(2, events(p.feed("data: b\n\n")).single().seq)
        assertEquals("1", events(SseParser().apply { seedLastEventId("1") }.feed("data: z\n\n")).single().id)
    }

    @Test fun resetDropsPartialEventButKeepsRetry() {
        val p = SseParser()
        p.feed("retry: 77\ndata: partial\n")
        p.reset()
        assertEquals(0, events(p.feed("\n")).size)
        assertEquals(77L, p.retryMs)
    }

    @Test fun oversizedEventRejected() {
        val p = SseParser(maxEventChars = 100)
        assertThrows(SseProtocolException::class.java) { p.feed("data: " + "x".repeat(200) + "\n\n") }
    }

    @Test fun atMsUsesClock() {
        var t = 0L
        val p = SseParser(clock = { t })
        t = 42
        assertEquals(42L, events(p.feed("data: a\n\n")).single().atMs)
    }
}
