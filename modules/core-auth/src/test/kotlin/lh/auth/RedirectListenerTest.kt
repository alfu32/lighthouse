package lh.auth

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The browser's way back into the app: the loopback address, what the browser is shown, and the paste-back alternative. */
class RedirectListenerTest {
    private val http = HttpClient.newHttpClient()

    private fun get(url: String): Pair<Int, String> =
        http.send(HttpRequest.newBuilder(URI(url)).GET().build(), HttpResponse.BodyHandlers.ofString()).let { it.statusCode() to it.body() }

    /** The same listener reached by its 127.0.0.1 socket whatever name the redirect URI carries. */
    private fun onLoopback(redirectUri: String, query: String = ""): String {
        val u = URI(redirectUri)
        return "http://127.0.0.1:${u.port}${u.rawPath}$query"
    }

    @Test fun `default redirect URI is a free port on 127_0_0_1 with the path callback`() {
        LoopbackRedirectListener.start().use {
            val u = URI(it.redirectUri)
            assertEquals("127.0.0.1", u.host); assertEquals("/callback", u.path); assertTrue(u.port > 0)
        }
    }

    @Test fun `a fixed port and path are used as given`() {
        val free = LoopbackRedirectListener.start().use { URI(it.redirectUri).port }
        LoopbackRedirectListener.start(port = free, path = "/cb").use { assertEquals("http://127.0.0.1:$free/cb", it.redirectUri) }
    }

    @Test fun `localhost is put into the redirect URI as typed while the socket stays on loopback`() {
        LoopbackRedirectListener.start(host = "localhost").use {
            assertTrue(it.redirectUri.startsWith("http://localhost:"), it.redirectUri)
            assertEquals(200, get(onLoopback(it.redirectUri, "?code=c&state=s")).first)
        }
    }

    @Test fun `only loopback hosts are accepted`() {
        assertFailsWith<IllegalArgumentException> { LoopbackRedirectListener.start(host = "0.0.0.0") }
        assertFailsWith<IllegalArgumentException> { LoopbackRedirectListener.start(host = "192.0.2.1") }
    }

    @Test fun `a visit without a result does not end the wait`() = runBlocking {
        LoopbackRedirectListener.start(timeoutMs = 20_000).use {
            assertEquals(400, get(onLoopback(it.redirectUri)).first)
            assertEquals(404, get(onLoopback(it.redirectUri).replace("/callback", "/favicon.ico")).first)
            val (status, page) = get(onLoopback(it.redirectUri, "?code=abc&state=xyz"))
            assertEquals(200, status); assertTrue("Sign-in finished" in page, page)
            assertEquals(mapOf("code" to "abc", "state" to "xyz"), it.awaitCallback())
            assertTrue("Already handled" in get(onLoopback(it.redirectUri, "?code=again")).second)
        }
    }

    @Test fun `an error redirect shows the error and reaches the flow`() = runBlocking {
        LoopbackRedirectListener.start(timeoutMs = 20_000).use {
            val (status, page) = get(onLoopback(it.redirectUri, "?error=access_denied&error_description=nope&state=s"))
            assertEquals(200, status); assertTrue("Sign-in failed: access_denied" in page, page)
            assertEquals("access_denied", it.awaitCallback()["error"])
        }
    }

    @Test fun `no redirect within the time limit is a timeout error`() = runBlocking {
        LoopbackRedirectListener.start(timeoutMs = 150).use {
            assertEquals("timeout", assertFailsWith<OAuthException> { it.awaitCallback() }.error)
        }
    }

    @Test fun `a pasted URL wins when the browser never arrives`() = runBlocking {
        LoopbackRedirectListener.start(timeoutMs = 20_000).use { l ->
            val pasted = CompletableDeferred<String>()
            val src = EitherRedirectSource(l) { pasted.await() }
            assertEquals(l.redirectUri, src.redirectUri)
            pasted.complete("https://app.example.com/cb?code=pc&state=ps")
            assertEquals(mapOf("code" to "pc", "state" to "ps"), src.awaitCallback())
        }
    }

    @Test fun `the browser wins when nothing is pasted`() = runBlocking {
        LoopbackRedirectListener.start(timeoutMs = 20_000).use { l ->
            val src = EitherRedirectSource(l) { CompletableDeferred<String>().await() }
            get(onLoopback(l.redirectUri, "?code=bc&state=bs"))
            assertEquals("bc", src.awaitCallback()["code"])
        }
    }
}
