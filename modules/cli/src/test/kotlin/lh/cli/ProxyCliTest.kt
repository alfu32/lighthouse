package lh.cli

import lh.net.ProxyContext
import lh.net.ProxyResolver
import lh.net.ProxySettings
import lh.netcfg.OsSystemPacLookup
import lh.netcfg.SystemPacInfo
import lh.netcfg.SystemPacLookup
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/** The proxy options of the real CLI entry: validation messages and the doctor line. The wire behaviour is covered end to end in the e2e module. */
class ProxyCliTest {
    @AfterTest fun reset() { ProxyService.pacLookup = OsSystemPacLookup(); ProxyContext.install(ProxyResolver(ProxySettings.SYSTEM, env = { null })) }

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

    @Test fun `proxy detect prints the address and where it was read`() {
        ProxyService.pacLookup = SystemPacLookup { SystemPacInfo("http://bob:pw-secret@127.0.0.1:9/p.pac", "GNOME settings") }
        val r = captureCli("proxy", "detect")
        assertEquals(0, r.code, r.all)
        assertContains(r.out, "System PAC script: http://bob:***@127.0.0.1:9/p.pac"); assertContains(r.out, "Read from: GNOME settings")
        assertFalse("pw-secret" in r.all, r.all)
    }

    @Test fun `proxy detect says when nothing or only auto-detect is set`() {
        ProxyService.pacLookup = SystemPacLookup { SystemPacInfo.NONE }
        captureCli("proxy", "detect").let { assertEquals(0, it.code); assertContains(it.out, "name no PAC script") }
        ProxyService.pacLookup = SystemPacLookup { SystemPacInfo(null, "KDE settings", autoDiscover = true) }
        captureCli("proxy", "detect").let { assertEquals(0, it.code); assertContains(it.out, "WPAD") }
    }

    @Test fun `proxy test in system mode shows the system script in the reason`() {
        val pac = java.io.File.createTempFile("lh-sys", ".pac").apply { deleteOnExit(); writeText("function FindProxyForURL(u,h){ return 'PROXY 127.0.0.1:1'; }") }
        ProxyService.pacLookup = SystemPacLookup { SystemPacInfo(pac.absolutePath, "GNOME settings") }
        val r = captureCli("--proxy-mode", "system", "proxy", "test", "http://origin.test:80/", "--timeout", "3")
        assertContains(r.out, "system PAC script"); assertContains(r.out, "(GNOME settings)")
    }
}
