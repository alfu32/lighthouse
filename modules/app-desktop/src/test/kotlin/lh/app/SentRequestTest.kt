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
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import java.net.InetSocketAddress
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The view model of the Request tab, and a real send through the controller and the HTTP engine against a local server. */
class SentRequestTest {
    private val secret = "tok-secret-0123456789"

    private fun ex(i: Int, status: Int?, masked: String, raw: String, path: String = "/x"): Exchange {
        val head = status?.let { ReceivedHead("HTTP/1.1", it, if (it == 302) "Found" else "OK", listOf("X-A" to "1")) }
        return Exchange(
        i,
        SentRequest("POST", "http://h:1$path?a=1", "HTTP/1.1", listOf("Host" to "h:1", "Authorization" to masked, "Content-Type" to "application/json"), """{"k":"$masked"}""".toByteArray(), 12),
        head,
        unmasked = Exchange(i, SentRequest("POST", "http://h:1$path?a=1", "HTTP/1.1", listOf("Host" to "h:1", "Authorization" to raw, "Content-Type" to "application/json"), """{"k":"$raw"}""".toByteArray(), 12), head),
    )
    }

    @Test fun rawHttpTextMaskedByDefaultAndRevealedOnDemand() {
        val v = SentRequestView(listOf(ex(1, 302, "****", "Bearer $secret"), ex(2, 200, "****", "Bearer $secret", "/y")))
        assertEquals(listOf("1: POST /x?a=1 → 302", "2: POST /y?a=1 → 200"), v.hopLabels())
        assertEquals(1, v.selected)
        val t = v.text()
        assertTrue(t.startsWith("POST /y?a=1 HTTP/1.1\nHost: h:1\nAuthorization: ****\nContent-Type: application/json\n\n{\"k\":\"****\"}\n\nHTTP/1.1 200 OK\nX-A: 1"), t)
        assertTrue(v.canReveal)
        v.reveal = true
        assertContains(v.text(), "Authorization: Bearer $secret"); assertContains(v.text(), "\"k\":\"Bearer $secret\"")
        v.selected = SentRequestView.ALL
        val all = v.text()
        assertContains(all, "### Exchange 1"); assertContains(all, "HTTP/1.1 302 Found"); assertContains(all, "### Exchange 2")
        v.reveal = false
        assertFalse(v.text().contains(secret))
        assertEquals(2, v.consoleLines().size)
        assertContains(v.consoleLines()[0], "302 Found")
    }

    @Test fun curlUsesTheSentValuesAndFollowsTheMaskingToggle() {
        val v = SentRequestView(listOf(ex(1, 200, "****", "Bearer $secret")))
        val masked = v.curl()
        assertContains(masked, "curl"); assertContains(masked, "http://h:1/x?a=1"); assertContains(masked, "Authorization: ****"); assertFalse(masked.contains(secret))
        assertFalse(masked.contains("Host:"))
        v.reveal = true
        assertContains(v.curl(), "Authorization: Bearer $secret")
    }

    @Test fun unsentRequestSaysSoWithTheReason() {
        val v = SentRequestView(emptyList(), "Could not resolve host: nope.invalid")
        assertFalse(v.sent)
        assertEquals("The request was not sent.\n\nReason: Could not resolve host: nope.invalid", v.text())
        val noResponse = SentRequestView(listOf(ex(1, null, "****", "x").let { it.copy(error = "timeout", unmasked = it.unmasked!!.copy(error = "timeout")) }))
        assertContains(noResponse.text(), "(no response received: timeout)")
    }

    private fun server(): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { e ->
            val b = e.requestBody.readBytes()
            e.responseHeaders.add("Content-Type", "text/plain")
            e.sendResponseHeaders(200, 2); e.responseBody.use { it.write("ok".toByteArray()) }; e.close()
        }
        start()
    }

    private fun AppController.tabFor(root: Path, request: Request): RequestTabModel {
        val saved = workspace.createRequest(root, "", request.name, "POST", request.http!!.url)
        workspace.saveRequest(root, saved.path, request.copy(name = saved.request.name))
        return openRequest(root, saved.path, preview = false)!!
    }

    private fun controller(): Pair<AppController, Path> {
        val c = newController(tempDir(), HttpEngine())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Sent")
        c.workspace.repo.saveConfig(root, c.workspace.collection(root)!!.loaded.config.copy(vars = listOf(KeyValue("tok", secret, secret = true)), auth = AuthSpec.Bearer("{{tok}}")))
        c.workspace.reload(root)
        return c to root
    }

    @Test fun aRealSendKeepsTheWireExchangeMaskedWithTheOriginalsOneToggleAway() {
        val srv = server()
        try {
            val (c, root) = controller()
            val tab = c.tabFor(root, Request(name = "p", http = HttpSpec("POST", "http://127.0.0.1:${srv.address.port}/x?a=1", body = Body.Text("application/json", """{"k":"{{tok}}"}"""))))
            runBlocking { c.send(tab).join() }
            val done = assertIs<ResponseState.Done>(tab.response.value)
            val v = SentRequestView(done.exchanges)
            assertContains(v.text(), "POST /x?a=1 HTTP/1.1")
            assertContains(v.text(), "Authorization: ****"); assertContains(v.text(), "Host: 127.0.0.1:${srv.address.port}")
            assertFalse(v.text().contains(secret))
            assertTrue(v.canReveal)
            v.reveal = true
            assertContains(v.text(), "Authorization: Bearer $secret"); assertContains(v.text(), "{\"k\":\"$secret\"}")
            assertTrue(SentRequestView(done.exchanges).consoleLines().single().contains("200 OK"))
            assertTrue(SentRequestView(done.exchanges).reveal.not(), "a new response starts masked")
        } finally { srv.stop(0) }
    }

    @Test fun aSendThatNeverLeftIsReportedAsNotSent() {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val (c, root) = controller()
        val tab = c.tabFor(root, Request(name = "p", http = HttpSpec("GET", "http://127.0.0.1:$port/x")))
        runBlocking { c.send(tab).join() }
        val failed = assertIs<ResponseState.Failed>(tab.response.value)
        assertTrue(failed.exchanges.isEmpty())
        assertContains(SentRequestView(failed.exchanges, failed.message).text(), "The request was not sent.")
    }
}
