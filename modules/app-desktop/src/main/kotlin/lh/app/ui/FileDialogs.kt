package lh.app.ui

import lh.app.vm.AppController
import java.awt.Component
import java.awt.EventQueue
import java.awt.GraphicsEnvironment
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Level
import java.util.logging.Logger
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.filechooser.FileNameExtensionFilter

/** Where a file dialog is used: the last folder is remembered per purpose (persisted in the settings). */
enum class FilePurpose(val key: String) {
    OPEN_COLLECTION("open-collection"),
    NEW_COLLECTION("new-collection"),
    IMPORT("import"),
    IMPORT_TARGET("import-target"),
    EXPORT("export"),
    SAVE_RESPONSE("save-response"),
    CERTIFICATE("certificate"),
    KEEPASS_DB("keepass-db"),
    KEEPASS_KEY("keepass-key"),
    PROTO_FILE("proto-file"),
    PROTO_IMPORT_DIR("proto-import-dir"),
    BODY_FILE("body-file"),
    DATA_FILE("data-file"),
    RUNNER_REPORT("runner-report"),
    ENV_IMPORT("env-import"),
    ENV_EXPORT("env-export"),
    GLOBALS("globals"),
    CODEGEN_OUTPUT("codegen-output"),
    MOCK_SPEC("mock-spec"),
    MOCK_IDP("mock-idp"),
    WSDL("wsdl"),
    GRAPHQL_SCHEMA("graphql-schema"),
    AI_IMAGE("ai-image"),
    DATABASE_FILE("database-file"),
    JDBC_DRIVER("jdbc-driver"),
    SQL_EXPORT("sql-export"),
    PAC_FILE("pac-file"),
}

/** A file-type filter: [extensions] without dots (e.g. `yaml`, `yml`). */
data class FileTypeFilter(val description: String, val extensions: List<String>) {
    constructor(description: String, vararg ext: String) : this(description, ext.toList())
}

enum class DialogKind { OPEN_FILE, SAVE_FILE, CHOOSE_FOLDER }

/** What a backend is asked to show. [startDir] is already resolved (never null, exists). */
data class FileDialogRequest(
    val purpose: FilePurpose,
    val kind: DialogKind,
    val title: String,
    val startDir: Path,
    val filters: List<FileTypeFilter> = emptyList(),
    val multi: Boolean = false,
    val suggestedName: String? = null,
)

/** One way of showing a file dialog. [show] returns the chosen paths, or null when the user cancelled. Called on the EDT. */
interface FileDialogBackend {
    val name: String
    /** The dialog itself asks before replacing an existing file (so [FileDialogs] must not ask again). */
    val confirmsOverwrite: Boolean
    fun show(owner: Component?, request: FileDialogRequest): List<Path>?
}

/** Swing's own [JFileChooser]: the fallback, and the choice when "Use system file dialogs" is off. It does not ask about overwriting. */
class SwingFileDialogBackend : FileDialogBackend {
    override val name = "swing"
    override val confirmsOverwrite = false
    override fun show(owner: Component?, request: FileDialogRequest): List<Path>? {
        val fc = JFileChooser(request.startDir.toFile()).apply {
            dialogTitle = request.title
            isMultiSelectionEnabled = request.multi
            fileSelectionMode = if (request.kind == DialogKind.CHOOSE_FOLDER) JFileChooser.DIRECTORIES_ONLY else JFileChooser.FILES_ONLY
            request.filters.forEach { addChoosableFileFilter(FileNameExtensionFilter(it.description, *it.extensions.toTypedArray())) }
            request.filters.firstOrNull()?.let { fileFilter = choosableFileFilters.first { f -> f.description == it.description } }
            request.suggestedName?.let { selectedFile = File(request.startDir.toFile(), it) }
        }
        val rc = if (request.kind == DialogKind.SAVE_FILE) fc.showSaveDialog(owner) else fc.showOpenDialog(owner)
        if (rc != JFileChooser.APPROVE_OPTION) return null
        return if (request.multi) fc.selectedFiles.map { it.toPath() } else listOf(fc.selectedFile.toPath())
    }
}

/**
 * The operating system's dialog through FlatLaf's `SystemFileChooser`: Windows IFileDialog, macOS NSOpenPanel/NSSavePanel and GTK 3 on
 * Linux, all called in-process through FlatLaf's bundled shared library (no external program is started). Where no native dialog is
 * available (Wayland-native toolkit, no GTK 3, an architecture without a bundled library) FlatLaf itself shows a Swing dialog.
 * FlatLaf classes are only touched inside [show], never at class-init time, so headless unit tests load this class safely.
 */
class SystemFileDialogBackend : FileDialogBackend {
    override val name = "system"
    /** Windows, macOS, GTK and FlatLaf's own Swing fallback all ask before replacing a file. */
    override val confirmsOverwrite = true

