package lh.app.vm

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import lh.script.api.ScriptLibraries
import lh.storage.AtomicFileWriter
import lh.storage.FolderItem
import lh.storage.Item
import lh.storage.Layout
import lh.storage.RequestItem
import java.nio.file.Files
import java.nio.file.Path

/** Where a library directory lives: the global one ([root] null), a collection ([folder] empty) or a folder of it. */
data class LibraryScope(val root: Path?, val folder: String = "") {
    val isGlobal get() = root == null
}

/**
 * An open script library file (an editor tab of its own: "Script: auth.js"). Plain Kotlin; saves with an atomic write.
 * [scriptDir] is where the file lives in the key space of the bundler (`/a/_scripts`, `global:/lib`): relative requires and the
 * library search of the file start there.
 */
class ScriptFileModel(val file: Path, val root: Path?, val scriptDir: String, val globalDir: Path, private val hiddenElsewhere: (String) -> Boolean = { false }) {
    data class State(val text: String, val saved: String, val error: String? = null, val missing: Boolean = false) { val dirty get() = text != saved }

    private val _state = MutableStateFlow(read())
    val state: StateFlow<State> = _state
    val dirty: Boolean get() = _state.value.dirty
    val title: String get() = file.fileName.toString()
    val scopeLabel: String get() = if (root == null) "Global" else root.fileName.toString() + scriptDir.substringBefore("/_scripts").let { if (it == "") "" else " / " + it.trim('/') }

    private fun read(): State {
        val t = try { Files.readString(file) } catch (_: java.nio.file.NoSuchFileException) { return State("", "", missing = true) } catch (e: Exception) { return State("", "", error = e.message) }
        return State(t, t)
    }

    fun update(text: String) { _state.update { it.copy(text = text) } }
    fun revert() { _state.value = read() }

    /** Reads the file again unless there are unsaved edits (it was changed on disk). */
    fun reloadIfClean() { if (!dirty) _state.value = read() }

    fun save(): Boolean = try {
        AtomicFileWriter().write(file, _state.value.text)
        _state.update { it.copy(saved = it.text, error = null, missing = false) }
        true
    } catch (e: Exception) { _state.update { it.copy(error = e.message ?: e.toString()) }; false }

    /** The name `require()` takes for this file from the scope of its own library directory, `lib/auth`. */
    val requireName: String get() {
        val libDir = libraryDirOf(file, root, globalDir) ?: return title
        return ScriptLibraries.nameOf(libDir, file)
    }

    /** The require call that reaches this file, qualified when a nearer library or a bundled module would hide the plain name. */
    fun requireSnippet(): String {
        val libDir = libraryDirOf(file, root, globalDir) ?: return "require('./$title')"
        val name = ScriptLibraries.nameOf(libDir, file)
        if (root == null) return if (name in ScriptLibraries.bundledNames || hiddenElsewhere(name)) "require('global:$name')" else "require('$name')"
        val origin = if (root == null) ScriptLibraries.Origin.GLOBAL else if (libDir == ScriptLibraries.libDirOf(root, "/")) ScriptLibraries.Origin.COLLECTION else ScriptLibraries.Origin.FOLDER
        val scopeDir = if (root == null) ScriptLibraries.GLOBAL_KEY + "/" else scopeDirOfLibrary(libDir, root)
        val visible = ScriptLibraries.visible(root, scopeDir, globalDir.takeIf { Files.isDirectory(it) || root == null })
        val first = visible.firstOrNull { it.name == name && it.shadowedBy == null }
        val me = visible.firstOrNull { it.file == file || runCatching { Files.isSameFile(it.file, file) }.getOrDefault(false) }
        val plain = me != null && first != null && me.file == first.file
        return if (plain) "require('$name')" else "require('${origin.label}:$name')"
    }

