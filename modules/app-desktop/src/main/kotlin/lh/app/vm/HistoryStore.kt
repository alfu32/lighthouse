package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import lh.model.Request
import lh.storage.AtomicFileWriter
import lh.storage.GitIgnore
import lh.storage.Layout
import java.nio.file.Files
import java.nio.file.Path

@Serializable
data class HistoryEntry(
    val at: Long,
    val method: String,
    val url: String,
    val status: Int? = null,
    val durationMs: Long? = null,
    val request: Request,
    val collection: String? = null,
) {
    /** What the entry shows as its badge: the HTTP method, or the protocol (GQL, gRPC, WS, SSE, TCP, ...). */
    val badge: String get() = lh.app.proto.Protocols.badge(request).ifBlank { method }
    /** Where it went: the URL, gRPC target or `host:port` (entries written before protocols were recorded have it only in [request]). */
    val address: String get() = url.ifBlank { lh.app.proto.Protocols.address(request) }
}

/**
 * Sent-request history (FR-HTTP-10), kept per collection: newest first, capped per collection, persisted as JSON.
 *
 * - Requests of a collection go to `<collection>/.lighthouse/history.json` (local, git-ignored: `.lighthouse/` is appended to the
 *   collection's `.gitignore` when missing, never for a folder that is not writable, which keeps its history in memory only).
 *   The entries are held in memory only while the collection is attached ([attach] / [sync] with the open collections); closing it drops them
 *   from view, reopening it brings them back.
 * - Requests without a collection go to the global [file] as before.
 * - Like before, an entry holds the request as drafted: `{{variables}}` unresolved, so no resolved secret value is written. The files are
 *   owner-only where the platform supports it.
 * - A file that cannot be parsed is moved aside (`history.json.corrupt-<time>`), the history starts empty and a warning is raised ([warnings]).
 * - The old single file is split by entry collection once ([migrate], run at construction): entries of collections that still exist move
 *   to their own file, the rest stays global; a backup (`<file>.pre-collections.bak`) is kept. Running it again changes nothing.
 */
