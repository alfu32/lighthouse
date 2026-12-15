package lh.storage

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class WatcherTest {
    /** macOS (and Windows) watchers poll or batch; give them room, but keep each wait bounded. */
    private val slowFs = System.getProperty("os.name").orEmpty().lowercase().let { "mac" in it || "win" in it }
    private val eventTimeoutMs = 10_000L
    private val settleMs = if (slowFs) 3_000L else 600L

    private fun <T> withWatcher(
        root: Path, selfWrites: SelfWriteRegistry? = null, tracker: DocumentTracker? = null,
        body: suspend (events: Channel<ExternalChange>) -> T,
    ): T = runBlocking {
        val w = WorkspaceWatcher(root, debounceMs = 100, selfWrites = selfWrites, tracker = tracker)
        val ready = CompletableDeferred<Unit>(); val events = Channel<ExternalChange>(Channel.UNLIMITED)
        val job = launch(Dispatchers.IO) { w.changes { ready.complete(Unit) }.collect { events.send(it) } }
        try { withTimeout(10_000) { ready.await() }; body(events) } finally { job.cancelAndJoin() }
    }

    private suspend fun Channel<ExternalChange>.next(): ExternalChange = withTimeout(eventTimeoutMs) { receive() }
    private suspend fun Channel<ExternalChange>.expectNone(ms: Long = settleMs) { delay(ms); assertTrue(tryReceive().isFailure, "unexpected event") }

    @Test fun reportsCreateModifyDelete() {
        val root = tempDir(); val f = root.resolve("a.req.yaml")
        withWatcher(root) { ev ->
            Files.writeString(f, "one"); val c = ev.next()
            assertEquals(f.toAbsolutePath().normalize(), c.path); assertEquals(ChangeKind.CREATED, c.kind)
            delay(settleMs / 2); Files.writeString(f, "two"); assertEquals(ChangeKind.MODIFIED, ev.next().kind)
            delay(settleMs / 2); Files.delete(f); assertEquals(ChangeKind.DELETED, ev.next().kind)
        }
    }

    @Test fun burstOfWritesIsDebouncedIntoOneEvent() {
        val root = tempDir(); val f = root.resolve("a.txt")
        withWatcher(root) { ev ->
            repeat(10) { Files.writeString(f, "v$it"); delay(10) }
            assertEquals(ChangeKind.CREATED, ev.next().kind); ev.expectNone()
        }
    }

    @Test fun externalAtomicReplaceOfExistingFileIsAModification() {
        val root = tempDir(); val f = root.resolve("a.req.yaml"); Files.writeString(f, "old")
        withWatcher(root) { ev ->
            AtomicFileWriter().write(f, "new") // same mechanism an editor/git uses: rename over target, but not registered as ours
            val c = ev.next(); assertEquals(ChangeKind.MODIFIED, c.kind); ev.expectNone()
        }
    }

    @Test fun ownWritesAreSuppressed() {
        val root = tempDir(); val reg = SelfWriteRegistry(); val f = root.resolve("mine.req.yaml"); val other = root.resolve("other.txt")
        withWatcher(root, selfWrites = reg) { ev ->
            AtomicFileWriter(selfWrites = reg).write(f, "own")
            delay(400); Files.writeString(other, "ext")
            assertEquals(other.toAbsolutePath().normalize(), ev.next().path, "the first event must be the external file")
        }
    }

    @Test fun ignoresTempHiddenAndBuildFiles() {
        val root = tempDir(); Files.createDirectories(root.resolve(".git")); Files.createDirectories(root.resolve("build"))
        val real = root.resolve("real.txt")
        withWatcher(root) { ev ->
            Files.writeString(root.resolve(".git/HEAD"), "x"); Files.writeString(root.resolve("build/o.txt"), "x")
            Files.writeString(root.resolve(".x.req.yaml.123.lhtmp"), "x"); Files.writeString(root.resolve(".hidden"), "x")
            delay(settleMs / 2); Files.writeString(real, "x")
            assertEquals(real.toAbsolutePath().normalize(), ev.next().path); ev.expectNone()
        }
    }

    @Test fun conflictFlagWhenFileHasUnsavedEdits() {
        val root = tempDir(); val f = root.resolve("a.req.yaml"); val g = root.resolve("b.req.yaml")
        Files.writeString(f, "1"); Files.writeString(g, "1")
        val tracker = DocumentTracker(); tracker.markDirty(f)
        withWatcher(root, tracker = tracker) { ev ->
            Files.writeString(f, "ext"); val c1 = ev.next(); assertEquals(f.toAbsolutePath().normalize(), c1.path); assertTrue(c1.conflictsWithUnsavedEdits)
            delay(settleMs / 2); Files.writeString(g, "ext"); assertFalse(ev.next().conflictsWithUnsavedEdits)
            tracker.markSaved(f); delay(settleMs / 2); Files.writeString(f, "again"); assertFalse(ev.next().conflictsWithUnsavedEdits)
        }
    }

    @Test fun filesInNewSubdirectoriesAreDetected() {
        val root = tempDir()
        withWatcher(root) { ev ->
            val d = root.resolve("new/deep"); Files.createDirectories(d); Files.writeString(d.resolve("x.req.yaml"), "x")
            val c = ev.next(); assertEquals(d.resolve("x.req.yaml").toAbsolutePath().normalize(), c.path, "the first event is the file, never a directory")
            assertEquals(ChangeKind.CREATED, c.kind)
            delay(settleMs); Files.writeString(d.resolve("y.req.yaml"), "y")
            assertEquals("y.req.yaml", ev.next().path.fileName.toString(), "new directory is watched too")
        }
    }

    @Test fun directoryEventsAreNeverReportedAndExistingFilesAreEmittedOnce() {
        val root = tempDir()
        withWatcher(root) { ev ->
            // files created immediately inside a freshly created directory race with its registration
            val dir = root.resolve("fresh"); Files.createDirectories(dir)
            val names = (1..5).map { "f$it.req.yaml" }
            names.forEach { Files.writeString(dir.resolve(it), "x") }
            val seen = mutableSetOf<String>()
            while (seen.size < names.size) {
                val c = ev.next()
                assertTrue(Files.isRegularFile(c.path) || c.kind == ChangeKind.DELETED, "directory reported as a change: ${c.path}")
                seen += c.path.fileName.toString()
            }
            assertEquals(names.toSet(), seen)
            ev.expectNone() // and no duplicate events from the follow-up rescan
        }
    }

    @Test fun movedInDirectoryWithFilesIsScanned() {
        val root = tempDir(); val staging = tempDir("lh-staging")
        Files.createDirectories(staging.resolve("pkg/sub")); Files.writeString(staging.resolve("pkg/a.req.yaml"), "a"); Files.writeString(staging.resolve("pkg/sub/b.req.yaml"), "b")
        withWatcher(root) { ev ->
            Files.move(staging.resolve("pkg"), root.resolve("pkg"))
            val seen = mutableSetOf<String>()
            repeat(2) { seen += ev.next().path.fileName.toString() }
            assertEquals(setOf("a.req.yaml", "b.req.yaml"), seen)
        }
    }

    @Test fun deletingADirectoryReportsItsFiles() {
        val root = tempDir(); val d = root.resolve("gone"); Files.createDirectories(d.resolve("inner"))
        Files.writeString(d.resolve("a.req.yaml"), "a"); Files.writeString(d.resolve("inner/b.req.yaml"), "b")
        withWatcher(root) { ev ->
            d.toFile().deleteRecursively()
            val seen = mutableSetOf<String>()
            repeat(2) { val c = ev.next(); assertEquals(ChangeKind.DELETED, c.kind); seen += c.path.fileName.toString() }
            assertEquals(setOf("a.req.yaml", "b.req.yaml"), seen)
        }
    }

    @Test fun workspaceReloadAfterExternalChange() {
        val root = tempDir(); val repo = CollectionRepository(); repo.create(root, "c")
        repo.createRequest(root, "", httpRequest("a"))
        withWatcher(root) { ev ->
            val before = repo.load(root).requests().count()
            repo.createRequest(CollectionRepository().let { root }, "", httpRequest("b")) // same as an external tool adding a file
            ev.next()
            assertEquals(before + 1, repo.load(root).requests().count())
        }
    }
}
