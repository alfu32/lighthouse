package lh.netcfg

import lh.net.*
import lh.script.quickjs.QuickJsScriptEngine
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** System mode with the PAC address of the system settings: detection and fetching are replaced by fakes, the script runs in QuickJS. */
class SystemPacManagerTest {
    private val https = ProxyTarget("https", "x.corp", 443)
    private var now = 1_000_000L
    private var detects = 0
    private var fetches = 0
    private var info = SystemPacInfo("http://pac.test/proxy.pac", "GNOME settings")
    private var script: String? = "function FindProxyForURL(u,h){ return 'PROXY gw:3128; DIRECT'; }"
    private val osProxy = OsProxyLookup { listOf(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress.createUnresolved("os.proxy", 8080))) }

    private fun manager(os: OsProxyLookup = OsProxyLookup { emptyList() }, env: EnvLookup = EnvLookup { null }): ProxyManager {
        assumeTrue(QuickJsScriptEngine.isAvailable())
        return ProxyManager(env, os, { PacScriptTest.engine }, { fetches++; script ?: throw java.io.IOException("connection refused") }, { null }, {},
            { detects++; info }, { now })
    }
    private fun ProxyManager.system(vararg noProxy: String) = resolverFor(ProxySettings(ProxyMode.SYSTEM, noProxy = noProxy.toList()))

    @Test fun `the system script is served by the fetcher and decides before the OS selector and the environment`() {
        val d = manager(osProxy, EnvLookup { if (it == "HTTPS_PROXY") "http://env:1" else null }).system().resolve(https)
        assertEquals("HTTP proxy gw:3128", d.first.label)
        assertContains(d.reason, "system PAC script http://pac.test/proxy.pac (GNOME settings)")
        assertEquals(1, fetches)
    }

    @Test fun `a script that cannot be loaded falls through with a note and is not fetched again for 60 seconds`() {
        script = null
        val r = manager(osProxy).system()
        val d1 = r.resolve(https)
        assertEquals("os.proxy", (d1.first as ProxyRoute.Via).proxy.host)
        assertTrue(d1.reason.startsWith("system PAC script failed ("), d1.reason); assertContains(d1.reason, "connection refused")
        now += 30_000; r.resolve(https); r.resolve(ProxyTarget("http", "y.corp", 80))
        assertEquals(1, fetches, "negative cache")
        now += 31_000
        script = "function FindProxyForURL(u,h){ return 'DIRECT'; }"
        assertEquals(ProxyRoute.Direct, r.resolve(https).first)
        assertEquals(2, fetches, "retried after the cache expired")
    }

    @Test fun `a script error or an unusable result falls through with a note`() {
        script = "function FindProxyForURL(u,h){ throw new Error('bad script'); }"
        val d = manager(osProxy).system().resolve(https)
        assertEquals("os.proxy", (d.first as ProxyRoute.Via).proxy.host); assertTrue(d.reason.startsWith("system PAC script failed"), d.reason)
        script = "function FindProxyForURL(u,h){ return ''; }"
        val e = manager(osProxy).system().resolve(https)
        assertTrue(e.reason.startsWith("system PAC script"), e.reason); assertContains(e.reason, "operating-system proxy settings")
    }

    @Test fun `no-proxy list and loopback win and never ask the system`() {
        val m = manager()
        val r = m.system(".corp")
        assertEquals(ProxyRoute.Direct, r.resolve(https).first)
        assertEquals(ProxyRoute.Direct, r.resolve(ProxyTarget("http", "127.0.0.1", 80)).first)
        assertEquals(0, detects); assertEquals(0, fetches)
    }

    @Test fun `detection is lazy, cached for a minute and picks up a changed address`() {
        val m = manager()
        val r = m.system()
        assertEquals(0, detects, "nothing is read when the resolver is built")
        r.resolve(https); r.resolve(https)
        assertEquals(1, detects)
        now += 59_000; r.resolve(https); assertEquals(1, detects)
        now += 2_000
        info = SystemPacInfo(null, "")
        val d = r.resolve(https)
        assertEquals(2, detects); assertEquals(ProxyRoute.Direct, d.first); assertContains(d.reason, "no proxy configured")
        assertEquals(null, m.systemPac.detect().url); assertEquals(2, detects)
        m.systemPac.detect(refresh = true); assertEquals(3, detects)
    }

    @Test fun `other modes never detect`() {
        val m = manager()
        m.resolverFor(ProxySettings.NONE).resolve(https)
        m.resolverFor(ProxySettings(ProxyMode.MANUAL, host = "p", port = 1)).resolve(https)
        assertEquals(0, detects)
    }

    @Test fun `a lookup that throws counts as nothing detected`() {
        assumeTrue(QuickJsScriptEngine.isAvailable())
        val m = ProxyManager({ null }, { emptyList() }, { PacScriptTest.engine }, { "" }, { null }, {}, { throw UnsatisfiedLinkError("no lib") }, { now })
        assertEquals(ProxyRoute.Direct, m.resolverFor(ProxySettings.SYSTEM).resolve(https).first)
    }

    @Test fun `a collection override with mode system behaves like the app's system mode`() {
        val m = manager()
        val o = ProxyOverrides(m, { ProxySettings.NONE })
        val out = o.resolve(ProxyOverride(mode = "system"), java.nio.file.Files.createTempDirectory("lh-col"), trusted = true) { it }
        assertEquals("HTTP proxy gw:3128", out.resolver!!.resolve(https).first.label)
    }

    @Test fun `a password in the system address is masked in the reason`() {
        info = SystemPacInfo("http://bob:hunter2@pac.test/p.pac", "GNOME settings")
        val d = manager().system().resolve(https)
        assertTrue("hunter2" !in d.reason, d.reason); assertContains(d.reason, "bob:***@pac.test")
    }
}