    companion object {
        /** The `_scripts` directory (or the global one) that contains [file], or null. */
        fun libraryDirOf(file: Path, root: Path?, globalDir: Path): Path? {
            val f = file.toAbsolutePath().normalize()
            if (root == null) return globalDir.toAbsolutePath().normalize().takeIf { f.startsWith(it) }
            var p: Path? = f.parent
            val r = root.toAbsolutePath().normalize()
            while (p != null && p.startsWith(r)) { if (p.fileName?.toString() == Layout.LIBRARIES_DIR) return p; p = p.parent }
            return null
        }

        /** The key-space directory a script in the folder owning [libDir] (`<root>/a/_scripts` -> `/a`) is in. */
        fun scopeDirOfLibrary(libDir: Path, root: Path): String {
            val rel = root.toAbsolutePath().normalize().relativize(libDir.toAbsolutePath().normalize().parent ?: libDir).joinToString("/") { it.toString() }
            return "/" + rel.trim('/')
        }

        /** The script directory of [file] in key space: `/a/_scripts/lib` for a collection file, `global:/lib` for a global one. */
        fun keyDirOf(file: Path, root: Path?, globalDir: Path): String {
            val f = file.toAbsolutePath().normalize()
            if (root == null) {
                val rel = globalDir.toAbsolutePath().normalize().relativize(f.parent ?: f).joinToString("/") { it.toString() }
                return ScriptLibraries.GLOBAL_KEY + "/" + rel.trim('/')
            }
            val rel = root.toAbsolutePath().normalize().relativize(f.parent ?: f).joinToString("/") { it.toString() }
            return "/" + rel.trim('/')
        }
    }
}

/** The open library file tabs. */
class ScriptFileTabs(val globalDir: Path) {
    /** True when a library of that name exists in an open collection or folder (it hides the global one there). Set by the controller. */
    @Volatile var nameTakenInCollections: (String) -> Boolean = { false }
    private val _tabs = MutableStateFlow<List<ScriptFileModel>>(emptyList())
    val tabs: StateFlow<List<ScriptFileModel>> = _tabs
    private val _reveal = MutableSharedFlow<ScriptFileModel>(extraBufferCapacity = 8)
    val reveal: SharedFlow<ScriptFileModel> = _reveal

    private fun norm(p: Path) = p.toAbsolutePath().normalize()

    /** Opens (or reveals) the tab of library [file]; [root] is its collection, null for a global library. */
    fun open(file: Path, root: Path?, reveal: Boolean = true): ScriptFileModel {
        val f = norm(file)
        _tabs.value.firstOrNull { it.file == f }?.let { if (reveal) _reveal.tryEmit(it); return it }
        val m = ScriptFileModel(f, root?.let(::norm), ScriptFileModel.keyDirOf(f, root, globalDir), globalDir) { nameTakenInCollections(it) }
        _tabs.update { it + m }
        if (reveal) _reveal.tryEmit(m)
        return m
    }

    fun find(file: Path): ScriptFileModel? = norm(file).let { f -> _tabs.value.firstOrNull { it.file == f } }
    fun close(m: ScriptFileModel) { _tabs.update { it - m } }
    fun closeFor(root: Path) { val r = norm(root); _tabs.update { l -> l.filterNot { it.root == r } } }
    fun closeUnder(dirOrFile: Path) { val p = norm(dirOrFile); _tabs.update { l -> l.filterNot { it.file.startsWith(p) } } }
    fun dirty(): List<ScriptFileModel> = _tabs.value.filter { it.dirty }
    fun toSession(): List<SessionScriptTab> = _tabs.value.map { SessionScriptTab(it.root?.toString().orEmpty(), it.file.toString()) }
}

/** Creating, renaming, deleting library files and finding who requires them. */
class ScriptLibraryOps(private val controller: AppController) {
    private fun globalDir() = controller.globalScriptsDir

    /** The `_scripts` directory of [scope] (the global directory for the global scope). */
    fun dirOf(scope: LibraryScope): Path = if (scope.root == null) globalDir() else controller.workspace.let { ScriptLibraries.libDirOf(scope.root, "/" + scope.folder.trim('/')) }

    private val validName = Regex("""[A-Za-z0-9_][A-Za-z0-9_.\- ]*(/[A-Za-z0-9_][A-Za-z0-9_.\- ]*)*""")

