package lh.netcfg

import java.nio.file.Files
import java.nio.file.Path

/**
 * What the operating system's proxy settings say about automatic configuration.
 * [url] is the configured PAC address (http://, https://, file:// or a path), set only when the system is actually set to use a script.
 * [autoDiscover] means the system is set to find the proxy by itself (WPAD); Lighthouse does not do that and only reports it.
 * [origin] says where the answer was read ("GNOME settings", "KDE settings", "Windows Internet options", "macOS network settings"),
 * or is empty when nothing was read.
 */
data class SystemPacInfo(val url: String?, val origin: String, val autoDiscover: Boolean = false) {
    companion object { val NONE = SystemPacInfo(null, "") }
}

/** Reads the system's PAC settings. Implementations must not throw. May block briefly: call off the UI thread. */
fun interface SystemPacLookup { fun detect(): SystemPacInfo }

/**
 * The real lookup, chosen by `os.name`. Linux: KDE's `kioslaverc` (a file) and GNOME's GSettings (through libgio); Windows: WinHTTP;
 * macOS: SystemConfiguration. Any other system, a missing library or any failure gives [SystemPacInfo.NONE]. No program is started.
 */
class OsSystemPacLookup(
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val env: (String) -> String? = System::getenv,
    private val home: Path = Path.of(System.getProperty("user.home") ?: "."),
    private val gnome: SystemPacLookup = SystemPacLookup { NativePac.gnome() },
    private val windows: SystemPacLookup = SystemPacLookup { NativePac.windows() },
    private val mac: SystemPacLookup = SystemPacLookup { NativePac.mac() },
) : SystemPacLookup {
    override fun detect(): SystemPacInfo = try {
        val os = osName.lowercase()
        when {
            "linux" in os -> linux()
            "windows" in os -> windows.detect()
            "mac" in os || "darwin" in os -> mac.detect()
            else -> SystemPacInfo.NONE
        }
    } catch (_: Throwable) { SystemPacInfo.NONE }

    private fun linux(): SystemPacInfo {
        val kdeFirst = env("XDG_CURRENT_DESKTOP").orEmpty().contains("KDE", ignoreCase = true)
        val sources = listOf<() -> SystemPacInfo>({ KdeProxyConfig.read(env, home) }, { guard(gnome) })
            .let { if (kdeFirst) it else it.reversed() }
        val answers = sources.map { s -> try { s() } catch (_: Throwable) { SystemPacInfo.NONE } }
        return answers.firstOrNull { it.url != null } ?: answers.firstOrNull { it.autoDiscover } ?: SystemPacInfo.NONE
    }

    private fun guard(l: SystemPacLookup) = try { l.detect() } catch (_: Throwable) { SystemPacInfo.NONE }
}

/** KDE keeps its proxy settings in `kioslaverc` (INI): `[Proxy Settings]`, `ProxyType` 2 = script (`Proxy Config Script`), 3 = auto-detect. */
object KdeProxyConfig {
    const val ORIGIN = "KDE settings"

    fun parse(text: String): SystemPacInfo {
        var inSection = false
        var type: Int? = null
        var script: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[")) { inSection = line.substringBefore(']') == "[Proxy Settings"; continue }
            if (!inSection) continue
            val eq = line.indexOf('=')
            if (eq < 0) continue
            // keys may carry a modifier such as `Proxy Config Script[$e]`
            val key = line.substring(0, eq).trim().substringBefore('[').trim()
            val value = line.substring(eq + 1).trim()
            when (key) { "ProxyType" -> type = value.toIntOrNull(); "Proxy Config Script" -> script = value }
        }
        return when (type) {
            2 -> script?.takeIf { it.isNotEmpty() }?.let { SystemPacInfo(it, ORIGIN) } ?: SystemPacInfo.NONE
            3 -> SystemPacInfo(null, ORIGIN, autoDiscover = true)
            else -> SystemPacInfo.NONE
        }
    }

    /** `$KDEHOME/share/config/kioslaverc`, else `$XDG_CONFIG_HOME/kioslaverc`, else `~/.config/kioslaverc`. */
    fun file(env: (String) -> String?, home: Path): Path {
        env("KDEHOME")?.takeIf { it.isNotBlank() }?.let { return Path.of(it, "share", "config", "kioslaverc") }
        val cfg = env("XDG_CONFIG_HOME")?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: home.resolve(".config")
        return cfg.resolve("kioslaverc")
    }

    fun read(env: (String) -> String?, home: Path): SystemPacInfo {
        val f = file(env, home)
        if (!Files.isRegularFile(f) || Files.size(f) > 1 shl 20) return SystemPacInfo.NONE
        return parse(Files.readString(f, Charsets.UTF_8))
    }
}