    override fun show(owner: Component?, request: FileDialogRequest): List<Path>? {
        val fc = com.formdev.flatlaf.util.SystemFileChooser(request.startDir.toFile())
        fc.dialogTitle = request.title
        fc.isMultiSelectionEnabled = request.multi
        fc.fileSelectionMode = if (request.kind == DialogKind.CHOOSE_FOLDER)
            com.formdev.flatlaf.util.SystemFileChooser.DIRECTORIES_ONLY else com.formdev.flatlaf.util.SystemFileChooser.FILES_ONLY
        val made = request.filters.map { com.formdev.flatlaf.util.SystemFileChooser.FileNameExtensionFilter(it.description, *it.extensions.toTypedArray()) }
        made.forEach { fc.addChoosableFileFilter(it) }
        made.firstOrNull()?.let { fc.fileFilter = it }
        request.suggestedName?.let { fc.selectedFile = File(request.startDir.toFile(), it) }
        if (request.kind == DialogKind.SAVE_FILE) request.filters.firstOrNull()?.extensions?.firstOrNull()?.let {
            fc.putPlatformProperty(com.formdev.flatlaf.util.SystemFileChooser.WINDOWS_DEFAULT_EXTENSION, it)
        }
        val rc = if (request.kind == DialogKind.SAVE_FILE) fc.showSaveDialog(owner) else fc.showOpenDialog(owner)
        if (rc != com.formdev.flatlaf.util.SystemFileChooser.APPROVE_OPTION) return null
        return if (request.multi) fc.selectedFiles.map { it.toPath() } else listOf(fc.selectedFile.toPath())
    }

    companion object {
        /** True when FlatLaf would show a real native dialog on this machine (otherwise it shows its Swing one). Needs a display on Linux. */
        fun nativeAvailable(): Boolean = try {
            val os = System.getProperty("os.name").lowercase()
            when {
                !com.formdev.flatlaf.FlatSystemProperties.getBoolean("flatlaf.useSystemFileChooser", true) -> false
                os.contains("win") -> com.formdev.flatlaf.ui.FlatNativeWindowsLibrary.isLoaded()
                os.contains("mac") -> com.formdev.flatlaf.ui.FlatNativeMacLibrary.isLoaded()
                os.contains("linux") -> com.formdev.flatlaf.ui.FlatNativeLinuxLibrary.isLoaded() && com.formdev.flatlaf.ui.FlatNativeLinuxLibrary.isGtk3Available() &&
                    !java.awt.Toolkit.getDefaultToolkit().javaClass.name.endsWith(".WLToolkit")
                else -> false
            }
        } catch (_: Throwable) { false }
    }
}

/** Per-user state the dialogs need: the switch, the remembered folders and a fallback folder. */
interface FileDialogPrefs {
    val useSystem: Boolean
    fun lastDir(key: String): Path?
    fun rememberDir(key: String, dir: Path)
    /** Used when nothing is remembered for a purpose: normally the active collection's folder. */
    fun fallbackDir(): Path?
}

class InMemoryFileDialogPrefs(override var useSystem: Boolean = true, var fallback: Path? = null) : FileDialogPrefs {
    val dirs = HashMap<String, Path>()
    override fun lastDir(key: String): Path? = dirs[key]
    override fun rememberDir(key: String, dir: Path) { dirs[key] = dir }
    override fun fallbackDir(): Path? = fallback
}

class ControllerFileDialogPrefs(private val controller: AppController) : FileDialogPrefs {
    override val useSystem: Boolean get() = controller.settings.value.useSystemFileDialogs
    override fun lastDir(key: String): Path? = controller.settings.value.lastDirs[key]?.let { runCatching { Path.of(it) }.getOrNull() }
    override fun rememberDir(key: String, dir: Path) {
        val s = dir.toString()
        if (controller.settings.value.lastDirs[key] != s) controller.updateSettings { it.copy(lastDirs = it.lastDirs + (key to s)) }
    }
    override fun fallbackDir(): Path? = controller.workspace.activeRoot.value
}

/**
 * Every file/folder dialog of the app goes through here (call on the EDT). Uses the operating system's dialog unless the user turned
 * "Use system file dialogs" off; a native dialog that is unavailable or throws falls back to Swing's (logged once). The folder of the
 * last selection is remembered per [FilePurpose]. Save dialogs append the first filter's extension when none was typed and ask
 * before replacing a file exactly once.
 */
object FileDialogs {
    private val log = Logger.getLogger("lh.app.ui.FileDialogs")