class HistoryStore(
    private val file: Path = AppDirs.historyFile,
    max: Int = 500,
    private val writer: AtomicFileWriter = AtomicFileWriter(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val lock = Any()
    @Volatile var max: Int = max
    private val perRoot = LinkedHashMap<Path, MutableList<HistoryEntry>>()
    private val unwritable = HashSet<Path>()
    private val warningList = ArrayList<String>()
    private var global: List<HistoryEntry> = emptyList()

    private val _entries = MutableStateFlow<List<HistoryEntry>>(emptyList())
    /** Everything in memory: the global entries and those of the attached collections, newest first. */
    val entries: StateFlow<List<HistoryEntry>> = _entries
    private val _warnings = MutableStateFlow<List<String>>(emptyList())
    /** Visible problems with history files (a corrupt file that was set aside, a file that could not be written). */
    val warnings: StateFlow<List<String>> = _warnings

    init {
        global = load(file) ?: emptyList()
        migrate()
        publish()
    }

    private fun norm(p: Path) = p.toAbsolutePath().normalize()
    private fun localFile(root: Path) = root.resolve(Layout.LOCAL_DIR).resolve("history.json")

    private fun warn(msg: String) { synchronized(lock) { if (msg !in warningList) warningList += msg }; _warnings.value = synchronized(lock) { warningList.toList() } }

    /** Reads [f]; null when it does not exist or was corrupt (then it is moved aside and a warning is raised). */
    private fun load(f: Path): List<HistoryEntry>? {
        if (!Files.isRegularFile(f)) return null
        return try {
            json.decodeFromString<List<HistoryEntry>>(Files.readString(f))
        } catch (e: Exception) {
            val aside = f.resolveSibling(f.fileName.toString() + ".corrupt-" + clock())
            val kept = runCatching { Files.move(f, aside); true }.getOrDefault(false)
            warn("History file ${f} could not be read (${e.message?.lineSequence()?.firstOrNull() ?: e.javaClass.simpleName}); " + if (kept) "it was kept as ${aside.fileName} and the history starts empty." else "the history starts empty.")
            null
        }
    }

    private fun write(f: Path, list: List<HistoryEntry>) {
        try {
            Files.createDirectories(f.parent)
            writer.write(f, json.encodeToString(list))
            runCatching { Files.setPosixFilePermissions(f, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
        } catch (e: Exception) { warn("History file $f could not be written: ${e.message ?: e.javaClass.simpleName}") }
    }

    private fun publish() {
        val all = synchronized(lock) { (global + perRoot.values.flatten()).sortedByDescending { it.at } }
        _entries.value = all
    }

    // ---- migration ------------------------------------------------------------------------------------------

    /** Splits the global file by entry collection (see the class comment). Safe to call again. Returns the number of entries moved. */
    @Synchronized
    fun migrate(): Int {
        val byRoot = global.filter { it.collection != null }.groupBy { runCatching { norm(Path.of(it.collection!!)) }.getOrNull() }
        var moved = 0
        val keep = ArrayList<HistoryEntry>(global.filter { it.collection == null })
        var backedUp = false
        for ((root, list) in byRoot) {
            if (root == null || !Files.isRegularFile(root.resolve(Layout.COLLECTION_FILE)) || !Files.isWritable(root)) { keep += list; continue }
            val lf = localFile(root)
            val existing = load(lf).orEmpty()
            val have = existing.map { Triple(it.at, it.method, it.url) }.toHashSet()
            val merged = (existing + list.filter { Triple(it.at, it.method, it.url) !in have }.map { it.copy(collection = root.toString()) }).sortedByDescending { it.at }.take(max)
            if (!backedUp) {
                backedUp = true
                val bak = file.resolveSibling(file.fileName.toString() + ".pre-collections.bak")
                if (Files.isRegularFile(file) && !Files.exists(bak)) runCatching { Files.copy(file, bak) }
            }
            val ok = try { Files.createDirectories(lf.parent); writer.write(lf, json.encodeToString(merged)); true } catch (_: Exception) { false }
            if (ok) { GitIgnore.ensureLocalDir(root); runCatching { Files.setPosixFilePermissions(lf, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }; moved += list.size } else keep += list
        }
        if (moved > 0) {
            global = keep.sortedByDescending { it.at }
            if (global.isEmpty()) runCatching { Files.deleteIfExists(file) } else write(file, global)
        }
        return moved
    }

    // ---- collections ----------------------------------------------------------------------------------------

    /** Brings the history of [root] into memory (reads its local file). */
    fun attach(root: Path) {
        val r = norm(root)
        synchronized(lock) { if (r in perRoot) return }
        val loaded = load(localFile(r)).orEmpty().map { it.copy(collection = r.toString()) }.sortedByDescending { it.at }.take(max)
        synchronized(lock) { perRoot[r] = loaded.toMutableList(); if (!Files.isWritable(r)) unwritable.add(r) else unwritable.remove(r) }
        publish()
    }

    /** Drops the history of [root] from memory; the file stays for the next time the collection is opened. */
    fun detach(root: Path) {
        val r = norm(root)
        synchronized(lock) { perRoot.remove(r); unwritable.remove(r) }
        publish()
    }

    /** Attaches the open collections and detaches the ones that are not. */
    fun sync(open: Collection<Path>) {
        val want = open.map(::norm).toSet()
        synchronized(lock) { perRoot.keys.toList() }.filter { it !in want }.forEach(::detach)
        want.forEach(::attach)
    }

    val attachedRoots: List<Path> get() = synchronized(lock) { perRoot.keys.toList() }

    /** Entries of [root], or the global ones when null (requests without a collection), newest first. */
    fun entriesOf(root: Path?): List<HistoryEntry> = synchronized(lock) { if (root == null) global else perRoot[norm(root)]?.toList().orEmpty() }

    // ---- recording ------------------------------------------------------------------------------------------

    /** [address] overrides the shown address (a SQL request that inherits its connection shows the inherited one). */
    fun record(request: Request, status: Int?, durationMs: Long?, collection: String? = null, address: String? = null) {
        val root = collection?.let { runCatching { norm(Path.of(it)) }.getOrNull() }
        if (root != null && synchronized(lock) { root !in perRoot } && Files.isRegularFile(root.resolve(Layout.COLLECTION_FILE))) attach(root)
        val e = HistoryEntry(clock(), lh.app.proto.Protocols.badge(request), address ?: lh.app.proto.Protocols.address(request), status, durationMs, request, root?.toString() ?: collection)
        synchronized(lock) {
            val list = root?.let { perRoot[it] }
            if (root != null && list != null) {
                list.add(0, e)
                while (list.size > max) list.removeAt(list.size - 1)
                persistRoot(root, list.toList())
            } else {
                global = (listOf(e) + global).take(max)
                write(file, global)
            }
        }
        publish()
    }

    private fun persistRoot(root: Path, list: List<HistoryEntry>) {
        if (root in unwritable) return
        if (!GitIgnore.ensureLocalDir(root)) { unwritable.add(root); warn("Collection folder $root is not writable: its history is kept in memory only."); return }
        write(localFile(root), list)
    }

    // ---- clearing -------------------------------------------------------------------------------------------

    /** Clears everything (global and every attached collection). */
    fun clear() {
        synchronized(lock) {
            global = emptyList(); runCatching { Files.deleteIfExists(file) }
            for ((r, l) in perRoot) { l.clear(); runCatching { Files.deleteIfExists(localFile(r)) } }
        }
        publish()
    }

    /** Clears the history of one collection, or the global one when [root] is null. */
    fun clear(root: Path?) {
        synchronized(lock) {
            if (root == null) { global = emptyList(); runCatching { Files.deleteIfExists(file) } }
            else norm(root).let { r -> perRoot[r]?.clear(); runCatching { Files.deleteIfExists(localFile(r)) } }
        }
        publish()
    }

    /** Removes one entry from wherever it is. */
    fun delete(entry: HistoryEntry) {
        synchronized(lock) {
            val root = entry.collection?.let { runCatching { norm(Path.of(it)) }.getOrNull() }
            val list = root?.let { perRoot[it] }
            if (root != null && list != null) { if (list.remove(entry)) persistRoot(root, list.toList()) }
            else { global = global.filter { it != entry }; if (global.isEmpty()) runCatching { Files.deleteIfExists(file) } else write(file, global) }
        }
        publish()
    }

    fun search(query: String): List<HistoryEntry> = filter(_entries.value, query)

    companion object {
        fun filter(list: List<HistoryEntry>, query: String): List<HistoryEntry> =
            if (query.isBlank()) list else list.filter { it.address.contains(query, true) || it.badge.equals(query, true) || it.method.equals(query, true) || it.request.name.contains(query, true) || it.request.protocol.equals(query, true) }
    }
}