    /** Creates `<name>.js` (name may contain `/` for sub directories) with a small template. Returns the new file. */
    fun create(scope: LibraryScope, name: String): Path {
        val clean = name.trim().removeSuffix(".js").trim('/')
        require(clean.isNotEmpty() && validName.matches(clean) && clean.split('/').none { it == ".." || it == "." }) { "'$name' is not a valid library name (letters, digits, - _ . and / for folders)" }
        val dir = dirOf(scope)
        val file = dir.resolve("$clean.js").normalize()
        require(file.startsWith(dir.normalize())) { "the name escapes the libraries folder" }
        require(!Files.exists(file)) { "$clean.js already exists" }
        Files.createDirectories(file.parent)
        AtomicFileWriter().write(file, "// Library '$clean': require('$clean') from any script that can see this folder.\nmodule.exports = {\n};\n")
        return file
    }

    fun createDir(scope: LibraryScope, name: String): Path {
        val clean = name.trim().trim('/')
        require(clean.isNotEmpty() && validName.matches(clean) && clean.split('/').none { it == ".." || it == "." }) { "'$name' is not a valid folder name" }
        val d = dirOf(scope).resolve(clean).normalize()
        require(d.startsWith(dirOf(scope).normalize())) { "the name escapes the libraries folder" }
        Files.createDirectories(d)
        return d
    }

    /** Renames [file] (a file or directory) to [newName] within its parent. Returns the new path. */
    fun rename(file: Path, newName: String): Path {
        val n = newName.trim()
        require(n.isNotEmpty() && '/' !in n && '\\' !in n && n != ".." && n != ".") { "'$newName' is not a valid name" }
        val target = file.resolveSibling(if (Files.isRegularFile(file) && !n.contains('.')) "$n.js" else n)
        require(!Files.exists(target)) { "${target.fileName} already exists" }
        Files.move(file, target)
        return target
    }

    fun delete(file: Path) {
        if (Files.isDirectory(file)) Files.walk(file).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } } else Files.deleteIfExists(file)
    }

    fun duplicate(file: Path): Path {
        require(Files.isRegularFile(file)) { "only files can be duplicated" }
        val base = file.fileName.toString().substringBeforeLast('.'); val ext = file.fileName.toString().substringAfterLast('.', "js")
        var n = 1; var target = file.resolveSibling("$base-copy.$ext")
        while (Files.exists(target)) target = file.resolveSibling("$base-copy${++n}.$ext")
        Files.copy(file, target)
        return target
    }

    // ---- usages ---------------------------------------------------------------------------------------------

    /** Where a script lives. [phase] is `pre`/`post`/`tests`; [libFile] is set when the script is another library file. */
    data class ScriptSite(val root: Path?, val folder: String, val requestPath: String?, val phase: String?, val libFile: Path?, val label: String, val scriptDir: String, val code: String)

    /** Every script in the open collections and every library file (the global ones too). */
    fun allScripts(): List<ScriptSite> {
        val out = ArrayList<ScriptSite>()
        for (oc in controller.workspace.collections.value) {
            val r = oc.root; val cn = oc.name
            fun phases(scripts: lh.model.Scripts, folder: String, req: String?, label: String, dir: String) {
                listOf("pre" to scripts.pre, "post" to scripts.post, "tests" to scripts.tests).forEach { (ph, code) ->
                    if (!code.isNullOrBlank()) out += ScriptSite(r, folder, req, ph, null, "$label · ${phaseLabel(ph)}", dir, code)
                }
            }
            phases(oc.loaded.config.scripts, "", null, "$cn (collection)", "/")
            fun walk(items: List<Item>) {
                for (i in items) when (i) {
                    is FolderItem -> { phases(i.meta.scripts, i.path, null, "$cn / ${i.path}", "/" + i.path); walk(i.children) }
                    is RequestItem -> phases(i.request.scripts, i.path.substringBeforeLast('/', ""), i.path, "$cn / ${i.path.removeSuffix(Layout.REQUEST_SUFFIX)}", "/" + i.path.substringBeforeLast('/', "").trim('/'))
                }
            }
            walk(oc.loaded.items)
            libFiles(r).forEach { f -> out += ScriptSite(r, "", null, null, f, "$cn / ${r.relativize(f).joinToString("/")}", ScriptFileModel.keyDirOf(f, r, globalDir()), runCatching { Files.readString(f) }.getOrDefault("")) }
        }
        if (Files.isDirectory(globalDir())) Files.walk(globalDir()).use { s -> s.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".js") }.forEach { f ->
            out += ScriptSite(null, "", null, null, f, "Global / " + globalDir().relativize(f).joinToString("/"), ScriptFileModel.keyDirOf(f, null, globalDir()), runCatching { Files.readString(f) }.getOrDefault(""))
        } }
        return out
    }

    private fun libFiles(root: Path): List<Path> {
        val out = ArrayList<Path>()
        Files.walk(root).use { s -> s.filter { p -> Files.isDirectory(p) && p.fileName?.toString() == Layout.LIBRARIES_DIR && !root.relativize(p).any { it.toString().startsWith(".") } }
            .forEach { d -> Files.walk(d).use { w -> w.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".js") }.forEach { out.add(it) } } } }
        return out
    }

    fun phaseLabel(p: String) = when (p) { "pre" -> "pre-request"; "post" -> "post-response"; else -> "tests" }

    data class Usage(val site: ScriptSite, val line: Int, val spec: String)

    /** Scripts of the open collections (and library files) whose `require('...')` resolves to [file]. */
    fun usages(file: Path): List<Usage> {
        val target = runCatching { file.toRealPath() }.getOrDefault(file.toAbsolutePath().normalize())
        val out = ArrayList<Usage>()
        for (site in allScripts()) {
            if (site.libFile != null && runCatching { site.libFile.toRealPath() }.getOrNull() == target) continue
            val global = globalDir().takeIf { Files.isDirectory(it) }
            val root = site.root
            site.code.lineSequence().forEachIndexed { idx, line ->
                for (m in ScriptLibraries.REQUIRE_REGEX.findAll(line)) {
                    val spec = m.groupValues[2]
                    val hit = (ScriptLibraries.lookup(spec, site.scriptDir, root, global) as? ScriptLibraries.Lookup.File) ?: continue
                    if (runCatching { hit.path.toRealPath() }.getOrNull() == target) out += Usage(site, idx + 1, spec)
                }
            }
        }
        return out
    }
}

