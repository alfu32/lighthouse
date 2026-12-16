package lh.storage

import lh.model.LhYaml
import lh.model.Request
import java.nio.file.Files
import java.nio.file.Path

class CollectionNotFoundException(root: Path) : Exception("not a Lighthouse collection (missing ${Layout.COLLECTION_FILE}): $root")

/**
 * Reads and writes collections on disk (FR-WS-01..08). All writes are atomic ([AtomicFileWriter]).
 * A malformed file never fails the whole load: it is skipped and reported in [LoadedCollection.diagnostics].
 */
class CollectionRepository(private val writer: AtomicFileWriter = AtomicFileWriter()) {

    // ---- collections ----------------------------------------------------------------------

    fun isCollection(root: Path) = Files.isRegularFile(root.resolve(Layout.COLLECTION_FILE))

    fun create(root: Path, name: String): LoadedCollection {
        Files.createDirectories(root)
        require(!isCollection(root)) { "collection already exists in $root" }
        saveConfig(root, CollectionConfig(name = name))
        GitIgnore.ensure(root)
        return load(root)
    }

    fun saveConfig(root: Path, config: CollectionConfig) =
        writer.write(root.resolve(Layout.COLLECTION_FILE), LhYaml.encode(CollectionConfig.serializer(), config))

    fun load(root: Path): LoadedCollection {
        val configFile = root.resolve(Layout.COLLECTION_FILE)
        if (!Files.isRegularFile(configFile)) throw CollectionNotFoundException(root)
        val diagnostics = mutableListOf<Diagnostic>()
        val config = LhYaml.decode(CollectionConfig.serializer(), Files.readString(configFile))
        BaseUrls.problem(config.baseUrl)?.let { diagnostics += Diagnostic(Layout.COLLECTION_FILE, "baseUrl $it") }
        val items = loadChildren(root.toAbsolutePath().normalize(), root.toAbsolutePath().normalize(), FolderMetaOrEmpty(root, diagnostics), diagnostics, atRoot = true)
        return LoadedCollection(root.toAbsolutePath().normalize(), config, items, diagnostics)
    }

    private fun FolderMetaOrEmpty(dir: Path, diagnostics: MutableList<Diagnostic>): FolderMeta = readFolderMeta(dir, dir, diagnostics)

    private fun readFolderMeta(root: Path, dir: Path, diagnostics: MutableList<Diagnostic>): FolderMeta {
        val f = dir.resolve(Layout.FOLDER_FILE)
        if (!Files.isRegularFile(f)) return FolderMeta()
        return try {
            LhYaml.decode(FolderMeta.serializer(), Files.readString(f)).also { m ->
                BaseUrls.problem(m.baseUrl)?.let { diagnostics += Diagnostic(Layout.relativePosix(root, f), "baseUrl $it") }
            }
        } catch (e: Exception) {
            diagnostics += Diagnostic(Layout.relativePosix(root, f), "invalid folder metadata: ${e.message?.lineSequence()?.firstOrNull()}", Diagnostic.Severity.ERROR)
            FolderMeta()
        }
    }

    private fun loadChildren(root: Path, dir: Path, meta: FolderMeta, diagnostics: MutableList<Diagnostic>, atRoot: Boolean): List<Item> {
        val entries = Files.list(dir).use { it.toList() }
        val folders = mutableListOf<FolderItem>()
        val requests = mutableListOf<RequestItem>()
        for (p in entries) {
            val fileName = p.fileName.toString()
            when {
                Files.isDirectory(p) -> {
                    if (Layout.isIgnoredDir(fileName, atRoot)) continue
                    val fm = readFolderMeta(root, p, diagnostics)
                    folders += FolderItem(Layout.relativePosix(root, p), fm, loadChildren(root, p, fm, diagnostics, atRoot = false))
                }
                fileName.endsWith(Layout.REQUEST_SUFFIX) && !AtomicFileWriter.isTemp(p) -> {
                    val rel = Layout.relativePosix(root, p)
                    try {
                        val req = LhYaml.decodeRequest(Files.readString(p))
                        requests += RequestItem(rel, req, loadExamples(root, rel, diagnostics))
                    } catch (e: Exception) {
                        diagnostics += Diagnostic(rel, "invalid request file: ${e.message?.lineSequence()?.firstOrNull()}", Diagnostic.Severity.ERROR)
                    }
                }
            }
        }
        return ordered(folders, requests, meta)
    }

