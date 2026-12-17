package lh.netcfg

import lh.net.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxyOverridesTest {
    private val app = ProxySettings(ProxyMode.MANUAL, ProxyKind.HTTP, "app.proxy", 3128)
    private fun overrides(appSettings: ProxySettings = app) =
        ProxyOverrides(ProxyManager({ null }, { emptyList() }, { error("no PAC engine in this test") }, { "function FindProxyForURL(u,h){return 'DIRECT'}" }, { null }), { appSettings })
    private val manual = ProxyOverride(mode = "manual", host = "evil.proxy", port = 8080)
    private fun root() = Files.createTempDirectory("lh-col")
    private fun resolve(o: ProxyOverride, trusted: Boolean, root: Path = root(), appSettings: ProxySettings = app, vars: Map<String, String> = emptyMap()) =
        overrides(appSettings).resolve(o, root, trusted) { t -> vars.entries.fold(t) { acc, (k, v) -> acc.replace("{{$k}}", v) } }
    private fun hostOf(r: ProxyResolver) = (r.resolve(ProxyTarget("https", "x.com", 443)).first as ProxyRoute.Via).proxy

    @Test fun `inherit changes nothing`() = assertNull(resolve(ProxyOverride(), true).resolver)

    @Test fun `a different proxy is ignored when the collection is not trusted and says so`() {
        val o = resolve(manual, trusted = false)
        assertNull(o.resolver); assertContains(o.note!!, "not trusted"); assertContains(o.note!!, "evil.proxy")
    }
    @Test fun `a different proxy applies when the collection is trusted`() {
        val o = resolve(manual, trusted = true)
        assertEquals("evil.proxy", hostOf(o.resolver!!).host)
    }
    @Test fun `a block equal to the app setting needs no trust`() {
        val same = ProxyOverride(mode = "manual", host = "app.proxy", port = 3128)
        assertNull(resolve(same, trusted = false).resolver); assertNull(resolve(same, trusted = false).note)
    }
    @Test fun `none is an override too and also needs trust`() {
        assertNull(resolve(ProxyOverride(mode = "none"), false).resolver)
        assertEquals(ProxyRoute.Direct, resolve(ProxyOverride(mode = "none"), true).resolver!!.resolve(ProxyTarget("https", "x.com", 443)).first)
    }
    @Test fun `credentials come from variables only`() {
        val o = resolve(manual.copy(user = "{{pu}}", password = "{{pp}}"), true, vars = mapOf("pu" to "alice", "pp" to "s3cret"))
        val ep = hostOf(o.resolver!!); assertEquals("alice", ep.user); assertEquals("s3cret", ep.password)
        assertFalse("s3cret" in (o.note ?: ""))
        val literal = resolve(manual.copy(user = "bob", password = "plain-pw"), true)
        val lp = hostOf(literal.resolver!!); assertNull(lp.user); assertNull(lp.password)
        assertContains(literal.note!!, "never hold credentials"); assertFalse("plain-pw" in literal.note!!)
        // an unresolved variable is not sent as the literal text
        assertNull(hostOf(resolve(manual.copy(password = "{{missing}}"), true).resolver!!).password)
    }
    @Test fun `bad mode and missing PAC are reported`() {
        assertContains(resolve(ProxyOverride(mode = "wat"), true).note!!, "not valid")
        assertContains(resolve(ProxyOverride(mode = "pac"), true).note!!, "names none")
    }
    @Test fun `PAC file must be inside the collection`() {
        val root = root(); Files.writeString(root.resolve("p.pac"), "x")
        val outside = Files.createTempFile("outside", ".pac")
        assertNotNull(resolve(ProxyOverride(mode = "pac", pac = "p.pac"), true, root).resolver)
        val refused = resolve(ProxyOverride(mode = "pac", pac = outside.toString()), true, root)
        assertNull(refused.resolver); assertContains(refused.note!!, "outside the collection")
        assertNull(resolve(ProxyOverride(mode = "pac", pac = "../" + outside.fileName), true, root).resolver)
        assertNotNull(resolve(ProxyOverride(mode = "pac", pac = "https://wpad.corp/p.pac"), true, root).resolver)
    }
    @Test fun `PAC file reached through a symlink out of the collection is refused`() {
        val root = root(); val outside = Files.createTempFile("target", ".pac")
        val link = root.resolve("link.pac")
        try { Files.createSymbolicLink(link, outside) } catch (e: Exception) { org.junit.jupiter.api.Assumptions.assumeTrue(false, "symbolic links cannot be created here"); return }
        val r = resolve(ProxyOverride(mode = "pac", pac = "link.pac"), true, root)
        assertNull(r.resolver); assertContains(r.note!!, "outside the collection")
        // a link that stays inside is fine
        Files.writeString(root.resolve("real.pac"), "x"); Files.createSymbolicLink(root.resolve("ok.pac"), root.resolve("real.pac"))
        assertNotNull(resolve(ProxyOverride(mode = "pac", pac = "ok.pac"), true, root).resolver)
    }
}

