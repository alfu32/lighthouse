package lh.auth

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.net.*
import lh.nettest.FakeHttpProxy
import lh.nettest.FakeSocks5
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** OAuth/OIDC token and discovery calls follow the app-wide proxy settings (FR-PROXY-05). */
class ProxyTokenHttpTest {
    private val lo = InetAddress.getByName("127.0.0.1")
    @AfterTest fun reset() { ProxyContext.install(ProxyResolver(ProxySettings.SYSTEM, env = { null })) }

    private fun idp(block: (Int, java.util.concurrent.CopyOnWriteArrayList<String?>) -> Unit) {
        val auth = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val s = HttpServer.create(InetSocketAddress(lo, 0), 0)
        s.createContext("/token") { ex -> auth += ex.requestHeaders.getFirst("Proxy-Authorization"); val b = """{"access_token":"t"}""".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) } }
        s.start()
        try { block(s.address.port, auth) } finally { s.stop(0) }
    }
    private fun post(port: Int) = runBlocking { JdkTokenHttp().send(TokenHttpRequest("POST", "http://idp.test:$port/token", listOf("Content-Type" to "application/x-www-form-urlencoded"), "grant_type=client_credentials")) }

    @Test fun `token call through an authenticated HTTP proxy, login never reaches the IdP`() = idp { port, originAuth ->
        FakeHttpProxy(InetSocketAddress(lo, port), "oa" to "pw").use { proxy ->
            ProxyContext.install(ProxyResolver(ProxySettings(ProxyMode.MANUAL, ProxyKind.HTTP, "127.0.0.1", proxy.port, "oa", "pw"), env = { null }, os = { emptyList() }))
            val r = post(port)
            assertEquals(200, r.status); assertTrue("access_token" in r.body)
            assertEquals("idp.test:$port", proxy.targets.first())
            assertEquals(listOf<String?>(null), originAuth.toList())
        }
    }

    @Test fun `SOCKS proxy is a clear error for the JDK client instead of a direct connection`() = idp { port, originAuth ->
        FakeSocks5(InetSocketAddress(lo, port), null).use { socks ->
            ProxyContext.install(ProxyResolver(ProxySettings(ProxyMode.MANUAL, ProxyKind.SOCKS5, "127.0.0.1", socks.port), env = { null }, os = { emptyList() }))
            val e = kotlin.test.assertFailsWith<ProxyException> { post(port) }
            assertTrue("only use HTTP proxies" in e.message!!, e.message)
            assertTrue(originAuth.isEmpty() && socks.addressTypes.isEmpty())
        }
    }
}
