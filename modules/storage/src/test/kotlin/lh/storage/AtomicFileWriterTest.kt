package lh.storage

import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.*

class AtomicFileWriterTest {
    @Test fun writesNewAndReplacesExisting() {
        val dir = tempDir(); val f = dir.resolve("a/b/c.txt")
        val w = AtomicFileWriter()
        w.write(f, "one"); assertEquals("one", Files.readString(f))
        w.write(f, "two"); assertEquals("two", Files.readString(f))
        assertEquals(listOf("c.txt"), f.parent.listNames(), "no temp files left behind")
    }

    @Test fun crashAtAnyStageNeverLeavesAPartialTarget() {
        for (stage in WriteStage.entries) {
            val dir = tempDir(); val f = dir.resolve("req.req.yaml")
            AtomicFileWriter().write(f, "OLD-CONTENT")
            val crashing = AtomicFileWriter(WriteHooks { s, _, _ -> if (s == stage) throw SimulatedCrash("at $s") })
            assertFailsWith<SimulatedCrash> { crashing.write(f, "NEW-CONTENT-THAT-IS-LONGER") }
            val after = Files.readString(f)
            val expected = if (stage == WriteStage.AFTER_MOVE) "NEW-CONTENT-THAT-IS-LONGER" else "OLD-CONTENT"
            assertEquals(expected, after, "stage $stage")
        }
    }

    @Test fun crashLeavesOnlyIgnorableTempFilesThatLoaderSkipsAndCleanupRemoves() {
        val dir = tempDir()
        val repo = CollectionRepository(AtomicFileWriter(WriteHooks { s, _, _ -> if (s == WriteStage.TEMP_WRITTEN) throw SimulatedCrash() }))
        val plain = CollectionRepository()
        plain.create(dir, "c")
        plain.saveRequest(dir, "a.req.yaml", httpRequest("a"))
        assertFailsWith<SimulatedCrash> { repo.saveRequest(dir, "b.req.yaml", httpRequest("b")) }
        assertFailsWith<SimulatedCrash> { repo.saveRequest(dir, "a.req.yaml", httpRequest("a", url = "http://changed")) }
        val temps = Files.list(dir).use { s -> s.filter { AtomicFileWriter.isTemp(it) }.toList() }
        assertEquals(2, temps.size)
        val loaded = plain.load(dir)
        assertEquals(listOf("a.req.yaml"), loaded.requests().map { it.path }.toList())
        assertEquals("http://x/a", loaded.requests().first().request.http!!.url)
        assertTrue(loaded.diagnostics.isEmpty())
        assertEquals(0, AtomicFileWriter.cleanupStaleTemps(dir, Duration.ofHours(1)), "recent temps are kept")
        assertEquals(2, AtomicFileWriter.cleanupStaleTemps(dir, Duration.ZERO))
    }

    @Test fun nonCrashFailureCleansItsTemp() {
        val dir = tempDir(); val f = dir.resolve("x.txt")
        val w = AtomicFileWriter(WriteHooks { s, _, _ -> if (s == WriteStage.BEFORE_MOVE) error("boom") })
        assertFailsWith<IllegalStateException> { w.write(f, "data") }
        assertEquals(emptyList(), dir.listNames())
    }