    /** Explicit `order` first (ascending seq), then folders, then requests, each alphabetically. */
    private fun ordered(folders: List<FolderItem>, requests: List<RequestItem>, meta: FolderMeta): List<Item> {
        val cmp = compareBy<Item>(
            { meta.order[it.entryName] ?: Int.MAX_VALUE },
            { if (it is FolderItem) 0 else 1 },
            { it.name.lowercase() },
            { it.path },
        )
        return (folders + requests).sortedWith(cmp)
    }

    // ---- requests -------------------------------------------------------------------------

    /** Picks an unused file name for [name] inside [folderPath] ("" = collection root). */
    fun newRequestPath(root: Path, folderPath: String, name: String): String {
        val dir = Layout.resolveInside(root, folderPath)
        val base = Layout.slug(name)
        var candidate = base
        var n = 2
        while (Files.exists(dir.resolve(candidate + Layout.REQUEST_SUFFIX))) candidate = "$base-${n++}"
        return (if (folderPath.isEmpty()) "" else "$folderPath/") + candidate + Layout.REQUEST_SUFFIX
    }

    fun saveRequest(root: Path, relPath: String, request: Request): RequestItem {
        require(relPath.endsWith(Layout.REQUEST_SUFFIX)) { "request files must end with ${Layout.REQUEST_SUFFIX}" }
        writer.write(Layout.resolveInside(root, relPath), LhYaml.encodeRequest(request))
        return RequestItem(relPath, request, loadExamples(root, relPath, mutableListOf()))
    }

    fun createRequest(root: Path, folderPath: String, request: Request): RequestItem =
        saveRequest(root, newRequestPath(root, folderPath, request.name), request)

    fun loadRequest(root: Path, relPath: String): Request =
        LhYaml.decodeRequest(Files.readString(Layout.resolveInside(root, relPath)))

    /** Renames the request and moves its file (and examples) to a matching slug. Returns the new path. */
    fun renameRequest(root: Path, relPath: String, newName: String): String {
        val request = loadRequest(root, relPath).copy(name = newName)
        val folder = relPath.substringBeforeLast('/', "")
        val oldSlug = relPath.substringAfterLast('/').removeSuffix(Layout.REQUEST_SUFFIX)
        val newRel = if (oldSlug == Layout.slug(newName)) relPath else newRequestPath(root, folder, newName)
        saveRequest(root, newRel, request)
        if (newRel != relPath) { move(root, relPath, newRel, onlyExamples = true); Files.deleteIfExists(Layout.resolveInside(root, relPath)) }
        return newRel
    }

    // ---- folders --------------------------------------------------------------------------

    fun createFolder(root: Path, relPath: String, meta: FolderMeta = FolderMeta()) {
        val dir = Layout.resolveInside(root, relPath)
        Files.createDirectories(dir)
        if (meta != FolderMeta()) saveFolderMeta(root, relPath, meta)
    }

    fun saveFolderMeta(root: Path, folderPath: String, meta: FolderMeta) {
        val dir = Layout.resolveInside(root, folderPath)
        writer.write(dir.resolve(Layout.FOLDER_FILE), LhYaml.encode(FolderMeta.serializer(), meta.copy(order = meta.order.toSortedMap())))
    }

    fun loadFolderMeta(root: Path, folderPath: String): FolderMeta = readFolderMeta(root, Layout.resolveInside(root, folderPath), mutableListOf())

    /** Persists the order of [orderedEntryNames] (file or directory names) with spaced sequence numbers (10, 20, ...). */
    fun reorder(root: Path, folderPath: String, orderedEntryNames: List<String>) {
        val meta = loadFolderMeta(root, folderPath)
        val order = orderedEntryNames.mapIndexed { i, n -> n to (i + 1) * 10 }.toMap()
        saveFolderMeta(root, folderPath, meta.copy(order = order))
    }

