package lh.app

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseState
import lh.app.vm.SentRequestView
import lh.exec.Exchange
import lh.exec.ReceivedHead
import lh.exec.SentRequest
import lh.http.HttpEngine
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import java.net.InetSocketAddress
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The Request tab's notes about dropped headers and the script lines of the Console tab, through a real send to 127.0.0.1. */
class ConsoleAndNotesTest {
    private fun server(): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { e -> e.requestBody.readBytes(); e.sendResponseHeaders(200, 2); e.responseBody.use { it.write("ok".toByteArray()) }; e.close() }
        start()
    }

    private fun open(c: AppController, root: Path, r: Request): RequestTabModel {
        val saved = c.workspace.createRequest(root, "", r.name, r.http?.method ?: "GET", r.http?.url.orEmpty())
        c.workspace.saveRequest(root, saved.path, r.copy(name = saved.request.name))
        return c.openRequest(root, saved.path, preview = false)!!
    }

    @Test fun theRequestTabSaysWhichTypedHeadersWereNotSent() {
        val srv = server()
        try {
            val c = newController(tempDir(), HttpEngine())
            val root = tempDir("col-"); c.workspace.createCollection(root, "Notes")
            val tab = open(c, root, Request(name = "n", http = HttpSpec("GET", "http://127.0.0.1:${srv.address.port}/x", headers = listOf(KeyValue("Content-Length", "10"), KeyValue("Connection", "close"), KeyValue("X-Mine", "1")))))
            runBlocking { c.send(tab).join() }
            val done = assertIs<ResponseState.Done>(tab.response.value)
            val v = SentRequestView(done.exchanges)
            assertContains(v.text(), "# Note: Content-Length: 10 was not sent: the client sets it from the request body.")
            assertContains(v.text(), "Connection: close"); assertContains(v.text(), "X-Mine: 1")
            assertFalse(v.text().substringBefore("# Note").contains("Content-Length"), "the sent headers are those on the wire")
            assertTrue(v.consoleLines().any { it.trim().startsWith("note: Content-Length: 10 was not sent") }, v.consoleLines().toString())
            c.close()
        } finally { srv.stop(0) }
    }

    @Test fun notesAreShownInTheSentRequestText() {
        val x = Exchange(1, SentRequest("GET", "https://h/x", "HTTP/2", listOf("Host" to "h")), ReceivedHead("HTTP/2", 200, "", emptyList()), notes = listOf("Connection: keep-alive was not sent: HTTP/2 has no connection headers."))
        assertTrue(SentRequestView(listOf(x)).text().endsWith("HTTP/2 200\n\n# Note: Connection: keep-alive was not sent: HTTP/2 has no connection headers."), SentRequestView(listOf(x)).text())
    }

    @Test fun scriptConsoleLinesCarryLevelAndSourceAndStartOverOnTheNextSend() {
        val srv = server()
        try {
            val c = newController(tempDir(), HttpEngine())
            val root = tempDir("col-"); c.workspace.createCollection(root, "Console"); c.trust(root)
            val tab = open(c, root, Request(name = "s", http = HttpSpec("GET", "http://127.0.0.1:${srv.address.port}/x"),
                scripts = Scripts(post = "console.log({a: 1}, 'x'); console.warn('careful %s', 'now')", tests = "console.error('bad')")))
            runBlocking { c.send(tab).join() }
            val first = assertIs<ResponseState.Done>(tab.response.value).view.logs
            assertContains(first, "[console] post-response (request) {\"a\":1} x")
            assertContains(first, "[console] post-response (request) [warn] careful now")
            assertContains(first, "[console] tests (request) [error] bad")
            runBlocking { c.send(tab).join() }
            val second = assertIs<ResponseState.Done>(tab.response.value).view.logs
            assertEquals(3, second.count { it.startsWith("[console] ") }, "one send's lines only: $second")
            c.close()
        } finally { srv.stop(0) }
    }
}