    private val windows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    @Test fun concurrentReadersNeverObserveATornFile() {
        val dir = tempDir(); val f = dir.resolve("big.txt")
        val w = AtomicFileWriter()
        val a = "A".repeat(512 * 1024); val b = "B".repeat(512 * 1024)
        w.write(f, a)
        val stop = AtomicBoolean(false); val torn = AtomicBoolean(false)
        val reads = AtomicInteger(); val openFailures = AtomicInteger(); val readerError = AtomicReference<Throwable?>()
        val reader = thread {
            try {
                while (!stop.get()) {
                    val s = try {
                        Files.readString(f)
                    } catch (e: FileSystemException) {
                        // Windows semantics genuinely allow a *failed open* while a rename is in flight (sharing
                        // violation / access denied, or the name momentarily missing). A failure is never a torn read.
                        if (!windows) throw e
                        openFailures.incrementAndGet(); continue
                    }
                    reads.incrementAndGet()
                    if (s.length != a.length || s.any { it != s[0] }) torn.set(true) // never tolerated, on any OS
                }
            } catch (t: Throwable) { readerError.set(t) }
        }
        repeat(150) { w.write(f, if (it % 2 == 0) b else a) }
        stop.set(true); reader.join()
        assertNull(readerError.get(), "reader failed unexpectedly: ${readerError.get()}")
        assertFalse(torn.get(), "reader saw a partially written file")
        assertTrue(reads.get() > 0, "reader never completed a read (open failures: ${openFailures.get()})")
        assertTrue(Files.readString(f).let { it == a || it == b })
        assertEquals(listOf("big.txt"), dir.listNames(), "no temp files left behind")
    }

    @Test fun renameIsRetriedOnTransientAccessDenied() {
        val dir = tempDir(); val f = dir.resolve("r.txt"); val attempts = AtomicInteger()
        val flaky: (java.nio.file.Path, java.nio.file.Path) -> Unit = { t, target ->
            when (attempts.incrementAndGet()) {
                1, 2 -> throw AccessDeniedException(target.toString())
                3 -> throw FileSystemException(target.toString(), null, "The process cannot access the file because it is being used by another process")
                else -> defaultMove(t, target)
            }
        }
        AtomicFileWriter(retry = MoveRetry(enabled = true), mover = flaky).write(f, "payload")
        assertEquals(4, attempts.get())
        assertEquals("payload", Files.readString(f))
        assertEquals(listOf("r.txt"), dir.listNames())
    }

    @Test fun noRetryWhenDisabledAndTempIsCleanedUp() {
        val dir = tempDir(); val attempts = AtomicInteger()
        val w = AtomicFileWriter(retry = MoveRetry.Disabled, mover = { _, t -> attempts.incrementAndGet(); throw AccessDeniedException(t.toString()) })
        assertFailsWith<AccessDeniedException> { w.write(dir.resolve("x.txt"), "d") }
        assertEquals(1, attempts.get()); assertEquals(emptyList(), dir.listNames())
    }

    @Test fun retryGivesUpAfterTheBudget() {
        val dir = tempDir(); val attempts = AtomicInteger()
        val w = AtomicFileWriter(retry = MoveRetry(enabled = true, budget = Duration.ofMillis(150)), mover = { _, t -> attempts.incrementAndGet(); throw AccessDeniedException(t.toString()) })
        val started = System.nanoTime()
        assertFailsWith<AccessDeniedException> { w.write(dir.resolve("x.txt"), "d") }
        val ms = (System.nanoTime() - started) / 1_000_000
        assertTrue(attempts.get() > 2, "retried ${attempts.get()} times")
        assertTrue(ms in 100..2_000, "gave up after ${ms}ms")
        assertEquals(emptyList(), dir.listNames(), "temp file removed when giving up")
    }

    @Test fun nonTransientFailuresAreNotRetried() {
        val dir = tempDir(); val attempts = AtomicInteger()
        val w = AtomicFileWriter(retry = MoveRetry(enabled = true), mover = { _, t -> attempts.incrementAndGet(); throw NoSuchFileException(t.toString()) })
        assertFailsWith<NoSuchFileException> { w.write(dir.resolve("x.txt"), "d") }
        assertEquals(1, attempts.get())
    }

    @Test fun platformDefaultEnablesRetryOnlyOnWindows() {
        assertEquals(windows, MoveRetry.platformDefault().enabled)
    }

    @Test fun selfWriteRegistryRecognisesOwnContentOnly() {
        val dir = tempDir(); val f = dir.resolve("s.txt"); val reg = SelfWriteRegistry()
        AtomicFileWriter(selfWrites = reg).write(f, "mine")
        assertTrue(reg.isSelfWrite(f))
        Files.writeString(f, "someone else")
        assertFalse(reg.isSelfWrite(f))
    }
}
