package lh.net

import java.net.InetSocketAddress
import java.net.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class NoProxyMatcherTest {
    private fun m(vararg r: String) = NoProxyMatcher(r.toList())

    @Test fun exactAndSubdomains() {
        val x = m("example.com")
        assertTrue(x.matches("example.com")); assertTrue(x.matches("a.b.example.com")); assertTrue(x.matches("EXAMPLE.com."))
        assertFalse(x.matches("badexample.com")); assertFalse(x.matches("example.org"))
    }
    @Test fun dotAndStarDomains() {
        assertTrue(m(".example.com").matches("example.com")); assertTrue(m(".example.com").matches("x.example.com"))
        assertFalse(m("*.example.com").matches("example.com")); assertTrue(m("*.example.com").matches("x.example.com"))
        assertFalse(m(".example.com").matches("notexample.com"))
    }
    @Test fun star() { assertTrue(m("*").matches("anything", 1)) }
    @Test fun localShorthand() {
        val x = m("<local>")
        assertTrue(x.matches("intranet")); assertFalse(x.matches("intranet.corp")); assertFalse(x.matches("10.0.0.1"))
    }
    @Test fun localhostShorthand() {
        val x = m("localhost")
        assertTrue(x.matches("localhost")); assertTrue(x.matches("foo.localhost")); assertTrue(x.matches("127.0.0.1")); assertTrue(x.matches("127.9.9.9"))
        assertTrue(x.matches("::1")); assertTrue(x.matches("[::1]")); assertFalse(x.matches("128.0.0.1")); assertFalse(x.matches("notlocalhost"))
    }
    @Test fun ports() {
        val x = m("example.com:8080")
        assertTrue(x.matches("example.com", 8080)); assertFalse(x.matches("example.com", 443)); assertFalse(x.matches("example.com"))
        val v6 = m("[::1]:9000")
        assertTrue(v6.matches("::1", 9000)); assertFalse(v6.matches("::1", 1))
    }
    @Test fun cidrV4() {
        val x = m("10.0.0.0/8", "192.168.1.0/24")
        assertTrue(x.matches("10.200.1.1")); assertFalse(x.matches("11.0.0.1")); assertTrue(x.matches("192.168.1.77")); assertFalse(x.matches("192.168.2.1"))
        assertFalse(x.matches("10.example.com")) // names are never resolved
    }
    @Test fun cidrV6() {
        val x = m("fd00::/8", "2001:db8::/32")
        assertTrue(x.matches("fd12:3456::1")); assertTrue(x.matches("[2001:db8:1::5]")); assertFalse(x.matches("2001:db9::1")); assertFalse(x.matches("10.0.0.1"))
    }
    @Test fun ipLiteralRules() {
        assertTrue(m("10.1.2.3").matches("10.1.2.3")); assertFalse(m("10.1.2.3").matches("10.1.2.4"))
        assertTrue(m("[fe80::1]").matches("fe80::1"))
    }
    @Test fun listFormsAndGarbage() {
        val x = m("a.com, b.com;c.com", "", "  ", "bad/cidr/x", "10.0.0.0/99")
        assertTrue(x.matches("b.com")); assertTrue(x.matches("c.com")); assertFalse(x.matches("d.com")); assertFalse(x.matches(""))
    }
}

class ProxyResolverTest {
    private val noEnv = EnvLookup { null }
    private val noOs = OsProxyLookup { emptyList() }
    private fun env(vararg kv: Pair<String, String>) = EnvLookup { kv.toMap()[it] }
    private fun res(s: ProxySettings, e: EnvLookup = noEnv, o: OsProxyLookup = noOs, pac: PacEvaluator? = null) = ProxyResolver(s, e, o, pac)
    private val https = ProxyTarget("https", "api.example.com", 443)
    private fun via(r: ProxyRoute) = (r as ProxyRoute.Via).proxy

    @Test fun none() { assertEquals(ProxyRoute.Direct, res(ProxySettings.NONE, env("HTTPS_PROXY" to "http://p:1")).resolve(https).first) }

