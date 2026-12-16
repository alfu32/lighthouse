package lh.app

import lh.app.ui.ControllerFileDialogPrefs
import lh.app.ui.FileDialogBackend
import lh.app.ui.FileDialogRequest
import lh.app.ui.FileDialogs
import lh.app.ui.FilePurpose
import lh.app.ui.FileTypeFilter
import lh.app.ui.InMemoryFileDialogPrefs
import lh.app.vm.SettingsStore
import java.awt.Component
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Headless unit tests of the file-dialog helper: remembered folders, extensions, overwrite questions, fallback. No dialog is shown. */
class FileDialogsTest {
    @BeforeTest fun reset() = FileDialogs.resetForTests()
    @AfterTest fun cleanup() = FileDialogs.resetForTests()

    private val json = listOf(FileTypeFilter("JSON", "json"))

    @Test
    fun theLastFolderIsRememberedPerPurpose() {
        val a = tempDir(); val b = tempDir()
        val stub = StubFileDialogs { r -> listOf((if (r.purpose == FilePurpose.IMPORT) a else b).resolve("f.txt")) }
        FileDialogs.backend = stub
        assertEquals(a.resolve("f.txt"), FileDialogs.openFile(null, FilePurpose.IMPORT, "x"))
        assertEquals(b.resolve("f.txt"), FileDialogs.openFile(null, FilePurpose.DATA_FILE, "x"))
        FileDialogs.openFile(null, FilePurpose.IMPORT, "x"); FileDialogs.openFile(null, FilePurpose.DATA_FILE, "x")
        assertEquals(listOf(Path.of(System.getProperty("user.home")), Path.of(System.getProperty("user.home")), a, b), stub.requests.map { it.startDir })
        assertEquals(listOf(FilePurpose.IMPORT, FilePurpose.DATA_FILE, FilePurpose.IMPORT, FilePurpose.DATA_FILE), stub.requests.map { it.purpose })
    }

    @Test
    fun aCancelledDialogRemembersNothingAndReturnsNull() {
        val prefs = InMemoryFileDialogPrefs().also { FileDialogs.prefs = it }
        FileDialogs.backend = StubFileDialogs { null }
        assertNull(FileDialogs.openFile(null, FilePurpose.IMPORT, "x"))
        assertNull(FileDialogs.saveFile(null, FilePurpose.EXPORT, "x", "a.json", json))
        assertTrue(prefs.dirs.isEmpty())
    }

    @Test
    fun startFolderFallsBackToTheActiveCollectionThenHome() {
        val remembered = tempDir(); val active = tempDir()
        val prefs = InMemoryFileDialogPrefs(fallback = active).also { FileDialogs.prefs = it }
        assertEquals(active, FileDialogs.startDir(FilePurpose.EXPORT, null))
        prefs.dirs[FilePurpose.EXPORT.key] = remembered
        assertEquals(remembered, FileDialogs.startDir(FilePurpose.EXPORT, null))
        assertEquals(active, FileDialogs.startDir(FilePurpose.IMPORT, null), "another purpose does not see it")
        Files.delete(remembered)
        assertEquals(active, FileDialogs.startDir(FilePurpose.EXPORT, null), "a folder that is gone is skipped")
        prefs.fallback = null
        assertEquals(Path.of(System.getProperty("user.home")), FileDialogs.startDir(FilePurpose.IMPORT, null))
        val file = Files.createTempFile(tempDir(), "f", ".txt")
        assertEquals(file.parent, FileDialogs.startDir(FilePurpose.IMPORT, file), "an explicit file starts in its folder, before the remembered one")
    }

    @Test
    fun rememberedFoldersArePersistedInTheSettingsFile() {
        val home = tempDir(); val dir = tempDir()
        val c = newController(home)
        FileDialogs.prefs = ControllerFileDialogPrefs(c)
        FileDialogs.backend = StubFileDialogs { listOf(dir.resolve("x.yaml")) }
        FileDialogs.openFile(null, FilePurpose.GLOBALS, "x")
        assertEquals(dir.toString(), SettingsStore(home.resolve("settings.yaml")).load().lastDirs["globals"])
        assertEquals(dir, ControllerFileDialogPrefs(newController(home)).lastDir("globals"))
        assertTrue(SettingsStore(home.resolve("settings.yaml")).load().useSystemFileDialogs, "the system dialog is the default")
    }

