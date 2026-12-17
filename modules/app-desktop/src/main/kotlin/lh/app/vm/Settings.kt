package lh.app.vm

import kotlinx.serialization.Serializable
import lh.model.LhYaml
import lh.storage.AtomicFileWriter
import java.nio.file.Files
import java.nio.file.Path

/** Location of per-user state (`~/.lighthouse`). `-Dlh.home=...` overrides it (tests, screenshots). */
object AppDirs {
    val home: Path get() = Path.of(System.getProperty("lh.home") ?: (System.getProperty("user.home") + "/.lighthouse"))
    val settingsFile: Path get() = home.resolve("settings.yaml")
    val recentsFile: Path get() = home.resolve("recent.json")
    val historyFile: Path get() = home.resolve("history.json")
    val keystoreFile: Path get() = home.resolve("master.key")
    val tokensFile: Path get() = home.resolve("tokens.enc")
    /** The user's global variables (same YAML shape as an environment file). */
    val globalsFile: Path get() = home.resolve("globals.yaml")
}

@Serializable
data class SessionTab(val collection: String, val path: String)

/** An open collection/folder settings tab ([folder] empty = the collection itself). */
/** An open script library file tab ([collection] empty = a global library). */
@Serializable
data class SessionScriptTab(val collection: String, val file: String)

@Serializable
data class SessionScopeTab(val collection: String, val folder: String = "")

/** The bundled code font (JetBrains Mono, SIL OFL 1.1). */
const val DEFAULT_CODE_FONT_FAMILY = "JetBrains Mono"

/** Contents of `~/.lighthouse/settings.yaml` (FR-UI-07). Every field has a default so older files keep loading. */
@Serializable
data class AppSettings(
    /** `system`, `light` or `dark`. */
    val theme: String = "system",
    val collections: List<String> = emptyList(),
    val tabs: List<SessionTab> = emptyList(),
    val activeTab: Int = -1,
    /** Collection root -> name of its active environment. */
    val environments: Map<String, String> = emptyMap(),
    val windowWidth: Int = 1360,
    val windowHeight: Int = 860,
    val sidebarWidth: Int = 300,
    /** true = response below the request, false = side by side. */
    val responseBelow: Boolean = true,
    val editorFontSize: Int = 13,
    /** Code font family; a family that is not installed falls back to the bundled JetBrains Mono. */
    val editorFontFamily: String = DEFAULT_CODE_FONT_FAMILY,
    val maxHistory: Int = 500,
    /** Collection root -> KeePass database bound to it (paths only: the master password is never stored). */
    val keepass: Map<String, KeePassBinding> = emptyMap(),
    /** Minutes of inactivity before a KeePass database locks itself; 0 disables auto-lock. */
    val keepassIdleMinutes: Int = 5,
    /** Seconds before a copied secret is wiped from the clipboard; 0 keeps it. */
    val clipboardClearSeconds: Int = 20,
    /** Collections whose scripts the user allowed to run (03 §10). Paths of collection roots. */
    val trustedCollections: List<String> = emptyList(),
    /** Collection/folder settings tabs that were open (restored with [tabs]). */
    val scopeTabs: List<SessionScopeTab> = emptyList(),
    /** Raw-text editing of headers instead of the table (remembered per user). */
    val headersTextMode: Boolean = false,
    /** Raw-text editing of variables instead of the table. */
    val varsTextMode: Boolean = false,
    /** `properties` or `yaml`: the text syntax used for variables in text mode. */
    val varsTextFormat: String = "properties",
    /** Menu, buttons and window controls share one title bar (custom window decorations). Off: native title bar with the buttons in a row below it. Read at start-up. */
    val combinedTitleBar: Boolean = true,
    /** Scripts that set a global (`lh.globals.set`, `pm.globals.set`, `bru.setGlobalEnvVar`) change the saved globals; off: only in memory. */
    val scriptsChangeGlobals: Boolean = true,
    /** Open/save dialogs are the operating system's own (Windows, macOS, GTK); off: Swing's file chooser everywhere. */
    val useSystemFileDialogs: Boolean = true,
    /** The selected sidebar tab (`collections`, `variables`, `scripts`, `history`). */
    val sidebarTab: String = "collections",
    /** Sidebar tree id -> keys of the expanded nodes (restored with the session). */
    val sidebarExpanded: Map<String, List<String>> = emptyMap(),
    /** Open script library file tabs. */
    val scriptTabs: List<SessionScriptTab> = emptyList(),
    /** Dialog purpose key -> the folder last used for it. */
    val lastDirs: Map<String, String> = emptyMap(),
    /** JDBC driver JARs the user added (Preferences > Database drivers). Paths only; loaded at start-up, never from a collection. */
    val driverJars: List<String> = emptyList(),
)

class SettingsStore(
    val file: Path = AppDirs.settingsFile,
    private val writer: AtomicFileWriter = AtomicFileWriter(),
) {
    fun load(): AppSettings {
        if (!Files.isRegularFile(file)) return AppSettings()
        return try { LhYaml.decode(AppSettings.serializer(), Files.readString(file)) } catch (_: Exception) { AppSettings() }
    }

    fun save(settings: AppSettings) {
        Files.createDirectories(file.parent)
        writer.write(file, LhYaml.encode(AppSettings.serializer(), settings))
    }
}

enum class ThemeMode(val id: String, val label: String) {
    SYSTEM("system", "System"), LIGHT("light", "Light"), DARK("dark", "Dark");

    /** @param systemDark whether the operating system currently prefers a dark theme. */
    fun isDark(systemDark: Boolean): Boolean = when (this) { SYSTEM -> systemDark; LIGHT -> false; DARK -> true }

    companion object {
        fun of(id: String): ThemeMode = entries.firstOrNull { it.id == id } ?: SYSTEM

        /** Heuristic without spawning processes: `GTK_THEME=...dark`, `LH_THEME=dark`. Defaults to light. */
        fun detectSystemDark(env: Map<String, String> = System.getenv()): Boolean =
            env["LH_THEME"]?.equals("dark", true) ?: (env["GTK_THEME"]?.contains("dark", true) ?: false)
    }
}