    @Test fun manualAndNoProxy() {
        val s = ProxySettings(ProxyMode.MANUAL, ProxyKind.SOCKS5, "proxy.corp", 1080, "u", "secret", listOf(".internal", "10.0.0.0/8"))
        val r = res(s)
        val ep = via(r.resolve(https).first)
        assertEquals(ProxyKind.SOCKS5, ep.kind); assertEquals("proxy.corp", ep.host); assertEquals("u", ep.user)
        assertEquals(ProxyRoute.Direct, r.resolve(ProxyTarget("https", "git.internal", 443)).first)
        assertEquals(ProxyRoute.Direct, r.resolve(ProxyTarget("tcp", "10.1.1.1", 22)).first)
        assertFalse(s.toString().contains("secret")); assertFalse(ep.toString().contains("secret"))
        assertEquals("SOCKS5 proxy proxy.corp:1080", r.resolve(https).first.label)
    }
    @Test fun manualIncomplete() {
        assertFailsWith<ProxyResolutionException> { res(ProxySettings(ProxyMode.MANUAL)).resolve(https) }
    }

    @Test fun systemOsWinsOverEnv() {
        val os = OsProxyLookup { listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("os.proxy", 3128))) }
        val d = res(ProxySettings.SYSTEM, env("HTTPS_PROXY" to "http://env:1"), os).resolve(https)
        assertEquals("os.proxy", via(d.first).host); assertTrue(d.reason.contains("operating-system"))
    }
    @Test fun systemOsDirectFallsToEnv() {
        val os = OsProxyLookup { listOf(Proxy.NO_PROXY) }
        val d = res(ProxySettings.SYSTEM, env("HTTPS_PROXY" to "http://env:3128"), os).resolve(https)
        assertEquals("env", via(d.first).host); assertTrue(d.reason.contains("HTTPS_PROXY"))
    }
    @Test fun systemOsSocks() {
        val os = OsProxyLookup { listOf(Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved("s", 1080))) }
        assertEquals(ProxyKind.SOCKS5, via(res(ProxySettings.SYSTEM, o = os).resolve(https).first).kind)
    }
    @Test fun systemOsFailureIsIgnored() {
        assertEquals(ProxyRoute.Direct, res(ProxySettings.SYSTEM, o = { error("boom") }).resolve(https).first)
    }
    @Test fun envPrecedenceAndCase() {
        val e = env("https_proxy" to "http://lower:1", "HTTPS_PROXY" to "http://upper:2", "ALL_PROXY" to "socks5://all:3")
        assertEquals("lower", via(res(ProxySettings.SYSTEM, e).resolve(https).first).host)
        assertEquals("upper", via(res(ProxySettings.SYSTEM, env("HTTPS_PROXY" to "http://upper:2")).resolve(https).first).host)
        // http target ignores HTTPS_PROXY, falls to ALL_PROXY
        val d = res(ProxySettings.SYSTEM, e).resolve(ProxyTarget("http", "x.com", 80))
        assertEquals(ProxyKind.SOCKS5, via(d.first).kind)
        // non-http schemes only use ALL_PROXY
        assertEquals(ProxyRoute.Direct, res(ProxySettings.SYSTEM, env("HTTPS_PROXY" to "http://u:2")).resolve(ProxyTarget("tcp", "x", 1)).first)
        assertEquals("all", via(res(ProxySettings.SYSTEM, env("all_proxy" to "socks5h://all:3")).resolve(ProxyTarget("mqtt", "x", 1883)).first).host)
        // ws/wss map to http/https
        assertEquals("upper", via(res(ProxySettings.SYSTEM, env("HTTPS_PROXY" to "http://upper:2")).resolve(ProxyTarget("wss", "x", 443)).first).host)
    }
    @Test fun envNoProxyForms() {
        val base = arrayOf("HTTPS_PROXY" to "http://p:1")
        fun direct(np: String, host: String, port: Int = 443) =
            res(ProxySettings.SYSTEM, env(*base, "NO_PROXY" to np)).resolve(ProxyTarget("https", host, port)).first == ProxyRoute.Direct
        assertTrue(direct("example.com", "a.example.com")); assertTrue(direct(".example.com", "a.example.com"))
        assertTrue(direct("*", "x")); assertTrue(direct("10.0.0.0/8", "10.2.3.4")); assertTrue(direct("localhost,127.0.0.1", "127.0.0.1"))
        assertTrue(direct("a.com, b.com:8443", "b.com", 8443)); assertFalse(direct("b.com:8443", "b.com", 443))
        assertFalse(direct("other.com", "a.example.com"))
        val lower = res(ProxySettings.SYSTEM, env(*base, "no_proxy" to "x.com")).resolve(ProxyTarget("https", "x.com", 443))
        assertEquals(ProxyRoute.Direct, lower.first); assertTrue(lower.reason.contains("no_proxy"))
    }
    @Test fun envUrlForms() {
        val a = ProxyResolver.parseProxyUrl("http://us%40er:p%3Aw@host:8080")
        assertEquals("us@er", a.user); assertEquals("p:w", a.password); assertEquals(8080, a.port); assertEquals(ProxyKind.HTTP, a.kind)
        assertFalse(a.toString().contains("p:w"))
        assertEquals(ProxyEndpoint(ProxyKind.SOCKS5, "h", 1080, null, null, false), ProxyResolver.parseProxyUrl("socks5://h"))
        assertTrue(ProxyResolver.parseProxyUrl("socks5h://h:1").remoteDns)
        assertEquals(ProxyKind.SOCKS4, ProxyResolver.parseProxyUrl("socks4://h:1").kind)
        assertTrue(ProxyResolver.parseProxyUrl("socks4a://h:1").remoteDns)
        assertEquals("::1", ProxyResolver.parseProxyUrl("http://[::1]:3128/").host)
        assertEquals(ProxyKind.HTTP, ProxyResolver.parseProxyUrl("host:3128").kind)
        assertFailsWith<IllegalArgumentException> { ProxyResolver.parseProxyUrl("ftp://h:1") }
    }
    @Test fun badEnvErrorDoesNotLeakPassword() {
        val e = assertFailsWith<ProxyResolutionException> { res(ProxySettings.SYSTEM, env("HTTPS_PROXY" to "ftp://u:hunter2@h:1")).resolve(https) }
        assertFalse(e.message!!.contains("hunter2"))
    }

    // --- PAC mode (evaluation itself is faked here) ---
    private fun pacSettings(direct: Boolean = false, np: List<String> = emptyList()) =
        ProxySettings(ProxyMode.PAC, pacSource = "x", pacUser = "pu", pacPassword = "pp", pacDirectOnFailure = direct, noProxy = np)

    @Test fun pacResultOrderAndCredentialsAndStripping() {
        var seen: Pair<String, String>? = null
        val r = res(pacSettings(), pac = { u, h -> seen = u to h; Result.success("PROXY a:1; SOCKS5 b:2; DIRECT") })
        val d = r.resolve(ProxyTarget("https", "x.com", 443))
        assertEquals("https://x.com:443/", seen!!.first); assertEquals("x.com", seen!!.second)
        assertEquals(listOf("a", "b"), d.routes.filterIsInstance<ProxyRoute.Via>().map { it.proxy.host })
        assertEquals(ProxyRoute.Direct, d.routes.last()); assertEquals("pu", via(d.first).user)
        assertFalse(d.toString().contains("pp"))
    }
    @Test fun pacNoProxyBeforeScript() {
        var called = false
        val r = res(pacSettings(np = listOf("x.com")), pac = { _, _ -> called = true; Result.success("PROXY a:1") })
        assertEquals(ProxyRoute.Direct, r.resolve(ProxyTarget("https", "x.com", 443)).first); assertFalse(called)
    }
    @Test fun pacFailurePolicy() {
        val failing = PacEvaluator { _, _ -> Result.failure(RuntimeException("timeout")) }
        assertFailsWith<ProxyResolutionException> { res(pacSettings(), pac = failing).resolve(https) }
        val d = res(pacSettings(direct = true), pac = failing).resolve(https)
        assertEquals(ProxyRoute.Direct, d.first); assertTrue(d.reason.contains("directly"))
        assertFailsWith<ProxyResolutionException> { res(pacSettings(), pac = null).resolve(https) }
        assertFailsWith<ProxyResolutionException> { res(pacSettings(), pac = { _, _ -> Result.success("garbage!") }).resolve(https) }
    }
    @Test fun pacParsing() {
        fun p(s: String) = ProxyResolver.parsePacResult(s)
        assertEquals(listOf(ProxyRoute.Direct), p("DIRECT"))
        assertEquals(ProxyKind.HTTP, via(p("proxy P:8080")[0]).kind)
        assertEquals(ProxyKind.HTTP, via(p("HTTP P:8080")[0]).kind)
        assertEquals(ProxyKind.SOCKS5, via(p("SOCKS P:1080")[0]).kind)
        assertEquals(ProxyKind.SOCKS4, via(p("SOCKS4 P:1080")[0]).kind)
        assertEquals(1, p("HTTPS tls.proxy:443; PROXY q:1").size) // TLS-to-proxy skipped
        assertEquals(2, p(" PROXY a:1 ;; DIRECT ;").size)
        assertFailsWith<IllegalArgumentException> { p("") }
        assertFailsWith<IllegalArgumentException> { p("  ; ") }
        assertFailsWith<IllegalArgumentException> { p("HTTPS tls.proxy:443") }
        assertFailsWith<IllegalArgumentException> { p("PROXY") }
    }

    @Test fun targetParse() {
        assertEquals(ProxyTarget("https", "a.com", 443), ProxyTarget.parse("https://a.com/x?y"))
        assertEquals(ProxyTarget("http", "a.com", 8080), ProxyTarget.parse("a.com:8080"))
        assertEquals(ProxyTarget("http", "::1", 80), ProxyTarget.parse("http://[::1]/"))
        assertNotNull(ProxyTarget("https", "::1", 443).toUri().host)
    }

    // --- the system's PAC script (system mode only) ---
    private fun sys(answer: Result<String>, calls: MutableList<String>? = null) =
        SystemPacSource { SystemPacScript("http://pac.test/p.pac", "GNOME settings", PacEvaluator { u, _ -> calls?.add(u); answer }) }
    private fun sysRes(src: SystemPacSource?, e: EnvLookup = noEnv, o: OsProxyLookup = noOs, np: List<String> = emptyList()) =
        ProxyResolver(ProxySettings(ProxyMode.SYSTEM, noProxy = np), e, o, null, src)
    private val osProxy = OsProxyLookup { listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("os.proxy", 8080))) }

    @Test fun systemPacScriptDecidesBeforeOsSelectorAndEnvironment() {
        val r = sysRes(sys(Result.success("PROXY a:1; DIRECT")), env("HTTPS_PROXY" to "http://env:1"), osProxy).resolve(https)
        assertEquals("HTTP proxy a:1", r.first.label); assertEquals(2, r.routes.size)
        assertEquals("system PAC script http://pac.test/p.pac (GNOME settings): result \"PROXY a:1; DIRECT\"", r.reason)
        assertEquals(null, via(r.first).user, "proxies from the system script carry no credentials")
    }

    @Test fun systemPacScriptMayAnswerDirect() {
        val r = sysRes(sys(Result.success("DIRECT")), env("HTTPS_PROXY" to "http://env:1"), osProxy).resolve(https)
        assertEquals(ProxyRoute.Direct, r.first)
    }

    @Test fun failedSystemPacScriptFallsThroughWithANote() {
        val fail = sysRes(sys(Result.failure(java.io.IOException("timed out"))), noEnv, osProxy).resolve(https)
        assertEquals("os.proxy", via(fail.first).host)
        assertTrue(fail.reason.startsWith("system PAC script failed (timed out); "), fail.reason)
        assertTrue(fail.reason.endsWith("operating-system proxy settings"), fail.reason)
        val env = sysRes(sys(Result.failure(java.io.IOException("x"))), env("HTTPS_PROXY" to "http://env:1")).resolve(https)
        assertEquals("env", via(env.first).host)
        val direct = sysRes(sys(Result.failure(java.io.IOException("x")))).resolve(https)
        assertEquals(ProxyRoute.Direct, direct.first); assertTrue(direct.reason.startsWith("system PAC script failed"), direct.reason)
        val unusable = sysRes(sys(Result.success("HTTPS only.example:1")), noEnv, osProxy).resolve(https)
        assertEquals("os.proxy", via(unusable.first).host); assertTrue(unusable.reason.startsWith("system PAC script http://pac.test/p.pac returned an unusable result"), unusable.reason)
        val thrown = sysRes({ throw IllegalStateException("boom") }, noEnv, osProxy).resolve(https)
        assertEquals("os.proxy", via(thrown.first).host); assertTrue(thrown.reason.startsWith("system PAC script failed (boom)"), thrown.reason)
    }

    @Test fun noProxyListAndLoopbackBeatTheSystemScript() {
        val calls = ArrayList<String>()
        val r = sysRes(sys(Result.success("PROXY a:1"), calls), np = listOf(".corp"))
        assertEquals(ProxyRoute.Direct, r.resolve(ProxyTarget("https", "git.corp", 443)).first)
        assertEquals(ProxyRoute.Direct, r.resolve(ProxyTarget("http", "127.0.0.1", 80)).first)
        assertEquals(ProxyRoute.Direct, r.resolve(ProxyTarget("http", "localhost", 80)).first)
        assertTrue(calls.isEmpty(), "the script is not asked for those")
    }

    @Test fun noSystemScriptKeepsTheOldOrder() {
        assertEquals("os.proxy", via(sysRes(SystemPacSource { null }, noEnv, osProxy).resolve(https).first).host)
        assertEquals("env", via(sysRes(null, env("HTTPS_PROXY" to "http://env:1"), osProxy.let { OsProxyLookup { emptyList() } }).resolve(https).first).host)
    }

    @Test fun pacModeIgnoresTheSystemSourceAndStaysFailClosed() {
        val r = ProxyResolver(ProxySettings(ProxyMode.PAC, pacSource = "x"), noEnv, noOs, { _, _ -> Result.failure(java.io.IOException("down")) }, sys(Result.success("PROXY a:1")))
        assertFailsWith<ProxyResolutionException> { r.resolve(https) }
    }
}

