package lh.storage

import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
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

    @Test fun concurrentReadersNeverObserveATornFile() {
        val dir = tempDir(); val f = dir.resolve("big.txt")
        val w = AtomicFileWriter()
        val a = "A".repeat(512 * 1024); val b = "B".repeat(512 * 1024)
        w.write(f, a)
        val stop = AtomicBoolean(false); val torn = AtomicBoolean(false); var reads = 0
        val reader = thread {
            while (!stop.get()) {
                val s = Files.readString(f)
                reads++
                if (s.length != a.length || s.any { it != s[0] }) torn.set(true)
            }
        }
        repeat(150) { w.write(f, if (it % 2 == 0) b else a) }
        stop.set(true); reader.join()
        assertFalse(torn.get(), "reader saw a partially written file")
        assertTrue(reads > 0)
    }

    @Test fun selfWriteRegistryRecognisesOwnContentOnly() {
        val dir = tempDir(); val f = dir.resolve("s.txt"); val reg = SelfWriteRegistry()
        AtomicFileWriter(selfWrites = reg).write(f, "mine")
        assertTrue(reg.isSelfWrite(f))
        Files.writeString(f, "someone else")
        assertFalse(reg.isSelfWrite(f))
    }
}
