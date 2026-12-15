package lh.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.nio.file.ClosedWatchServiceException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.nio.file.StandardWatchEventKinds.ENTRY_DELETE
import java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY
import java.nio.file.StandardWatchEventKinds.OVERFLOW
import java.nio.file.WatchEvent
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

enum class ChangeKind { CREATED, MODIFIED, DELETED }

/** A change made outside this process (FR-WS-03). [conflictsWithUnsavedEdits] is true when the file has unsaved edits in the app. */
data class ExternalChange(val path: Path, val kind: ChangeKind, val conflictsWithUnsavedEdits: Boolean)

/** Tracks files that are open with unsaved edits so external changes can be flagged as conflicts. */
class DocumentTracker {
    private val dirty = ConcurrentHashMap.newKeySet<Path>()
    private fun key(p: Path) = p.toAbsolutePath().normalize()

    fun markDirty(path: Path) { dirty.add(key(path)) }
    fun markSaved(path: Path) { dirty.remove(key(path)) }
    fun isDirty(path: Path) = key(path) in dirty
}

/**
 * Recursive, debounced file watcher for a workspace. Emits one [ExternalChange] per changed file after
 * [debounceMs] of quiet. Ignores hidden/temp files, VCS and build folders, and writes made by this process
 * (via [SelfWriteRegistry]). A save that replaces a file via rename appears as a single change.
 */
