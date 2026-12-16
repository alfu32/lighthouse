package lh.script.api

import java.nio.file.Files
import java.nio.file.Path

/**
 * Script libraries: `*.js` / `*.json` modules a script can `require()` by a bare name. They live in a `_scripts/` directory of the
 * collection root (collection level), of any folder (folder level) and, outside the collection, in a user-chosen global directory.
 *
 * Resolution of a bare `require('lib/x')` (not a bundled module name), from a script in directory `/a/b` of the collection: the
 * libraries of `/a/b`, then `/a`, then the collection root, then the global directory; the first hit wins. `global:x`,
 * `collection:x` and `folder:x` search one level only. Libraries are confined to their own directory (no `..`, no symlink escape).
 * A global library can only reach other global libraries.
 */
object ScriptLibraries {
    /** Directory name of a folder's or collection's libraries (`scripts/` could be a user's request folder, so an underscore name is used). */
    const val DIR = "_scripts"
    /** Key-space prefix of files of the global directory inside a bundle (`global:/auth.js`). */
    const val GLOBAL_KEY = "global:"
    const val MAX_BYTES = 1_048_576L
    private val EXTENSIONS = listOf("", ".js", ".json", "/index.js")

    enum class Origin(val label: String) { FOLDER("folder"), COLLECTION("collection"), GLOBAL("global") }

    /** One searched library directory: [dir] is the directory in key space (`/a` = folder a, `/` = collection root, `global:/`). */
    data class SearchDir(val origin: Origin, val dir: String, val path: Path)

    /** A resolved library file. [key] is its key in the bundle (`/a/_scripts/x.js` or `global:/x.js`), [name] what `require` takes. */
    data class Hit(val origin: Origin, val key: String, val file: Path, val name: String)

    /** Names `require()` resolves to bundled modules first; a library of one of these names is shadowed. */
    val bundledNames: Set<String> get() = ScriptBundle.builtinNames

    fun isGlobalKey(dir: String) = dir.startsWith(GLOBAL_KEY)

    /** The libraries directory of key-space directory [dir] (`/a` -> `<root>/a/_scripts`). */
    fun libDirOf(root: Path, dir: String): Path = root.resolve(dir.trim('/')).resolve(DIR)

    /** The directory whose libraries a file at key-space [fileDir] belongs to (inside `/a/_scripts/x` -> `/a`; elsewhere the dir itself). */
    fun scopeDirOf(fileDir: String): String {
        if (isGlobalKey(fileDir)) return GLOBAL_KEY + "/"
        val segs = fileDir.split('/').filter { it.isNotEmpty() }
        val i = segs.indexOf(DIR)
        return "/" + (if (i >= 0) segs.subList(0, i) else segs).joinToString("/")
    }

    /** Directories searched for a bare require from [scriptDir]: innermost folder first, collection root, then global (when [only] allows). */
    fun searchPath(root: Path?, scriptDir: String, global: Path?, only: Origin? = null): List<SearchDir> {
        val out = ArrayList<SearchDir>()
        if (isGlobalKey(scriptDir)) {
            if (global != null && (only == null || only == Origin.GLOBAL)) out += SearchDir(Origin.GLOBAL, GLOBAL_KEY + "/", global)
            return out
        }
        if (root != null) {
            val segs = scopeDirOf(scriptDir).split('/').filter { it.isNotEmpty() }
            for (n in segs.size downTo 0) {
                val dir = "/" + segs.subList(0, n).joinToString("/")
                val origin = if (n == 0) Origin.COLLECTION else Origin.FOLDER
                if (only == null || only == origin) out += SearchDir(origin, dir, libDirOf(root, dir))
            }
        }
        if (global != null && (only == null || only == Origin.GLOBAL)) out += SearchDir(Origin.GLOBAL, GLOBAL_KEY + "/", global)
        return out
    }

    /** Human readable search path for error messages. */
    fun describe(path: List<SearchDir>): String =
        if (path.isEmpty()) "(no library directories)" else path.joinToString(", ") { "${it.origin.label}:${it.path.toString().replace('\\', '/')}" }  // forward slashes on every platform

