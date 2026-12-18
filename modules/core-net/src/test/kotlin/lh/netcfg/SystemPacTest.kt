package lh.netcfg

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SystemPacTest {
    private val os = System.getProperty("os.name").lowercase()

    // --- KDE ---
    @Test fun `kioslaverc with a script`() {
        val i = KdeProxyConfig.parse("[Other]\nProxyType=3\n\n[Proxy Settings]\nProxyType=2\nProxy Config Script=http://pac.example/p.pac\nhttpProxy=x\n")
        assertEquals(SystemPacInfo("http://pac.example/p.pac", "KDE settings"), i)
    }
    @Test fun `kioslaverc auto-detect`() {
        assertEquals(SystemPacInfo(null, "KDE settings", autoDiscover = true), KdeProxyConfig.parse("[Proxy Settings]\nProxyType=3\n"))
    }
    @Test fun `kioslaverc with other types or an empty script names nothing`() {
        for (t in listOf(0, 1, 4)) assertEquals(SystemPacInfo.NONE, KdeProxyConfig.parse("[Proxy Settings]\nProxyType=$t\nProxy Config Script=http://x/p.pac\n"))
        assertEquals(SystemPacInfo.NONE, KdeProxyConfig.parse("[Proxy Settings]\nProxyType=2\nProxy Config Script=\n"))
        assertEquals(SystemPacInfo.NONE, KdeProxyConfig.parse("[Proxy Settings]\nProxyType=2\n"))
        assertEquals(SystemPacInfo.NONE, KdeProxyConfig.parse(""))
        assertEquals(SystemPacInfo.NONE, KdeProxyConfig.parse("ProxyType=2\nProxy Config Script=http://x/p.pac\n"), "outside the section")
        assertEquals(SystemPacInfo.NONE, KdeProxyConfig.parse("[Proxy Settings]\nProxyType=oops\n"))
    }
    @Test fun `kioslaverc tolerates comments, spaces, CRLF and key modifiers`() {
        val i = KdeProxyConfig.parse("# c\r\n[Proxy Settings]\r\n ProxyType = 2 \r\nProxy Config Script[\$e]= file:///etc/proxy.pac \r\n")
        assertEquals("file:///etc/proxy.pac", i.url)
    }
    @Test fun `kioslaverc location follows KDEHOME then XDG_CONFIG_HOME then the home directory`() {
        val home = Files.createTempDirectory("lh-home")
        assertEquals(java.nio.file.Path.of("/k", "share", "config", "kioslaverc"), KdeProxyConfig.file({ if (it == "KDEHOME") "/k" else "/x" }, home))
        assertEquals(java.nio.file.Path.of("/x", "kioslaverc"), KdeProxyConfig.file({ if (it == "XDG_CONFIG_HOME") "/x" else null }, home))
        assertEquals(home.resolve(".config").resolve("kioslaverc"), KdeProxyConfig.file({ null }, home))
    }

    private fun kdeHome(text: String) = Files.createTempDirectory("lh-kde").also { Files.writeString(it.resolve("kioslaverc"), text) }
    private fun lookup(osName: String, desktop: String?, kdeDir: java.nio.file.Path, gnome: SystemPacInfo) = OsSystemPacLookup(
        osName, { when (it) { "XDG_CURRENT_DESKTOP" -> desktop; "XDG_CONFIG_HOME" -> kdeDir.toString(); else -> null } }, kdeDir,
        gnome = { gnome }, windows = { error("not on Linux") }, mac = { error("not on Linux") })

    @Test fun `on Linux KDE is asked first under a KDE desktop, else GNOME`() {
        val kde = kdeHome("[Proxy Settings]\nProxyType=2\nProxy Config Script=http://kde/p.pac\n")
        val gnome = SystemPacInfo("http://gnome/p.pac", "GNOME settings")
        assertEquals("http://kde/p.pac", lookup("Linux", "KDE", kde, gnome).detect().url)
        assertEquals("http://gnome/p.pac", lookup("Linux", "ubuntu:GNOME", kde, gnome).detect().url)
        assertEquals("http://gnome/p.pac", lookup("Linux", null, kde, gnome).detect().url)
        assertEquals("http://kde/p.pac", lookup("Linux", "KDE", kde, SystemPacInfo.NONE).detect().url, "the other source is used when the first names nothing")
        assertEquals("http://kde/p.pac", lookup("Linux", "GNOME", kde, SystemPacInfo.NONE).detect().url)
    }
    @Test fun `on Linux a script wins over auto-detect and auto-detect is reported`() {
        val kdeAuto = kdeHome("[Proxy Settings]\nProxyType=3\n")
        assertEquals("http://g/p.pac", lookup("Linux", "KDE", kdeAuto, SystemPacInfo("http://g/p.pac", "GNOME settings")).detect().url)
        assertTrue(lookup("Linux", "KDE", kdeAuto, SystemPacInfo.NONE).detect().autoDiscover)
        assertEquals(SystemPacInfo.NONE, lookup("Linux", "KDE", Files.createTempDirectory("lh-empty"), SystemPacInfo.NONE).detect())
    }
    @Test fun `unknown systems and failing native lookups give nothing`() {
        val empty = Files.createTempDirectory("lh-empty")
        assertEquals(SystemPacInfo.NONE, OsSystemPacLookup("FreeBSD", { null }, empty).detect())
        assertEquals(SystemPacInfo.NONE, OsSystemPacLookup("Linux", { null }, empty, gnome = { throw UnsatisfiedLinkError("x") }).detect())
        assertEquals(SystemPacInfo.NONE, OsSystemPacLookup("Windows 11", { null }, empty, windows = { throw OutOfMemoryError("x") }).detect())
        assertEquals(SystemPacInfo.NONE, OsSystemPacLookup("Mac OS X", { null }, empty, mac = { throw IllegalStateException("x") }).detect())
    }

    // --- the real thing on this machine: only that it returns ---
    @Test fun `the real lookup returns without throwing`() {
        val i = OsSystemPacLookup().detect()
        assertNotNull(i.origin)
        if (i.url == null && !i.autoDiscover) assertEquals("", i.origin.takeIf { it.isEmpty() } ?: "")
    }

    // --- Windows ---
    @Test fun `windows reads the Internet options without throwing`() {
        assumeTrue("windows" in os)
        NativePac.windows()
    }

    @Test fun `windows returns the AutoConfigURL written to the registry (CI only)`() {
        assumeTrue("windows" in os)
        assumeTrue(System.getenv("GITHUB_ACTIONS") == "true", "changes the current user's Internet options: only on the CI runner")
        val key = """Software\Microsoft\Windows\CurrentVersion\Internet Settings"""
        val reg = WindowsRegistry(key)
        val before = reg.getString("AutoConfigURL")
        try {
            reg.setString("AutoConfigURL", "http://127.0.0.1:9/ci-proxy.pac")
            val i = NativePac.Windows.read()
            assertEquals("http://127.0.0.1:9/ci-proxy.pac", i.url)
            assertEquals("Windows Internet options", i.origin)
        } finally {
            if (before == null) reg.delete("AutoConfigURL") else reg.setString("AutoConfigURL", before)
        }
        assertEquals(before, reg.getString("AutoConfigURL"))
    }

    /** Test-only registry access under HKEY_CURRENT_USER through advapi32 (64-bit layouts). */
    private class WindowsRegistry(private val subKey: String) {
        private val linker = Linker.nativeLinker()
        private val advapi = SymbolLookup.libraryLookup("advapi32.dll", Arena.global())
        private val hkcu = MemorySegment.ofAddress(0x80000001L.toInt().toLong()) // HKEY_CURRENT_USER = 0x80000001, sign-extended as a handle
        private val set = linker.downcallHandle(advapi.find("RegSetKeyValueW").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, JAVA_INT))
        private val del = linker.downcallHandle(advapi.find("RegDeleteKeyValueW").orElseThrow(), FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
        private val get = linker.downcallHandle(advapi.find("RegGetValueW").orElseThrow(),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS, JAVA_INT, ADDRESS, ADDRESS, ADDRESS))

        private fun Arena.wide(s: String) = allocateFrom(s, Charsets.UTF_16LE).let { seg ->
            // allocateFrom with UTF-16LE terminates with a two-byte NUL
            seg
        }

        fun setString(name: String, value: String) {
            Arena.ofConfined().use { a ->
                val data = a.wide(value)
                val bytes = (value.length + 1) * 2 // including the terminating NUL
                val rc = set.invoke(hkcu, a.wide(subKey), a.wide(name), REG_SZ, data, bytes) as Int
                check(rc == 0) { "RegSetKeyValueW failed: $rc" }
            }
        }
        fun delete(name: String) {
            Arena.ofConfined().use { a ->
                val rc = del.invoke(hkcu, a.wide(subKey), a.wide(name)) as Int
                check(rc == 0 || rc == ERROR_FILE_NOT_FOUND) { "RegDeleteKeyValueW failed: $rc" }
            }
        }
        fun getString(name: String): String? = Arena.ofConfined().use { a ->
            val size = a.allocate(JAVA_INT)
            val rc = get.invoke(hkcu, a.wide(subKey), a.wide(name), RRF_RT_REG_SZ, MemorySegment.NULL, MemorySegment.NULL, size) as Int
            if (rc == ERROR_FILE_NOT_FOUND) return@use null
            check(rc == 0) { "RegGetValueW failed: $rc" }
            val buf = a.allocate(size.get(JAVA_INT, 0).toLong() + 2)
            val rc2 = get.invoke(hkcu, a.wide(subKey), a.wide(name), RRF_RT_REG_SZ, MemorySegment.NULL, buf, size) as Int
            check(rc2 == 0) { "RegGetValueW failed: $rc2" }
            buf.getString(0, Charsets.UTF_16LE)
        }
        companion object { const val REG_SZ = 1; const val RRF_RT_REG_SZ = 0x2; const val ERROR_FILE_NOT_FOUND = 2 }
    }

    // --- macOS ---
    @Test fun `macOS reads the network settings without throwing`() {
        assumeTrue("mac" in os)
        NativePac.mac()
    }

    @Test fun `macOS decodes a proxies dictionary built through CoreFoundation`() {
        assumeTrue("mac" in os)
        fun decode(vararg e: Pair<String, Any>): SystemPacInfo {
            val d = CoreFoundation.dictionaryOf(mapOf(*e))
            try { return MacProxies.decode(d) } finally { CoreFoundation.release(d) }
        }
        assertEquals(SystemPacInfo("http://pac.example/p.pac", "macOS network settings"),
            decode("ProxyAutoConfigEnable" to 1, "ProxyAutoConfigURLString" to "http://pac.example/p.pac"))
        assertEquals(SystemPacInfo("http://pac.example/p.pac", "macOS network settings", true),
            decode("ProxyAutoConfigEnable" to 1, "ProxyAutoConfigURLString" to "http://pac.example/p.pac", "ProxyAutoDiscoveryEnable" to 1))
        assertEquals(SystemPacInfo.NONE, decode("ProxyAutoConfigEnable" to 0, "ProxyAutoConfigURLString" to "http://pac.example/p.pac"), "script switched off")
        assertEquals(SystemPacInfo(null, "macOS network settings", true), decode("ProxyAutoDiscoveryEnable" to 1))
        assertEquals(SystemPacInfo.NONE, decode("HTTPEnable" to 1))
        assertEquals(SystemPacInfo.NONE, decode())
        assertFalse(decode("ProxyAutoConfigEnable" to 1).autoDiscover)
        assertNull(decode("ProxyAutoConfigEnable" to 1).url)
    }
}
