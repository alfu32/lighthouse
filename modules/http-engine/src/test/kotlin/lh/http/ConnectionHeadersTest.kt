package lh.http

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionHeadersTest {
    private fun hs(vararg p: Pair<String, String>) = p.toList()

    @Test fun `framing headers are dropped with a note unless Content-Length equals the body`() {
        val p = ConnectionHeaders.prepare(hs("Content-Length" to "3", "Transfer-Encoding" to "chunked", "X-A" to "1"), 5)
        assertEquals(hs("X-A" to "1"), p.headers)
        assertEquals(2, p.notes.size)
        assertEquals("Content-Length: 3 was not sent: the client sets it from the request body.", p.notes[0])
        val same = ConnectionHeaders.prepare(hs("content-length" to " 5 "), 5)
        assertTrue(same.headers.isEmpty()); assertTrue(same.notes.isEmpty())
        assertEquals(1, ConnectionHeaders.prepare(hs("Content-Length" to "5"), null).notes.size)
    }

    @Test fun `connection headers stay for the library, HTTP 1 only notes a Host override`() {
        val typed = hs("Connection" to " keep-alive ", "Keep-Alive" to "timeout=5", "Host" to "other.example", "TE" to "trailers")
        val p = ConnectionHeaders.prepare(typed, 0)
        assertEquals(typed, p.headers)
        assertTrue(p.notes.isEmpty())
        val n = ConnectionHeaders.http1Notes(typed, "127.0.0.1:80")
        assertEquals(1, n.size); assertTrue(n[0].startsWith("Host: other.example replaces the Host of the URL"))
        assertTrue(ConnectionHeaders.http1Notes(hs("Host" to "127.0.0.1:80"), "127.0.0.1:80").isEmpty())
    }

    @Test fun `HTTP 2 notes and wire headers`() {
        val typed = hs("Connection" to "keep-alive", "Keep-Alive" to "timeout=5", "Upgrade" to "websocket", "Proxy-Connection" to "keep-alive", "TE" to "gzip", "X-A" to "1")
        val notes = ConnectionHeaders.http2Notes(typed, "h")
        assertEquals("Connection: keep-alive was not sent: HTTP/2 has no connection headers.", notes[0])
        assertEquals(5, notes.size)
        assertEquals(hs("X-A" to "1"), ConnectionHeaders.forHttp2(typed))
        assertEquals(hs("TE" to "trailers"), ConnectionHeaders.forHttp2(hs("TE" to "trailers", "Connection" to "close")))
        assertTrue(ConnectionHeaders.http2Notes(hs("TE" to "Trailers"), "h").isEmpty())
        assertTrue(ConnectionHeaders.http2Notes(hs("Host" to "o.example"), "h").single().startsWith("Host: o.example is sent as the :authority"))
    }

    @Test fun `hints exist for managed names only`() {
        for (n in listOf("Content-Length", "transfer-encoding", "Connection", "Keep-Alive", "Host", "TE", "Upgrade", "Proxy-Connection", "Accept-Encoding", "Expect")) assertNotNull(ConnectionHeaders.hint(n), n)
        assertNull(ConnectionHeaders.hint("X-Custom")); assertNull(ConnectionHeaders.hint("Accept"))
        assertTrue(ConnectionHeaders.isManaged(" Host ")); assertTrue(!ConnectionHeaders.isManaged("Accept-Encoding"))
    }
}
