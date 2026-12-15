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
}

@Serializable
data class SessionTab(val collection: String, val path: String)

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
    val maxHistory: Int = 500,
    /** Collection root -> KeePass database bound to it (paths only: the master password is never stored). */
    val keepass: Map<String, KeePassBinding> = emptyMap(),
    /** Minutes of inactivity before a KeePass database locks itself; 0 disables auto-lock. */
    val keepassIdleMinutes: Int = 5,
    /** Seconds before a copied secret is wiped from the clipboard; 0 keeps it. */
    val clipboardClearSeconds: Int = 20,
    /** Collections whose scripts the user allowed to run (03 §10). Paths of collection roots. */
    val trustedCollections: List<String> = emptyList(),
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