class JavaProxySelectorTest {
    @Test fun `plain sockets are never proxied implicitly and failures fail closed`() {
        val sel = JavaProxySelector(ProxyResolver(ProxySettings(ProxyMode.MANUAL, ProxyKind.SOCKS5, "p.corp", 1080, "u", "pw"), env = { null }, os = { emptyList() }))
        assertEquals(listOf(Proxy.NO_PROXY), sel.select(java.net.URI("socket://db.corp:5432")))
        val http = sel.select(java.net.URI("https://api.example.com/x"))
        assertEquals(Proxy.Type.SOCKS, http.single().type())
        assertEquals("u" to "pw", sel.credentialsFor("p.corp", 1080))
        assertEquals("u" to "pw", sel.credentialsFor("P.CORP", 1080)) // host names are case-insensitive
        val broken = JavaProxySelector(ProxyResolver(ProxySettings(ProxyMode.MANUAL), env = { null }, os = { emptyList() }))
        assertTrue(broken.select(java.net.URI("https://x.com/")).single().address().toString().contains("resolution-failed"))
    }
}

class SystemLoopbackTest {
    @Test fun `system mode never proxies loopback but manual mode does what it is told`() {
        val env = EnvLookup { if (it == "HTTPS_PROXY") "http://p:1" else null }
        val sys = ProxyResolver(ProxySettings.SYSTEM, env, { emptyList() })
        listOf("localhost", "127.0.0.1", "::1", "app.localhost").forEach { assertEquals(ProxyRoute.Direct, sys.resolve(ProxyTarget("https", it, 443)).first, it) }
        assertTrue(sys.resolve(ProxyTarget("https", "example.com", 443)).first is ProxyRoute.Via)
        val manual = ProxyResolver(ProxySettings(ProxyMode.MANUAL, host = "p", port = 1), env, { emptyList() })
        assertTrue(manual.resolve(ProxyTarget("https", "127.0.0.1", 443)).first is ProxyRoute.Via)
        // the no-proxy list also applies in system mode
        val withList = ProxyResolver(ProxySettings(ProxyMode.SYSTEM, noProxy = listOf(".corp")), env, { emptyList() })
        assertEquals(ProxyRoute.Direct, withList.resolve(ProxyTarget("https", "git.corp", 443)).first)
    }
}