/** Editor support for `require()`: completion, go-to-file and diagnostics for the script at [scriptDir] of [root] (null: a global library). */
class RequireSupport(private val root: Path?, private val scriptDir: String, private val globalDir: Path?) {
    data class Candidate(val name: String, val origin: String, val detail: String, val shadowed: Boolean)

    private fun global(): Path? = globalDir?.takeIf { Files.isDirectory(it) }

    /** Libraries visible from here (nearest first) followed by the bundled modules. */
    fun candidates(): List<Candidate> {
        val libs = ScriptLibraries.visible(root, scriptDir, global()).map {
            Candidate(it.name, it.origin.label, if (it.shadowedBy != null) "${it.origin.label} library (hidden by ${it.shadowedBy})" else "${it.origin.label} library", it.shadowedBy != null)
        }
        val bundled = ScriptLibraries.bundledNames.filter { it != "assert/strict" && it != "path/posix" }.sorted().map { Candidate(it, "bundled", "bundled module", false) }
        return libs.filter { !it.shadowed } + bundled
    }

    /** `(start, end, spec)` of the literal of the `require('...')` call that contains [offset], or null. */
    fun specAt(text: String, offset: Int): Triple<Int, Int, String>? {
        for (m in ScriptLibraries.REQUIRE_REGEX.findAll(text)) {
            val g = m.groups[2] ?: continue
            if (offset in g.range.first..(g.range.last + 1)) return Triple(g.range.first, g.range.last + 1, g.value)
        }
        return null
    }

    /** The file [spec] resolves to (a library or a relative module), or null for bundled modules and misses. */
    fun fileFor(spec: String): Path? = (ScriptLibraries.lookup(spec, scriptDir, root, global()) as? ScriptLibraries.Lookup.File)?.path

    /** `(line 1-based, message)` for every require that cannot be resolved (bundled modules and libraries resolve). */
    fun problems(text: String): List<Pair<Int, String>> {
        val out = ArrayList<Pair<Int, String>>()
        text.lineSequence().forEachIndexed { i, line ->
            for (m in ScriptLibraries.REQUIRE_REGEX.findAll(line)) {
                val spec = m.groupValues[2]
                val r = ScriptLibraries.lookup(spec, scriptDir, root, global())
                if (r is ScriptLibraries.Lookup.Missing) out += (i + 1) to r.message
            }
        }
        return out
    }
}
