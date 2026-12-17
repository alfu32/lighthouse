package lh.app

import kotlinx.coroutines.flow.first
import lh.app.vm.ProxyForm
import lh.app.vm.ProxyPrefs
import lh.net.*
import lh.netcfg.ProxyOutcome
import lh.nettest.FakeHttpProxy
import lh.nettest.EchoServer
import lh.vars.InMemoryKeystore
import lh.vars.KeystoreKeyProvider
import lh.vars.SecretCipher
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProxyPrefsTest {
    @AfterTest fun reset() { ProxyContext.install(ProxyResolver(ProxySettings.SYSTEM, env = { null })) }
    private val cipher = SecretCipher(listOf(KeystoreKeyProvider(InMemoryKeystore())), iterations = 1000)

    @Test fun `form validation names the problem`() {
        assertNull(ProxyForm(ProxyMode.SYSTEM).validate())
        assertContains(ProxyForm(ProxyMode.MANUAL).validate()!!, "host")
        assertContains(ProxyForm(ProxyMode.MANUAL, host = "h", port = "99999").validate()!!, "port")
        assertContains(ProxyForm(ProxyMode.MANUAL, host = "h", port = "abc").validate()!!, "port")
        assertNull(ProxyForm(ProxyMode.MANUAL, host = "h", port = "8080").validate())
        assertContains(ProxyForm(ProxyMode.PAC).validate()!!, "PAC")
        assertContains(ProxyForm(ProxyMode.PAC, pacSource = "http://x/p.pac", pacRefreshMinutes = "0").validate()!!, "refresh")
    }

    @Test fun `form to settings and back`() {
        val s = ProxyForm(ProxyMode.MANUAL, ProxyKind.SOCKS5, " h ", "1080", " u ", "pw", "a.com, .b.com\n10.0.0.0/8").toSettings()
        assertEquals("h", s.host); assertEquals(1080, s.port); assertEquals("u", s.user); assertEquals(listOf("a.com", ".b.com", "10.0.0.0/8"), s.noProxy)
        assertEquals("a.com\n.b.com\n10.0.0.0/8", ProxyForm.of(s).noProxy)
        assertNull(ProxyForm(ProxyMode.MANUAL, host = "h", port = "1").toSettings().user)
    }

    @Test fun `saving installs the settings, persists them and keeps the password out of proxy yaml`() {
        val dir = Files.createTempDirectory("lh-prefs")
        ProxyPrefs(cipher, dir).use { p ->
            p.save(ProxySettings(ProxyMode.MANUAL, ProxyKind.HTTP, "proxy.corp", 3128, "alice", "hunter2-pw"))
            assertEquals("proxy.corp", ProxyContext.settings.host)
            assertFalse(p.passwordNotPersisted)
            assertFalse("hunter2-pw" in Files.readString(dir.resolve("proxy.yaml")))
            assertEquals("via HTTP proxy proxy.corp:3128", p.routeLabel("https://api.example.com/x"))
            assertFalse("hunter2-pw" in p.routeLabel("https://api.example.com/x")!!)
        }
        ProxyPrefs(cipher, dir).use { again ->
            assertEquals("hunter2-pw", again.settings.value.password); assertEquals("alice", again.settings.value.user)
            assertEquals("proxy.corp", ProxyContext.settings.host, "a new start installs the saved settings")
        }
        ProxyPrefs(null, dir).use { noStore -> assertNull(noStore.settings.value.password, "without a secret store the password is not read") }
    }

    @Test fun `without a secret store the password only lives in memory and the user is told`() {
        ProxyPrefs(null, Files.createTempDirectory("lh-prefs")).use { p ->
            p.save(ProxySettings(ProxyMode.MANUAL, host = "h", port = 1, user = "u", password = "pw"))
            assertTrue(p.passwordNotPersisted)
        }
    }

    @Test fun `route labels say direct, via proxy, or the proxy error`() {
        ProxyPrefs(null, Files.createTempDirectory("lh-prefs")).use { p ->
            p.save(ProxySettings(ProxyMode.NONE))
            assertEquals("direct", p.routeLabel("https://x.com/"))
            p.save(ProxySettings(ProxyMode.MANUAL, ProxyKind.SOCKS5, "s", 1080, noProxy = listOf("internal.example")))
            assertEquals("via SOCKS5 proxy s:1080", p.routeLabel("https://x.com/"))
            assertEquals("direct", p.routeLabel("https://internal.example/"))
            p.save(ProxySettings(ProxyMode.PAC, pacSource = "http://127.0.0.1:9/none.pac"))
            assertContains(p.routeLabel("https://x.com/")!!, "proxy error")
        }
    }

    @Test fun `the Test tool connects through the unsaved settings and reports proxy login failures`() {
        val lo = InetAddress.getByName("127.0.0.1")
        EchoServer().use { echo ->
            FakeHttpProxy(InetSocketAddress(lo, echo.port), "u" to "p").use { proxy ->
                ProxyPrefs(null, Files.createTempDirectory("lh-prefs")).use { p ->
                    val url = "http://origin.test:${echo.port}/"
                    val ok = p.test(url, ProxySettings(ProxyMode.MANUAL, ProxyKind.HTTP, "127.0.0.1", proxy.port, "u", "p"))
                    assertEquals(ProxyOutcome.OK, ok.outcome, ok.render())
                    assertContains(ok.render(), "HTTP proxy 127.0.0.1:${proxy.port}")
                    assertFalse("p@" in ok.render())
                    val bad = p.test(url, ProxySettings(ProxyMode.MANUAL, ProxyKind.HTTP, "127.0.0.1", proxy.port, "u", "wrong"))
                    assertEquals(ProxyOutcome.PROXY_AUTH_REQUIRED, bad.outcome, bad.render())
                    assertEquals(ProxySettings.SYSTEM.mode, p.settings.value.mode, "testing does not change the saved settings")
                }
            }
        }
    }
}