    @Test
    fun theDefaultExtensionIsAppendedOnlyWhenTheNameHasNone() {
        val d = tempDir()
        assertEquals(d.resolve("report.json"), FileDialogs.withExtension(d.resolve("report"), json))
        assertEquals(d.resolve("report.txt"), FileDialogs.withExtension(d.resolve("report.txt"), json))
        assertEquals(d.resolve(".hidden"), FileDialogs.withExtension(d.resolve(".hidden"), json))
        assertEquals(d.resolve("report"), FileDialogs.withExtension(d.resolve("report"), emptyList()))
        FileDialogs.backend = StubFileDialogs { listOf(d.resolve("typed")) }
        assertEquals(d.resolve("typed.json"), FileDialogs.saveFile(null, FilePurpose.EXPORT, "x", "a.json", json))
    }

    @Test
    fun aDialogThatDoesNotAskGetsExactlyOneOverwriteQuestion() {
        val d = tempDir(); val target = Files.writeString(d.resolve("a.json"), "old")
        val asked = ArrayList<Path>()
        FileDialogs.confirmOverwrite = { _, p -> asked.add(p); false }
        FileDialogs.backend = StubFileDialogs(confirmsOverwrite = false) { listOf(target) }
        assertNull(FileDialogs.saveFile(null, FilePurpose.EXPORT, "x", "a.json", json), "declined: nothing is returned")
        assertEquals(listOf(target), asked)
        FileDialogs.confirmOverwrite = { _, p -> asked.add(p); true }
        assertEquals(target, FileDialogs.saveFile(null, FilePurpose.EXPORT, "x", "a.json", json))
        assertEquals(2, asked.size)
        // a new file is never asked about
        FileDialogs.backend = StubFileDialogs(confirmsOverwrite = false) { listOf(d.resolve("fresh.json")) }
        FileDialogs.saveFile(null, FilePurpose.EXPORT, "x", "a.json", json)
        assertEquals(2, asked.size)
    }

    @Test
    fun aDialogThatAsksItselfIsNotAskedAgainUnlessWeChangedTheName() {
        val d = tempDir(); val target = Files.writeString(d.resolve("a.json"), "old"); Files.writeString(d.resolve("b.json"), "old")
        val asked = ArrayList<Path>()
        FileDialogs.confirmOverwrite = { _, p -> asked.add(p); true }
        FileDialogs.backend = StubFileDialogs(confirmsOverwrite = true) { listOf(target) }
        FileDialogs.saveFile(null, FilePurpose.EXPORT, "x", "a.json", json)
        assertTrue(asked.isEmpty(), "the native dialog already asked")
        // the user typed "b" and we completed it to b.json, which the dialog never saw
        FileDialogs.backend = StubFileDialogs(confirmsOverwrite = true) { listOf(d.resolve("b")) }
        FileDialogs.saveFile(null, FilePurpose.EXPORT, "x", "a.json", json)
        assertEquals(listOf(d.resolve("b.json")), asked)
    }

    private class Recording(override val name: String, val result: List<Path>?, val fail: Boolean = false) : FileDialogBackend {
        override val confirmsOverwrite = true
        var calls = 0
        override fun show(owner: Component?, request: FileDialogRequest): List<Path>? { calls++; if (fail) throw UnsatisfiedLinkError("no natives"); return result }
    }

    @Test
    fun aNativeDialogThatThrowsFallsBackToSwingAndStaysThere() {
        val f = tempDir().resolve("x.txt")
        val system = Recording("system", null, fail = true); val swing = Recording("swing", listOf(f))
        FileDialogs.systemBackend = system; FileDialogs.swingBackend = swing
        assertEquals(f, FileDialogs.openFile(null, FilePurpose.IMPORT, "x"))
        assertEquals(f, FileDialogs.openFile(null, FilePurpose.IMPORT, "x"))
        assertEquals(1, system.calls, "the broken native dialog is tried once, then skipped")
        assertEquals(2, swing.calls)
    }

    @Test
    fun theSystemDialogIsUsedWhenOnAndSwingWhenTheSettingIsOff() {
        val f = tempDir().resolve("x.txt")
        val system = Recording("system", listOf(f)); val swing = Recording("swing", listOf(f))
        FileDialogs.systemBackend = system; FileDialogs.swingBackend = swing
        val prefs = InMemoryFileDialogPrefs().also { FileDialogs.prefs = it }
        FileDialogs.openFile(null, FilePurpose.IMPORT, "x")
        assertEquals(1 to 0, system.calls to swing.calls)
        prefs.useSystem = false
        FileDialogs.openFile(null, FilePurpose.IMPORT, "x")
        assertEquals(1 to 1, system.calls to swing.calls)
        assertFalse(prefs.useSystem)
    }
}