class ProxyCliSettingsTest {
    private fun s(proxy: String? = null, np: String? = null, pac: String? = null, mode: String? = null, userEnv: String? = null, env: Map<String, String> = emptyMap()) =
        ProxyCli.settings(proxy, np, pac, mode, userEnv, env)

    @Test fun defaults() { assertEquals(ProxyMode.SYSTEM, s().mode) }
    @Test fun proxyUrlForms() {
        val a = s("socks5h://u:p@host:1081", "a.com, .b.com")
        assertEquals(ProxyMode.MANUAL, a.mode); assertEquals(ProxyKind.SOCKS5, a.kind); assertEquals("host", a.host); assertEquals(1081, a.port)
        assertEquals("u", a.user); assertEquals("p", a.password); assertEquals(listOf("a.com", ".b.com"), a.noProxy)
        assertEquals(ProxyKind.SOCKS4, s("socks4://h:1").kind); assertEquals(ProxyKind.HTTP, s("http://h:3128").kind)
    }
    @Test fun passwordFromEnvironmentNotUrl() {
        val a = s("http://h:1", userEnv = "LOGIN", env = mapOf("LOGIN" to "me:pw:with:colons"))
        assertEquals("me", a.user); assertEquals("pw:with:colons", a.password)
        val b = s("http://u@h:1", env = mapOf("LH_PROXY_PASSWORD" to "envpw"))
        assertEquals("u", b.user); assertEquals("envpw", b.password)
        assertFailsWith<ProxyCli.ConfigException> { s("http://h:1", userEnv = "MISSING") }
    }
    @Test fun modesAndEnv() {
        assertEquals(ProxyMode.NONE, s(mode = "none").mode)
        assertEquals(ProxyMode.PAC, s(pac = "http://x/p.pac").mode)
        assertEquals(ProxyMode.MANUAL, s(env = mapOf("LH_PROXY" to "http://e:1")).mode)
        assertEquals(ProxyMode.NONE, s(env = mapOf("LH_PROXY_MODE" to "none")).mode)
        assertEquals(listOf("x"), s(env = mapOf("LH_NO_PROXY" to "x")).noProxy)
        assertFailsWith<ProxyCli.ConfigException> { s(mode = "manual") }
        assertFailsWith<ProxyCli.ConfigException> { s(mode = "pac") }
        assertFailsWith<ProxyCli.ConfigException> { s(mode = "bogus") }
        assertFailsWith<ProxyCli.ConfigException> { s("ftp://h:1") }
    }
    @Test fun maskHidesPasswords() {
        assertEquals("http://u:***@h:1/", ProxyCli.mask("http://u:secret@h:1/"))
        assertEquals("a socks5://x:***@y z", ProxyCli.mask("a socks5://x:pw@y z"))
        assertEquals("http://h:1", ProxyCli.mask("http://h:1"))
    }
    private inline fun <reified E : Throwable> assertFailsWith(block: () -> Unit) = kotlin.test.assertFailsWith<E> { block() }
}
