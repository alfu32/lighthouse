package lh.app

import lh.app.ui.BodyContent
import lh.app.ui.BodyViewer
import lh.app.ui.DialogKind
import lh.app.ui.FileDialogs
import lh.app.ui.FilePurpose
import lh.app.ui.ImportDialog
import lh.app.ui.WindowPrefsPanel
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.nio.file.Files
import javax.swing.AbstractButton
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`): the real UI flows call [FileDialogs] with the right purpose and use what it returns. No native dialog is shown. */
class FileDialogsGuiTest {
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)
    private fun <T> edtGet(block: () -> T): T { var r: Result<T>? = null; SwingUtilities.invokeAndWait { r = runCatching(block) }; return r!!.getOrThrow() }
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
    private fun named(root: Component, name: String): Component = all(root).first { it.name == name }

    @AfterTest fun reset() { FileDialogs.backend = null }

    private fun start(): VariablesFixture {
        val f = VariablesFixture(tempDir("lh-filedlg-gui-").also { System.setProperty("lh.home", it.toString()) })
        f.populate(); f.show()
        return f
    }

    @Test
    fun openCollectionAsksForAFolderWithItsPurposeAndOpensWhatIsReturned() {
        gui()
        val f = start()
        try {
            val other = f.home.resolve("other")
            f.controller.workspace.createCollection(other, "Other")
            f.controller.workspace.close(other)
            assertTrue(f.controller.workspace.collection(other) == null)
            val stub = StubFileDialogs { listOf(other) }
            FileDialogs.backend = stub
            edt { f.frame.openCollectionDialog() }
            assertEquals(listOf(FilePurpose.OPEN_COLLECTION), stub.requests.map { it.purpose })
            assertEquals(DialogKind.CHOOSE_FOLDER, stub.requests.single().kind)
            assertNotNull(f.controller.workspace.collection(other), "the returned folder was opened")
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun importOffersFileAndFolderButtonsAndFillsTheSourceFromTheAnswer() {
        gui()
        val f = start()
        try {
            val file = Files.writeString(f.home.resolve("api.json"), "{}")
            val stub = StubFileDialogs { r -> listOf(if (r.kind == DialogKind.CHOOSE_FOLDER) f.root else file) }
            FileDialogs.backend = stub
            val d = edtGet { ImportDialog(f.frame, f.controller, null) }
            try {
                val source = named(d.contentPane, "import-source") as JTextField
                edt { (named(d.contentPane, "import-browse-file") as AbstractButton).doClick() }
                assertEquals(file.toAbsolutePath().toString(), edtGet { source.text })
                edt { (named(d.contentPane, "import-browse-folder") as AbstractButton).doClick() }
                assertEquals(f.root.toAbsolutePath().toString(), edtGet { source.text })
                assertEquals(listOf(DialogKind.OPEN_FILE, DialogKind.CHOOSE_FOLDER), stub.requests.map { it.kind })
                assertEquals(listOf(FilePurpose.IMPORT, FilePurpose.IMPORT), stub.requests.map { it.purpose })
            } finally { edt { d.dispose() } }
        } finally { edt { f.frame.dispose() } }
    }

    @Test
    fun saveResponseSuggestsAFileNameAndWritesTheBodyToTheReturnedPath() {
        gui()
        val out = tempDir("lh-save-").resolve("body.json")
        val stub = StubFileDialogs { listOf(out) }
        FileDialogs.backend = stub
        edt {
            val v = BodyViewer()
            v.show(BodyContent.ofBytes("""{"a":1}""".toByteArray(), "application/json"))
            v.saveBody()
        }
        val r = stub.requests.single()
        assertEquals(FilePurpose.SAVE_RESPONSE, r.purpose); assertEquals(DialogKind.SAVE_FILE, r.kind); assertEquals("response.json", r.suggestedName)
        assertEquals("""{"a":1}""", Files.readString(out))
    }

    @Test
    fun thePreferencesCheckboxSwitchesTheSystemDialogsOffAndOn() {
        gui()
        val f = start()
        try {
            val p = edtGet { WindowPrefsPanel(f.controller) }
            val box = edtGet { named(p, "pref-system-file-dialogs") as javax.swing.JCheckBox }
            assertEquals("Use system file dialogs", box.text)
            assertTrue(edtGet { box.isSelected } && f.controller.settings.value.useSystemFileDialogs)
            edt { box.doClick() }
            assertFalse(f.controller.settings.value.useSystemFileDialogs)
            assertFalse(lh.app.vm.SettingsStore(f.home.resolve("settings.yaml")).load().useSystemFileDialogs, "persisted")
            edt { box.doClick() }
            assertTrue(f.controller.settings.value.useSystemFileDialogs)
        } finally { edt { f.frame.dispose() } }
    }

    /** Probe only: asks FlatLaf whether it would show a native dialog here (library loads, GTK 3 present) and never opens one. A watchdog fails the test instead of hanging. */
    @Test
    fun theNativeBackendReportsWhetherItIsAvailableWithoutOpeningADialog() {
        gui()
        var answer: Boolean? = null
        var failure: Throwable? = null
        val t = Thread({ try { answer = lh.app.ui.SystemFileDialogBackend.nativeAvailable() } catch (e: Throwable) { failure = e } }, "native-probe").apply { isDaemon = true; start() }
        t.join(8000)
        assertFalse(t.isAlive, "the availability probe hung")
        assertEquals(null, failure)
        val line = "os=${System.getProperty("os.name")} arch=${System.getProperty("os.arch")} toolkit=${java.awt.Toolkit.getDefaultToolkit().javaClass.simpleName} nativeAvailable=$answer"
        System.err.println("NATIVE-FILE-DIALOG: $line")
        Files.writeString(java.nio.file.Path.of("build", "native-file-dialog-probe.txt"), line + "\n")
    }
}