class WorkspaceWatcher(
    private val root: Path,
    private val debounceMs: Long = 150,
    private val selfWrites: SelfWriteRegistry? = null,
    private val tracker: DocumentTracker? = null,
) {
    private val base = root.toAbsolutePath().normalize()

    /** @param onReady invoked once all directories are registered (events after this point are not missed). */
    fun changes(onReady: () -> Unit = {}): Flow<ExternalChange> = callbackFlow {
        val ws: WatchService = base.fileSystem.newWatchService()
        val keys = ConcurrentHashMap<WatchKey, Path>()
        val known = ConcurrentHashMap.newKeySet<Path>()
        registerTree(ws, keys, base)
        seed(base, known)
        onReady()

        val job = launch(Dispatchers.IO) {
            val pending = LinkedHashMap<Path, Pending>()
            val rescans = ArrayDeque<Pair<Path, Long>>()
            try {
                while (isActive) {
                    val key = ws.poll(if (pending.isEmpty()) 250 else 30, TimeUnit.MILLISECONDS)
                    val now = System.nanoTime()
                    if (key != null) {
                        val dir = keys[key]
                        if (dir != null) for (ev in key.pollEvents()) {
                            if (ev.kind() == OVERFLOW) continue
                            val child = dir.resolve(ev.context() as Path)
                            val kind = when (ev.kind()) { ENTRY_CREATE -> ChangeKind.CREATED; ENTRY_DELETE -> ChangeKind.DELETED; else -> ChangeKind.MODIFIED }
                            if (Files.isDirectory(child)) {
                                // Directory events are never reported themselves (Windows/macOS emit MODIFY for a parent
                                // when a child is added). A new directory is registered, and files already inside it are
                                // reported; a second scan shortly after catches files created while registering.
                                if (kind == ChangeKind.CREATED && !ignored(child)) {
                                    registerTree(ws, keys, child)
                                    scanNew(child, pending, now, known)
                                    rescans.addLast(child to now + RESCAN_DELAY_NANOS)
                                }
                                continue
                            }
                            if (ignored(child)) continue
                            record(pending, child, kind, now)
                        }
                        if (!key.reset()) keys.remove(key)
                    }
                    while (rescans.isNotEmpty() && rescans.first().second <= now) {
                        val dir = rescans.removeFirst().first
                        if (Files.isDirectory(dir)) { registerTree(ws, keys, dir); scanNew(dir, pending, now, known) }
                    }
                    val due = pending.entries.filter { (now - it.value.last) / 1_000_000 >= debounceMs }
                    for ((path, p) in due) {
                        pending.remove(path)
                        var kind = p.resolvedKind(Files.exists(path)) ?: continue
                        if (kind == ChangeKind.CREATED && path in known) kind = ChangeKind.MODIFIED // rename-over-existing
                        if (kind == ChangeKind.DELETED) {
                            if (known.remove(path)) {
                                send(ExternalChange(path, kind, tracker?.isDirty(path) == true))
                            } else {
                                // a deleted directory: report every known file that lived below it
                                known.filter { it.startsWith(path) }.forEach { gone ->
                                    known.remove(gone)
                                    send(ExternalChange(gone, ChangeKind.DELETED, tracker?.isDirty(gone) == true))
                                }
                            }
                            continue
                        }
                        known.add(path)
                        if (selfWrites?.isSelfWrite(path) == true) continue
                        send(ExternalChange(path, kind, tracker?.isDirty(path) == true))
                    }
                }
            } catch (_: ClosedWatchServiceException) {
            }
        }
        awaitClose { job.cancel(); runCatching { ws.close() } }
    }

    private class Pending(var first: ChangeKind, var last: Long) {
        fun resolvedKind(existsNow: Boolean): ChangeKind? = when {
            !existsNow -> if (first == ChangeKind.CREATED) null else ChangeKind.DELETED // created+deleted inside one window = nothing
            first == ChangeKind.CREATED -> ChangeKind.CREATED
            first == ChangeKind.DELETED -> ChangeKind.MODIFIED // replaced
            else -> ChangeKind.MODIFIED
        }
    }

    private fun record(pending: MutableMap<Path, Pending>, path: Path, kind: ChangeKind, now: Long) {
        val p = pending[path]
        if (p == null) pending[path] = Pending(kind, now) else p.last = now
    }

    /** Records files found under [dir] that were not already reported (or seeded at start) as created. */
    private fun scanNew(dir: Path, pending: MutableMap<Path, Pending>, now: Long, known: Set<Path>) {
        Files.walk(dir).use { s ->
            s.filter { Files.isRegularFile(it) && !ignored(it) && it !in known }.forEach { record(pending, it, ChangeKind.CREATED, now) }
        }
    }

    /** macOS (and any polling service) checks every 10 s by default; ask for the fastest polling where available. */
    private fun modifiersFor(ws: WatchService): Array<WatchEvent.Modifier> =
        if (ws.javaClass.name.contains("Polling")) HIGH_SENSITIVITY else emptyArray()

    private fun seed(start: Path, known: MutableSet<Path>) {
        Files.walk(start).use { s -> s.filter { Files.isRegularFile(it) && !ignored(it) }.forEach { known.add(it.toAbsolutePath().normalize()) } }
    }

    private fun registerTree(ws: WatchService, keys: MutableMap<WatchKey, Path>, start: Path) {
        Files.walk(start).use { s ->
            s.filter { Files.isDirectory(it) && (it == start || !ignored(it)) }.forEach { d ->
                runCatching { keys[d.register(ws, EVENT_KINDS, *modifiersFor(ws))] = d }
            }
        }
    }

    private companion object {
        const val RESCAN_DELAY_NANOS = 300_000_000L
        val EVENT_KINDS: Array<WatchEvent.Kind<*>> = arrayOf(ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE)

        /** `com.sun.nio.file.SensitivityWatchEventModifier.HIGH`, looked up reflectively: absent on some JDKs. */
        val HIGH_SENSITIVITY: Array<WatchEvent.Modifier> = try {
            arrayOf(Class.forName("com.sun.nio.file.SensitivityWatchEventModifier").getField("HIGH").get(null) as WatchEvent.Modifier)
        } catch (_: Throwable) {
            emptyArray()
        }
    }

    private fun ignored(path: Path): Boolean {
        val rel = runCatching { base.relativize(path.toAbsolutePath().normalize()) }.getOrNull() ?: return true
        if (AtomicFileWriter.isTemp(path)) return true
        return rel.any { part ->
            val n = part.toString()
            n.startsWith(".") || n in Layout.IGNORED_DIRS || n.endsWith("~")
        }
    }
}