    // ---- examples -------------------------------------------------------------------------

    fun examplesPath(relRequestPath: String) = relRequestPath.removeSuffix(Layout.REQUEST_SUFFIX) + Layout.EXAMPLES_SUFFIX

    fun loadExamples(root: Path, relRequestPath: String, diagnostics: MutableList<Diagnostic>): List<Example> {
        val rel = examplesPath(relRequestPath)
        val f = Layout.resolveInside(root, rel)
        if (!Files.isRegularFile(f)) return emptyList()
        return try {
            LhYaml.decode(ExamplesFile.serializer(), Files.readString(f)).examples
        } catch (e: Exception) {
            diagnostics += Diagnostic(rel, "invalid examples file: ${e.message?.lineSequence()?.firstOrNull()}", Diagnostic.Severity.WARNING)
            emptyList()
        }
    }

    fun saveExamples(root: Path, relRequestPath: String, examples: List<Example>) {
        val f = Layout.resolveInside(root, examplesPath(relRequestPath))
        if (examples.isEmpty()) { Files.deleteIfExists(f); return }
        writer.write(f, LhYaml.encode(ExamplesFile.serializer(), ExamplesFile(examples = examples)))
    }

    // ---- generic item operations ----------------------------------------------------------

    fun delete(root: Path, relPath: String) {
        val p = Layout.resolveInside(root, relPath)
        require(p != root.toAbsolutePath().normalize()) { "cannot delete the collection root" }
        if (Files.isDirectory(p)) {
            Files.walk(p).use { s -> s.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
        } else {
            Files.deleteIfExists(p)
            if (relPath.endsWith(Layout.REQUEST_SUFFIX)) Files.deleteIfExists(Layout.resolveInside(root, examplesPath(relPath)))
        }
    }

    /** Moves a request file or folder (a request's examples move with it). */
    fun move(root: Path, from: String, to: String, onlyExamples: Boolean = false) {
        val src = Layout.resolveInside(root, from)
        val dst = Layout.resolveInside(root, to)
        require(!Files.exists(dst) || onlyExamples) { "destination exists: $to" }
        Files.createDirectories(dst.parent)
        if (!onlyExamples) Files.move(src, dst)
        if (from.endsWith(Layout.REQUEST_SUFFIX)) {
            val exSrc = Layout.resolveInside(root, examplesPath(from))
            if (Files.exists(exSrc)) Files.move(exSrc, Layout.resolveInside(root, examplesPath(to)), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    }
}

/** Keeps secrets and local state out of Git (FR-GIT-05). */
object GitIgnore {
    fun ensure(root: Path) {
        val f = root.resolve(".gitignore")
        val existing = if (Files.isRegularFile(f)) Files.readAllLines(f) else emptyList()
        val missing = Layout.GITIGNORE_LINES.filter { it !in existing }
        if (missing.isEmpty()) return
        val text = (existing + missing).joinToString("\n", postfix = "\n")
        AtomicFileWriter().write(f, text)
    }

    private val LOCAL_FORMS = setOf(".lighthouse", ".lighthouse/", "/.lighthouse", "/.lighthouse/", ".lighthouse/*", ".lighthouse/**", "/.lighthouse/*", "**/.lighthouse/")

    /**
     * Makes sure `.lighthouse/` (local per-collection data: history, token cache) is ignored by Git: appends the line only when no
     * equivalent line exists, keeps everything else byte for byte, and does nothing (returns false) when the collection folder is not writable.
     */
    fun ensureLocalDir(root: Path): Boolean {
        if (!Files.isWritable(root)) return false
        val f = root.resolve(".gitignore")
        return try {
            val text = if (Files.isRegularFile(f)) Files.readString(f) else ""
            if (text.lineSequence().any { it.trim() in LOCAL_FORMS }) return true
            if (Files.isRegularFile(f) && !Files.isWritable(f)) return false
            val prefix = if (text.isEmpty() || text.endsWith("\n")) text else text + "\n"
            AtomicFileWriter().write(f, prefix + Layout.LOCAL_DIR + "/\n")
            true
        } catch (_: Exception) { false }
    }
}