    /** Test seam: when set it is used for every dialog (tests stub only this). */
    @Volatile var backend: FileDialogBackend? = null
    @Volatile var prefs: FileDialogPrefs = InMemoryFileDialogPrefs()
    /** Test seam for the "replace it?" question of a backend that does not ask itself. */
    @Volatile var confirmOverwrite: (Component?, Path) -> Boolean = { owner, path ->
        JOptionPane.showConfirmDialog(owner, "$path already exists.\nDo you want to replace it?", "Confirm save", JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.YES_OPTION
    }

    /** The two real backends (replaceable in tests to prove the fallback; [backend] overrides both). */
    @Volatile internal var swingBackend: FileDialogBackend = SwingFileDialogBackend()
    @Volatile internal var systemBackend: FileDialogBackend = SystemFileDialogBackend()
    @Volatile internal var systemFailed = false
    @Volatile private var loggedFallback = false

    /** Test helper: forget a native failure and restore the real backends. */
    internal fun resetForTests() { backend = null; prefs = InMemoryFileDialogPrefs(); systemFailed = false; loggedFallback = false; swingBackend = SwingFileDialogBackend(); systemBackend = SystemFileDialogBackend() }

    fun bind(controller: AppController) { prefs = ControllerFileDialogPrefs(controller) }

    fun openFile(owner: Component?, purpose: FilePurpose, title: String, filters: List<FileTypeFilter> = emptyList(), initial: Path? = null): Path? =
        run(owner, purpose, DialogKind.OPEN_FILE, title, filters, false, null, initial)?.firstOrNull()

    fun openFiles(owner: Component?, purpose: FilePurpose, title: String, filters: List<FileTypeFilter> = emptyList(), initial: Path? = null): List<Path>? =
        run(owner, purpose, DialogKind.OPEN_FILE, title, filters, true, null, initial)

    fun chooseFolder(owner: Component?, purpose: FilePurpose, title: String, initial: Path? = null): Path? =
        run(owner, purpose, DialogKind.CHOOSE_FOLDER, title, emptyList(), false, null, initial)?.firstOrNull()

    fun chooseFolders(owner: Component?, purpose: FilePurpose, title: String, initial: Path? = null): List<Path>? =
        run(owner, purpose, DialogKind.CHOOSE_FOLDER, title, emptyList(), true, null, initial)

    fun saveFile(owner: Component?, purpose: FilePurpose, title: String, suggestedName: String, filters: List<FileTypeFilter> = emptyList(), initial: Path? = null): Path? =
        run(owner, purpose, DialogKind.SAVE_FILE, title, filters, false, suggestedName, initial)?.firstOrNull()

    private fun run(owner: Component?, purpose: FilePurpose, kind: DialogKind, title: String, filters: List<FileTypeFilter>, multi: Boolean, suggested: String?, initial: Path?): List<Path>? {
        if (!EventQueue.isDispatchThread() && !GraphicsEnvironment.isHeadless()) {
            var out: List<Path>? = null
            EventQueue.invokeAndWait { out = run(owner, purpose, kind, title, filters, multi, suggested, initial) }
            return out
        }
        val request = FileDialogRequest(purpose, kind, title, startDir(purpose, initial), filters, multi, suggested)
        val (chosen, used) = show(owner, request)
        if (chosen == null || chosen.isEmpty()) return null
        var result = chosen
        if (kind == DialogKind.SAVE_FILE) {
            val picked = chosen.first()
            val named = withExtension(picked, filters)
            val appended = named != picked
            // The dialog asked about the name the user typed; a name we completed with the extension was not asked about.
            if (Files.exists(named) && (appended || !used.confirmsOverwrite) && !confirmOverwrite(owner, named)) return null
            result = listOf(named)
        }
        val first = result.first()
        first.toAbsolutePath().parent?.let { runCatching { prefs.rememberDir(purpose.key, it) } }
        return result
    }

    /** The backend to use right now and the paths it returned; a native failure switches to Swing for the rest of the session. */
    private fun show(owner: Component?, request: FileDialogRequest): Pair<List<Path>?, FileDialogBackend> {
        val forced = backend
        if (forced != null) return forced.show(owner, request) to forced
        val swing = swingBackend
        if (!prefs.useSystem || systemFailed) return swing.show(owner, request) to swing
        val primary = systemBackend
        return try {
            primary.show(owner, request) to primary
        } catch (t: Throwable) {
            if (t is VirtualMachineError) throw t
            systemFailed = true
            if (!loggedFallback) { loggedFallback = true; log.log(Level.WARNING, "System file dialog failed; using the Swing file dialog instead", t) }
            swing.show(owner, request) to swing
        }
    }

    /** [picked] with the default extension (first extension of the first filter) when the name has none. */
    fun withExtension(picked: Path, filters: List<FileTypeFilter>): Path {
        val ext = filters.firstOrNull()?.extensions?.firstOrNull { it.isNotBlank() && it != "*" } ?: return picked
        val name = picked.fileName?.toString() ?: return picked
        if (name.contains('.')) return picked
        return picked.resolveSibling("$name.$ext")
    }

    /** Remembered folder of the purpose, else [initial]'s folder, else the active collection's folder, else the home folder. */
    fun startDir(purpose: FilePurpose, initial: Path?): Path {
        fun usable(p: Path?): Path? = p?.takeIf { Files.isDirectory(it) }
        val init = initial?.let { if (Files.isDirectory(it)) it else it.toAbsolutePath().parent }
        return usable(init) ?: usable(prefs.lastDir(purpose.key)) ?: usable(prefs.fallbackDir()) ?: Path.of(System.getProperty("user.home"))
    }
}
