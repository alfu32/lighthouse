package lh.app

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import lh.app.vm.HistoryEntry
import lh.app.vm.HistoryStore
import lh.app.vm.SidebarTrees
import lh.model.HttpSpec
import lh.model.Request
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HistoryPerCollectionTest {
    private fun req(name: String, url: String = "http://127.0.0.1/x") = Request(name = name, http = HttpSpec("GET", url))
    private fun collection(dir: Path): Path { Files.createDirectories(dir); Files.writeString(dir.resolve("lighthouse.yaml"), "format: 1\nname: ${dir.fileName}\n"); return dir.toAbsolutePath().normalize() }
    private fun legacy(file: Path, vararg entries: HistoryEntry) { Files.createDirectories(file.parent); Files.writeString(file, Json.encodeToString(entries.toList())) }
    private fun entry(at: Long, name: String, col: String?) = HistoryEntry(at, "GET", "http://127.0.0.1/$name", 200, 5, req(name), col)

    @Test fun entriesOfACollectionLiveInItsLocalIgnoredFolderAndOnlyWhileItIsAttached() {
        val home = tempDir(); val root = collection(home.resolve("a"))
        val h = HistoryStore(home.resolve("history.json"))
        h.attach(root)
        h.record(req("one"), 200, 5, root.toString())
        h.record(req("loose"), 200, 5, null)
        assertEquals(listOf("one"), h.entriesOf(root).map { it.request.name })
        assertEquals(listOf("loose"), h.entriesOf(null).map { it.request.name })
        assertTrue(Files.isRegularFile(root.resolve(".lighthouse/history.json")))
        assertEquals(".lighthouse/\n", Files.readString(root.resolve(".gitignore")))
        assertEquals(2, h.entries.value.size)
        h.detach(root)                                  // the collection was closed
        assertEquals(listOf("loose"), h.entries.value.map { it.request.name })
        h.attach(root)                                  // reopened
        assertEquals(listOf("one"), h.entriesOf(root).map { it.request.name })
        // a fresh store (restart) sees the same
        val again = HistoryStore(home.resolve("history.json")); again.sync(listOf(root))
        assertEquals(setOf("one", "loose"), again.entries.value.map { it.request.name }.toSet())
    }

    @Test fun gitignoreIsOnlyAppendedWhenMissingAndUserContentIsKept() {
        val home = tempDir(); val root = collection(home.resolve("a"))
        Files.writeString(root.resolve(".gitignore"), "build/\n# mine")        // no trailing newline
        val h = HistoryStore(home.resolve("history.json")); h.attach(root)
        h.record(req("one"), 200, 5, root.toString())
        assertEquals("build/\n# mine\n.lighthouse/\n", Files.readString(root.resolve(".gitignore")))
        h.record(req("two"), 200, 5, root.toString())
        assertEquals("build/\n# mine\n.lighthouse/\n", Files.readString(root.resolve(".gitignore")), "not appended twice")
        val root2 = collection(home.resolve("b")); Files.writeString(root2.resolve(".gitignore"), "/.lighthouse\n")
        h.attach(root2); h.record(req("three"), 200, 5, root2.toString())
        assertEquals("/.lighthouse\n", Files.readString(root2.resolve(".gitignore")), "an equivalent line counts")
    }

    @Test fun aCollectionThatIsNotWritableKeepsItsHistoryInMemoryOnly() {
        assumeTrue(!System.getProperty("os.name").startsWith("Windows") && System.getProperty("user.name") != "root")
        val home = tempDir(); val root = collection(home.resolve("ro"))
        root.toFile().setWritable(false)
        try {
            val h = HistoryStore(home.resolve("history.json")); h.attach(root)
            h.record(req("one"), 200, 5, root.toString())
            assertEquals(listOf("one"), h.entriesOf(root).map { it.request.name })
            assertFalse(Files.exists(root.resolve(".lighthouse")), "nothing is written into a read-only collection")
            assertFalse(Files.exists(root.resolve(".gitignore")))
        } finally { root.toFile().setWritable(true) }
    }

    @Test fun aCorruptFileIsKeptAsideTheHistoryStartsEmptyAndAWarningIsRaised() {
        val home = tempDir(); val root = collection(home.resolve("a"))
        Files.createDirectories(root.resolve(".lighthouse")); Files.writeString(root.resolve(".lighthouse/history.json"), "{ this is not json")
        val h = HistoryStore(home.resolve("history.json"), clock = { 4242L }); h.attach(root)
        assertTrue(h.entriesOf(root).isEmpty())
        assertTrue(Files.isRegularFile(root.resolve(".lighthouse/history.json.corrupt-4242")))
        assertEquals(1, h.warnings.value.size); assertTrue("history.json" in h.warnings.value.single())
        h.record(req("fresh"), 200, 5, root.toString())
        assertEquals(listOf("fresh"), h.entriesOf(root).map { it.request.name })
    }

    @Test fun theLegacyGlobalFileIsSplitByCollectionOnceWithABackup() {
        val home = tempDir(); val a = collection(home.resolve("a")); val gone = home.resolve("gone").toString()
        val file = home.resolve("history.json")
        legacy(file, entry(300, "a2", a.toString()), entry(200, "a1", a.toString()), entry(150, "orphan", gone), entry(100, "loose", null))
        val original = Files.readString(file)
        val h = HistoryStore(file)
        assertEquals(listOf("a2", "a1"), HistoryStore(file).let { it.attach(a); it.entriesOf(a).map { e -> e.request.name } })
        assertEquals(listOf("orphan", "loose"), h.entriesOf(null).map { it.request.name }, "entries of a collection folder that is gone stay global")
        assertEquals(original, Files.readString(home.resolve("history.json.pre-collections.bak")))
        assertEquals(setOf("orphan", "loose"), Json.decodeFromString<List<HistoryEntry>>(Files.readString(file)).map { it.request.name }.toSet())
        assertEquals(0, h.migrate(), "running it again changes nothing")
        assertEquals(original, Files.readString(home.resolve("history.json.pre-collections.bak")))
        assertEquals(".lighthouse/\n", Files.readString(a.resolve(".gitignore")))
    }

    @Test fun theCapIsPerCollection() {
        val home = tempDir(); val a = collection(home.resolve("a")); val b = collection(home.resolve("b"))
        val h = HistoryStore(home.resolve("history.json"), max = 3); h.sync(listOf(a, b))
        repeat(5) { h.record(req("a$it"), 200, 1, a.toString()) }
        repeat(2) { h.record(req("b$it"), 200, 1, b.toString()) }
        assertEquals(listOf("a4", "a3", "a2"), h.entriesOf(a).map { it.request.name })
        assertEquals(2, h.entriesOf(b).size)
    }

    @Test fun clearingOneCollectionLeavesTheOthers() {
        val home = tempDir(); val a = collection(home.resolve("a")); val b = collection(home.resolve("b"))
        val h = HistoryStore(home.resolve("history.json")); h.sync(listOf(a, b))
        h.record(req("x"), 200, 1, a.toString()); h.record(req("y"), 200, 1, b.toString()); h.record(req("z"), 200, 1, null)
        h.clear(a)
        assertEquals(setOf("y", "z"), h.entries.value.map { it.request.name }.toSet())
        h.delete(h.entriesOf(b).single()); assertTrue(h.entriesOf(b).isEmpty())
        h.clear(); assertTrue(h.entries.value.isEmpty())
    }

    @Test fun daysAreGroupedNewestFirst() {
        val zone = ZoneId.of("UTC")
        val now = java.time.ZonedDateTime.of(2026, 12, 16, 10, 0, 0, 0, zone).toInstant().toEpochMilli()
        fun at(d: Int, h: Int) = java.time.ZonedDateTime.of(2026, 12, d, h, 0, 0, 0, zone).toInstant().toEpochMilli()
        val list = listOf(entry(at(16, 9), "t1", null), entry(at(16, 8), "t2", null), entry(at(15, 23), "y1", null), entry(at(10, 12), "old", null))
        val groups = SidebarTrees.groupByDay(list, now, zone)
        assertEquals(listOf("Today", "Yesterday", "Thu 10 Dec 2026"), groups.map { it.first })
        assertEquals(listOf("t1", "t2"), groups[0].second.map { it.request.name })
    }
}
