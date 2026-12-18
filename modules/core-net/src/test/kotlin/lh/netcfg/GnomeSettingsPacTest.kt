package lh.netcfg

import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Reads the PAC address through the real libgio. Runs only in the Gradle task `gsettingsTest`, which starts the JVM with
 * `GSETTINGS_BACKEND=keyfile` and `XDG_CONFIG_HOME` pointing at a keyfile with `mode='auto'` and an autoconfig-url, so the result
 * does not depend on the settings of the machine. Skipped when libgio or the schema `org.gnome.system.proxy` is not installed.
 */
class GnomeSettingsPacTest {
    @Test fun `libgio returns the address from the keyfile backend`() {
        assumeTrue(System.getProperty("os.name").lowercase().contains("linux"), "Linux only")
        assumeTrue(System.getenv("GSETTINGS_BACKEND") == "keyfile" && !System.getenv("XDG_CONFIG_HOME").isNullOrBlank(), "run through the gsettingsTest task")
        val read = runCatching { NativePac.Gnome.read() }.getOrNull()
        assumeTrue(read != null, "libgio or the schema org.gnome.system.proxy is not installed")
        assertEquals(SystemPacInfo("http://127.0.0.1:9/proxy.pac", "GNOME settings"), read)
        // the OS lookup finds it too (no KDE file in this home)
        val os = OsSystemPacLookup("Linux", { if (it == "XDG_CURRENT_DESKTOP") "GNOME" else null }, java.nio.file.Files.createTempDirectory("lh-nohome"))
        assertEquals("http://127.0.0.1:9/proxy.pac", os.detect().url)
    }
}
