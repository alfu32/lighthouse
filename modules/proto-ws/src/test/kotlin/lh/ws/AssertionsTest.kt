package lh.ws

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import lh.exec.Direction
import lh.exec.ExecEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssertionsTest {
    private fun msg(text: String, dir: Direction = Direction.IN) = ExecEvent.Message(dir, text.toByteArray(), 0)

    @Test fun `passes when enough messages match and skips the others`() = runTest {
        val sa = StreamAssertions(flow { emit(msg("a1")); emit(msg("b")); emit(msg("a2")); emit(msg("a3")) })
        val r = sa.expect(2, 1000, MessageMatcher.regex("^a\\d"))
        assertTrue(r.passed, r.message)
        assertEquals(listOf("a1", "a2"), r.matchedText)
        assertEquals(1, r.skipped)
        // continues where the previous call stopped
        val r2 = sa.expect(1, 1000, MessageMatcher.contains("a3"))
        assertTrue(r2.passed)
        sa.close()
    }

    @Test fun `fails on timeout with counts in the message`() = runTest {
        val sa = StreamAssertions(flow { emit(msg("x")); delay(10_000) })
        val r = sa.expect(2, 150, MessageMatcher.equalTo("x"))
        assertFalse(r.passed)
        assertTrue("within 150ms" in r.message && "received 1" in r.message, r.message)
        assertFailsWith<AssertionError> { r.orThrow() }
        val tr = r.toTestResult("two x")
        assertFalse(tr.passed); assertEquals("two x", tr.name)
        sa.close()
    }

    @Test fun `fails promptly when the stream ends`() = runTest {
        val sa = StreamAssertions(flow { emit(msg("only")) })
        val t0 = System.nanoTime()
        val r = sa.expect(3, 10_000)
        assertFalse(r.passed)
        assertTrue("stream ended" in r.message, r.message)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 3000)
        sa.close()
    }

    @Test fun `ignores the other direction`() = runTest {
        val sa = StreamAssertions(flow { emit(msg("out", Direction.OUT)); emit(msg("in")) })
        val r = sa.expect(1, 1000)
        assertEquals(listOf("in"), r.matchedText)
        sa.close()
        val sb = StreamAssertions(flow { emit(msg("out", Direction.OUT)); emit(msg("in")) }, Direction.OUT)
        assertEquals(listOf("out"), sb.expect(1, 1000).matchedText)
        sb.close()
    }

    @Test fun `expectNone detects an unexpected message`() = runTest {
        val sa = StreamAssertions(flow { emit(msg("ok")); delay(50); emit(msg("ERROR boom")); delay(10_000) })
        assertTrue(sa.expectNone(30, MessageMatcher.contains("ERROR")).passed)
        val r = sa.expectNone(1000, MessageMatcher.contains("ERROR"))
        assertFalse(r.passed); assertTrue("ERROR boom" in r.message)
        sa.close()
    }

    @Test fun `binary matcher and zero count`() = runTest {
        val sa = StreamAssertions(flow { emit(ExecEvent.Message(Direction.IN, byteArrayOf(1, 2), 0)) })
        assertTrue(sa.expect(1, 1000, MessageMatcher.bytes(byteArrayOf(1, 2))).passed)
        assertTrue(sa.expect(0, 10).passed)
        sa.close()
    }

    @Test fun `works on a live session`() = runTest {
        withServer { s ->
            s.enqueueWs(EchoListener())
            val ws = WebSocketSession(spec(s.wsUrl()))
            val sa = StreamAssertions(ws)
            ws.connect()
            repeat(3) { ws.sendText("n$it") }
            val r = sa.expect(3, 5000, MessageMatcher.regex("echo:n\\d"))
            assertTrue(r.passed, r.message)
            assertEquals(listOf("echo:n0", "echo:n1", "echo:n2"), r.matchedText)
            assertFalse(sa.expect(1, 100).passed)
            sa.close(); ws.close()
        }
    }
}