    /**
     * Resolves a bare [spec] (optionally prefixed `global:`, `collection:`, `folder:`) from [scriptDir]. Returns null when nothing matches; throws
     * [ModuleResolutionException] for unsafe specs, symlink escapes or oversized files.
     */
    fun resolve(spec: String, scriptDir: String, root: Path?, global: Path?): Hit? {
        var name = spec; var only: Origin? = null
        for (o in Origin.entries) if (spec.startsWith(o.label + ":")) { only = o; name = spec.substring(o.label.length + 1); break }
        if (name.isBlank()) return null
        val parts = name.split('/')
        if (parts.any { it == ".." || it == "." || it.isEmpty() } || name.contains('\\') || name.contains('\u0000')) throw ModuleResolutionException("require('$spec'): invalid library name")
        if (isGlobalKey(scriptDir) && only != null && only != Origin.GLOBAL) return null
        for (d in searchPath(root, scriptDir, global, only)) {
            val real = runCatching { d.path.toRealPath() }.getOrNull() ?: continue
            for (ext in EXTENSIONS) {
                val rel = name + ext
                val p = real.resolve(rel).normalize()
                if (!p.startsWith(real) || !Files.isRegularFile(p)) continue
                val rp = p.toRealPath()
                if (!rp.startsWith(real)) throw ModuleResolutionException("require('$spec'): symlink escapes the library folder")
                if (Files.size(rp) > MAX_BYTES) throw ModuleResolutionException("require('$spec'): file too large (limit $MAX_BYTES bytes)")
                val key = if (d.origin == Origin.GLOBAL) "$GLOBAL_KEY/$rel" else d.dir.trimEnd('/') + "/$DIR/$rel"
                return Hit(d.origin, key, rp, name)
            }
        }
        return null
    }

    /** The require names of all library files below [libDir] (`lib/auth`, `util`, `data.json`), sorted. */
    fun names(libDir: Path): List<String> {
        if (!Files.isDirectory(libDir)) return emptyList()
        return Files.walk(libDir).use { s ->
            s.filter { Files.isRegularFile(it) && (it.fileName.toString().endsWith(".js") || it.fileName.toString().endsWith(".json")) }
                .map { nameOf(libDir, it) }.sorted().toList()
        }
    }

    /** The name `require()` takes for library file [file] below [libDir]: no `.js`, `index.js` stands for its directory. */
    fun nameOf(libDir: Path, file: Path): String {
        val rel = libDir.relativize(file).joinToString("/") { it.toString() }
        return when {
            rel.endsWith("/index.js") -> rel.removeSuffix("/index.js")
            rel.endsWith(".js") -> rel.removeSuffix(".js")
            else -> rel
        }
    }

    /** A library visible from a script, with [shadowedBy] set when a nearer library or a bundled module of the same name hides it. */
    data class Visible(val name: String, val origin: Origin, val file: Path, val shadowedBy: String? = null)

    /** Every library visible from [scriptDir] in search order, with shadowing resolved (what completion and the Scripts tree show). */
    fun visible(root: Path?, scriptDir: String, global: Path?): List<Visible> {
        val seen = HashMap<String, Origin>()
        val out = ArrayList<Visible>()
        for (d in searchPath(root, scriptDir, global)) {
            for (n in names(d.path)) {
                val file = listOf("", ".js", ".json", "/index.js").map { d.path.resolve(n + it) }.firstOrNull { Files.isRegularFile(it) } ?: continue
                val shadow = when {
                    n in bundledNames -> "bundled module"
                    seen[n] != null -> seen.getValue(n).label + " library"
                    else -> null
                }
                if (n !in seen) seen[n] = d.origin
                out += Visible(n, d.origin, file, shadow)
            }
        }
        return out
    }

    /** Matches the string literal of `require('...')` calls (the same scan the bundler uses). */
    val REQUIRE_REGEX = Regex("""\brequire\s*\(\s*(["'`])([^"'`\n]+)\1\s*\)""")

    /** What a `require(spec)` from a script in [scriptDir] reaches: a bundled module, a file, or nothing ([Missing.message] is the error the script would get). */
    sealed interface Lookup {
        data object Bundled : Lookup
        data class File(val path: Path, val origin: Origin?) : Lookup
        data class Missing(val message: String) : Lookup
    }

    /** The static resolution the bundler performs, for tooling (go to definition, diagnostics, find usages). Never throws. */
    fun lookup(rawSpec: String, scriptDir: String, root: Path?, global: Path?): Lookup {
        val spec = rawSpec.removePrefix("node:")
        val opts = SessionOptions(collectionRoot = root, globalLibraries = global)
        try {
            if (spec.startsWith("./") || spec.startsWith("../") || spec.startsWith("/")) {
                val (key, _) = ScriptBundle.resolveLocal(spec, scriptDir, opts) ?: return Lookup.Missing("Cannot find module '$spec'")
                val base = (if (isGlobalKey(key)) global else root) ?: return Lookup.Missing("Cannot find module '$spec'")
                return Lookup.File(base.resolve(key.removePrefix(GLOBAL_KEY).trimStart('/')), if (isGlobalKey(key)) Origin.GLOBAL else null)
            }
            if (spec in bundledNames) return Lookup.Bundled
            resolve(spec, scriptDir, root, global)?.let { return Lookup.File(it.file, it.origin) }
            val only = Origin.entries.firstOrNull { spec.startsWith(it.label + ":") }
            return Lookup.Missing("Cannot find module '$spec'. Searched libraries: ${describe(searchPath(root, scriptDir, global, only))}.")
        } catch (e: ModuleResolutionException) { return Lookup.Missing(e.message ?: "cannot resolve '$spec'") }
    }
}
