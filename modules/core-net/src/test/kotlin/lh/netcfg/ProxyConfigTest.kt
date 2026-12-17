package lh.netcfg

import com.sun.net.httpserver.HttpServer
import lh.net.*
import lh.script.quickjs.QuickJsScriptEngine
import lh.vars.InMemoryKeystore
import lh.vars.KeystoreKeyProvider
import lh.vars.SecretCipher
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxyConfigTest {
    private fun tmp() = Files.createTempDirectory("lh-proxy-test")
    private val cipher = SecretCipher(listOf(KeystoreKeyProvider(InMemoryKeystore())), iterations = 1000)

    @Test fun `settings round trip keeps passwords out of the yaml`() {
        val dir = tmp()
        val s = ProxySettings(ProxyMode.MANUAL, ProxyKind.SOCKS5, "proxy.corp", 1080, "alice", "s3cr3t-pw", listOf(".internal", "10.0.0.0/8"), pacSource = "http://x/p.pac", pacUser = "pu", pacPassword = "pac-secret-pw", pacDirectOnFailure = true, pacRefreshMinutes = 5)
        val store = ProxyConfigStore(dir, cipher)
        assertTrue(store.save(s))
        val yaml = Files.readString(dir.resolve("proxy.yaml"))
        assertFalse("s3cr3t-pw" in yaml); assertFalse("pac-secret-pw" in yaml); assertContains(yaml, "proxy.corp")
        assertFalse("s3cr3t-pw" in Files.readString(dir.resolve("proxy-secrets.json")))
        assertEquals(s, store.load())
    }
    @Test fun `without a cipher passwords are not written`() {
        val dir = tmp()
        val store = ProxyConfigStore(dir, null)
        assertFalse(store.save(ProxySettings(ProxyMode.MANUAL, host = "h", port = 1, user = "u", password = "pw")))
        assertFalse(Files.exists(dir.resolve("proxy-secrets.json"))); assertFalse("pw" in Files.readString(dir.resolve("proxy.yaml")).replace("proxy.yaml", ""))
        assertNull(store.load().password)
        assertTrue(store.save(ProxySettings(ProxyMode.NONE)))
    }
    @Test fun `missing or corrupt file gives the default`() {
        val dir = tmp()
        assertEquals(ProxyMode.SYSTEM, ProxyConfigStore(dir).load().mode)
        Files.writeString(dir.resolve("proxy.yaml"), "::: not yaml [")
        assertEquals(ProxyMode.SYSTEM, ProxyConfigStore(dir).load().mode)
    }

    // ---- PAC loading ----
    private class Pac(var body: String = "function FindProxyForURL(u,h){ return 'PROXY p1:80'; }", var status: Int = 200, var bigBody: ByteArray? = null) : AutoCloseable {
        val hits = java.util.concurrent.atomic.AtomicInteger()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).also { s ->
            s.createContext("/") { ex ->
                hits.incrementAndGet()
                val b = bigBody ?: body.toByteArray(); ex.sendResponseHeaders(status, b.size.toLong()); ex.responseBody.use { it.write(b) }
            }; s.start()
        }
        val url get() = "http://127.0.0.1:${server.address.port}/wpad.dat"
        override fun close() = server.stop(0)
    }
    private fun engine() = run { assumeTrue(QuickJsScriptEngine.isAvailable()); PacScriptTest.engine }

    @Test fun `PAC fetched over http is cached and reloaded`() = Pac().use { pac ->
        var now = 0L
        val p = PacProvider(pac.url, { engine() }, DefaultPacFetcher(), { null }, refreshMinutes = 10, clock = { now })
        assertEquals("PROXY p1:80", p.findProxyForUrl("http://a/", "a").getOrThrow()); p.findProxyForUrl("http://b/", "b")
        assertEquals(1, pac.hits.get())
        pac.body = "function FindProxyForURL(u,h){ return 'PROXY p2:80'; }"
        assertEquals("PROXY p1:80", p.findProxyForUrl("http://a/", "a").getOrThrow()) // cached
        p.reload(); assertEquals("PROXY p2:80", p.findProxyForUrl("http://a/", "a").getOrThrow())
        now += 11 * 60_000; pac.body = "function FindProxyForURL(u,h){ return 'DIRECT'; }"
        assertEquals("DIRECT", p.findProxyForUrl("http://a/", "a").getOrThrow()) // refresh interval elapsed
    }
    @Test fun `PAC size cap and http errors`() = Pac().use { pac ->
        pac.bigBody = ByteArray(DefaultPacFetcher.MAX_BYTES + 10) { 'a'.code.toByte() }
        val r = PacProvider(pac.url, { engine() }, DefaultPacFetcher(), { null }).findProxyForUrl("http://a/", "a")
        assertContains(r.exceptionOrNull()!!.message!!, "larger than")
        pac.bigBody = null; pac.status = 404
        assertContains(PacProvider(pac.url, { engine() }, DefaultPacFetcher()).findProxyForUrl("http://a/", "a").exceptionOrNull()!!.message!!, "404")
    }
    @Test fun `failed refresh keeps the previous script`() {
        var fail = false; var now = 0L
        val p = PacProvider("x", { engine() }, { if (fail) error("net down") else "function FindProxyForURL(u,h){ return 'PROXY k:1'; }" }, { null }, 1, { now })
        assertEquals("PROXY k:1", p.findProxyForUrl("http://a/", "a").getOrThrow())
        fail = true; now += 5 * 60_000
        assertEquals("PROXY k:1", p.findProxyForUrl("http://a/", "a").getOrThrow()); assertContains(p.status, "net down")
    }
    @Test fun `PAC local file`() {
        val f = Files.createTempFile("lh", ".pac"); Files.writeString(f, "function FindProxyForURL(u,h){ return 'SOCKS5 s:1080'; }")
        assertEquals("SOCKS5 s:1080", PacProvider(f.toString(), { engine() }).findProxyForUrl("http://a/", "a").getOrThrow())
        assertContains(PacProvider(f.resolveSibling("nope.pac").toString(), { engine() }).findProxyForUrl("http://a/", "a").exceptionOrNull()!!.message!!, "not found")
    }

    @Test fun `manager builds a PAC resolver end to end with the failure policy`() {
        val m = ProxyManager({ null }, { emptyList() }, { engine() }, { "function FindProxyForURL(u,h){ return shExpMatch(h,'*.corp') ? 'PROXY gw:3128; DIRECT' : 'DIRECT'; }" }, { null })
        val r = m.resolverFor(ProxySettings(ProxyMode.PAC, pacSource = "ignored", pacUser = "u", pacPassword = "p"))
        val d = r.resolve(ProxyTarget("https", "x.corp", 443))
        assertEquals(2, d.routes.size); assertEquals("HTTP proxy gw:3128", d.first.label)
        assertEquals(ProxyRoute.Direct, r.resolve(ProxyTarget("https", "x.com", 443)).first)
        val bad = ProxyManager({ null }, { emptyList() }, { engine() }, { error("unreachable") }, { null })
        assertFailsWith<ProxyResolutionException> { bad.resolverFor(ProxySettings(ProxyMode.PAC, pacSource = "z")).resolve(ProxyTarget("http", "a", 80)) }
        assertEquals(ProxyRoute.Direct, bad.resolverFor(ProxySettings(ProxyMode.PAC, pacSource = "z", pacDirectOnFailure = true)).resolve(ProxyTarget("http", "a", 80)).first)
    }
}
