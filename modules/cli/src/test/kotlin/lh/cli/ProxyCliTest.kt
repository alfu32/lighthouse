package lh.cli

import lh.net.ProxyContext
import lh.net.ProxyResolver
import lh.net.ProxySettings
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/** The proxy options of the real CLI entry: validation messages and the doctor line. The wire behaviour is covered end to end in the e2e module. */
class ProxyCliTest {
    @AfterTest fun reset() { ProxyContext.install(ProxyResolver(ProxySettings.SYSTEM, env = { null })) }

    @Test fun `bad proxy options exit with usage errors that name the option and hide passwords`() {
        val bad = captureCli("--proxy-mode", "bogus", "doctor")
        assertNotEquals(0, bad.code); assertContains(bad.all, "--proxy-mode")
        val manual = captureCli("--proxy-mode", "manual", "doctor")
        assertNotEquals(0, manual.code); assertContains(manual.all, "--proxy")
        val scheme = captureCli("--proxy", "ftp://u:secret-pw@h:1", "doctor")
        assertNotEquals(0, scheme.code); assertFalse("secret-pw" in scheme.all, scheme.all)
    }

    @Test fun `doctor reports the effective mode and masks the login`() {
        val r = captureCli("--proxy", "http://alice:topsecret@127.0.0.1:3128", "--no-proxy", "internal.example", "doctor")
        assertContains(r.out, "Proxy: "); assertContains(r.out, "127.0.0.1:3128")
        assertFalse("topsecret" in r.all, r.all)
        val none = captureCli("--proxy-mode", "none", "doctor")
        assertContains(none.out, "Proxy: none")
    }

    @Test fun `proxy test fails with a nonzero exit when nothing listens`() {
        val r = captureCli("--proxy", "http://127.0.0.1:1", "proxy", "test", "http://origin.test:80/", "--timeout", "3")
        assertNotEquals(0, r.code, r.all); assertContains(r.out, "decision:")
        assertEquals(1, Regex("result:").findAll(r.out).count())
    }
}
