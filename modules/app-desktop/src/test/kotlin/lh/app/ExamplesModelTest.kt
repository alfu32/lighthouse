package lh.app

import lh.app.vm.ExampleOutcome
import lh.app.vm.ExamplesModel
import lh.app.vm.RequestTabModel
import lh.app.vm.ResponseView
import lh.app.vm.ResponseViews
import lh.exec.HttpResponse
import lh.exec.Timings
import lh.model.HttpSpec
import lh.model.Request
import lh.storage.CollectionRepository
import lh.storage.Example
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The saved examples of a request tab: what is stored, the names, the refusals and following the request file. */
class ExamplesModelTest {
    private val repo = CollectionRepository()
    private val root: Path = tempDir("ex-col-").also { repo.create(it, "C") }.toAbsolutePath().normalize()
    private val changed = mutableListOf<Path>()

    private fun openTab(name: String = "Users"): RequestTabModel {
        val item = repo.createRequest(root, "", Request(name = name, http = HttpSpec("GET", "http://127.0.0.1/users")))
        return RequestTabModel("t", root, item.path, item.request, item.request)
    }

    private fun model(tab: RequestTabModel) = ExamplesModel(tab, repo) { changed.add(it) }

    private fun view(
        status: Int = 200, text: String = "OK", body: ByteArray = """{"users":[1,2]}""".toByteArray(), ct: String? = "application/json",
        headers: List<Pair<String, String>> = emptyList(), size: Long = body.size.toLong(), bodyFile: String? = null,
    ): ResponseView = ResponseViews.from(HttpResponse(status, text, listOfNotNull(ct?.let { "Content-Type" to it }) + headers, body, Timings(totalMs = 5), sizeBytes = size, bodyFile = bodyFile))

    private fun onDisk(tab: RequestTabModel) = repo.loadExamples(root, tab.path!!, mutableListOf())

    @Test
    fun addStoresStatusHeadersBodyAndContentTypeUnderADefaultName() {
        val tab = openTab(); val m = model(tab)
        val r = m.add(view(headers = listOf("X-Id" to "7", "Content-Length" to "15", "Content-Encoding" to "gzip")))
        assertEquals(ExampleOutcome.Done("200 OK"), r)
        val e = onDisk(tab).single()
        assertEquals(Example("200 OK", 200, listOf(lh.model.KeyValue("Content-Type", "application/json"), lh.model.KeyValue("X-Id", "7")), """{"users":[1,2]}""", "application/json"), e)
        assertEquals(listOf(e), m.examples.value)
        assertEquals(listOf(root), changed)
        assertTrue(Files.exists(root.resolve(repo.examplesPath(tab.path!!))))
        // the tab's request is untouched: examples are not part of the unsaved state
        assertFalse(tab.state.value.dirty)
    }

    @Test
    fun defaultNameFallsBackToResponseWithoutAReasonPhrase() {
        assertEquals("204 Response", model(openTab()).defaultName(view(status = 204, text = "")))
    }

    @Test
    fun setCookieIsLeftOutByDefaultAndKeptOnRequest() {
        val tab = openTab(); val m = model(tab)
        val v = view(headers = listOf("Set-Cookie" to "sid=abc; HttpOnly", "set-cookie" to "b=2", "X-Id" to "7"))
        m.add(v, "without")
        m.add(v, "with", dropSetCookie = false)
        val (without, with) = onDisk(tab)
        assertEquals(listOf("Content-Type", "X-Id"), without.headers.map { it.key })
        assertEquals(listOf("Content-Type", "Set-Cookie", "set-cookie", "X-Id"), with.headers.map { it.key })
    }

    @Test
    fun namesStayUniqueOnAddAndRename() {
        val tab = openTab(); val m = model(tab)
        assertEquals(ExampleOutcome.Done("200 OK"), m.add(view()))
        assertEquals(ExampleOutcome.Done("200 OK (2)"), m.add(view()))
        assertEquals(ExampleOutcome.Done("200 ok (3)"), m.add(view(), "200 ok"))
        assertEquals(ExampleOutcome.Done("Other"), m.rename("200 ok (3)", "Other"))
        assertEquals(ExampleOutcome.Done("200 OK (3)"), m.rename("Other", "200 OK"))
        assertEquals(listOf("200 OK", "200 OK (2)", "200 OK (3)"), onDisk(tab).map { it.name })
        // renaming to its own name, or to nothing, changes nothing
        assertEquals(ExampleOutcome.Done("200 OK"), m.rename("200 OK", "200 OK"))
        assertEquals(ExampleOutcome.Done("200 OK"), m.rename("200 OK", "  "))
        assertEquals(listOf("200 OK", "200 OK (2)", "200 OK (3)"), onDisk(tab).map { it.name })
        assertIs<ExampleOutcome.Refused>(m.rename("missing", "x"))
    }

    @Test
    fun deleteRemovesOneAndTheLastDeleteRemovesTheFile() {
        val tab = openTab(); val m = model(tab)
        m.add(view(), "a"); m.add(view(status = 404, text = "Not Found"), "b")
        assertEquals(ExampleOutcome.Done("a"), m.delete("a"))
        assertEquals(listOf("b"), onDisk(tab).map { it.name })
        val file = root.resolve(repo.examplesPath(tab.path!!))
        assertTrue(Files.exists(file))
        m.delete("b")
        assertFalse(Files.exists(file))
        assertEquals(emptyList(), m.examples.value)
        assertIs<ExampleOutcome.Refused>(m.delete("b"))
    }

    @Test
    fun refusesBinaryLargeTruncatedAndUnsavedResponses() {
        val tab = openTab(); val m = model(tab)
        val png = view(body = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0, 0, 1, 2), ct = "image/png")
        assertEquals(ExamplesModel.TEXT_ONLY, m.refusal(png))
        assertEquals("Only text responses up to 1 MiB can be saved as examples.", (m.add(png) as ExampleOutcome.Refused).message)
        val big = view(body = ByteArray(1024 * 1024 + 1) { 'a'.code.toByte() }, ct = "text/plain")
        assertEquals(ExamplesModel.TEXT_ONLY, m.refusal(big))
        assertNull(m.refusal(view(body = ByteArray(1024 * 1024) { 'a'.code.toByte() }, ct = "text/plain")))
        val truncated = view(body = "head".toByteArray(), ct = "text/plain", size = 90_000_000, bodyFile = "/tmp/body.bin")
        assertTrue(m.refusal(truncated)!!.contains("truncated"))
        assertEquals("Send the request first.", m.refusal(null))
        assertFalse(Files.exists(root.resolve(repo.examplesPath(tab.path!!))))

        val unsaved = RequestTabModel("u", root, null, null, Request(name = "New", http = HttpSpec("GET", "http://127.0.0.1/")))
        val um = model(unsaved)
        assertFalse(um.canStore)
        assertNull(um.fileName)
        assertEquals("Save the request to a collection first.", (um.add(view()) as ExampleOutcome.Refused).message)
        assertEquals(emptyList(), um.reload())
        assertEquals(emptyList(), changed)
    }

    @Test
    fun reloadPicksUpAnExternalChangeAndChangesStartFromTheFileOnDisk() {
        val tab = openTab(); val m = model(tab)
        m.add(view(), "mine")
        // a Git pull or an import writes the file behind the model's back
        repo.saveExamples(root, tab.path!!, listOf(Example("theirs", 500, body = "boom"), Example("mine", 200)))
        assertEquals(listOf("mine"), m.examples.value.map { it.name })
        assertEquals(listOf("theirs", "mine"), m.reload().map { it.name })
        assertEquals(listOf("theirs", "mine"), m.examples.value.map { it.name })
        // and a change made without reloading first still keeps what is on disk
        repo.saveExamples(root, tab.path!!, listOf(Example("theirs", 500), Example("mine", 200), Example("more", 201)))
        m.add(view(), "added")
        assertEquals(listOf("theirs", "mine", "more", "added"), onDisk(tab).map { it.name })
    }

    @Test
    fun anUnreadableExamplesFileIsNeverOverwritten() {
        val tab = openTab(); val m = model(tab)
        val file = root.resolve(repo.examplesPath(tab.path!!))
        Files.writeString(file, "examples: [ {{{ not yaml")
        val r = m.add(view())
        assertTrue((r as ExampleOutcome.Refused).message.contains("cannot be read"), r.message)
        assertEquals("examples: [ {{{ not yaml", Files.readString(file))
    }

    @Test
    fun followsTheTabsCurrentPathWhenTheRequestIsRenamedMovedDuplicatedOrDeleted() {
        val tab = openTab(); val m = model(tab)
        m.add(view(), "first")
        val oldPath = tab.path!!

        // rename: the repository moves the examples file; the tab follows the request
        val renamed = repo.renameRequest(root, oldPath, "People")
        tab.relocate(renamed, "People")
        assertEquals(listOf("first"), m.reload().map { it.name })
        m.add(view(status = 404, text = "Not Found"))
        assertEquals(listOf("first", "404 Not Found"), repo.loadExamples(root, renamed, mutableListOf()).map { it.name })
        assertEquals(emptyList(), repo.loadExamples(root, oldPath, mutableListOf()), "nothing is written under the stale path")
        assertFalse(Files.exists(root.resolve(repo.examplesPath(oldPath))))

        // move into a folder
        repo.createFolder(root, "api")
        val moved = "api/" + renamed.substringAfterLast('/')
        repo.move(root, renamed, moved)
        tab.relocate(moved)
        assertEquals(2, m.reload().size)
        m.delete("first")
        assertEquals(listOf("404 Not Found"), repo.loadExamples(root, moved, mutableListOf()).map { it.name })

        // a copy made of the file has its own examples; the model keeps to the tab's file
        val copy = repo.createRequest(root, "api", Request(name = "People copy", http = HttpSpec("GET", "http://127.0.0.1/users")))
        repo.saveExamples(root, copy.path, repo.loadExamples(root, moved, mutableListOf()))
        m.add(view(), "only here")
        assertEquals(listOf("404 Not Found"), repo.loadExamples(root, copy.path, mutableListOf()).map { it.name })

        // delete: the repository removes the examples with the request; the model then shows none
        repo.delete(root, moved)
        assertEquals(emptyList(), m.reload())
    }

    @Test
    fun aFirstSaveMakesTheSameModelWork() {
        val unsaved = RequestTabModel("u", root, null, null, Request(name = "Later", http = HttpSpec("GET", "http://127.0.0.1/")))
        val m = model(unsaved)
        assertIs<ExampleOutcome.Refused>(m.add(view()))
        val item = repo.createRequest(root, "", unsaved.draft)
        unsaved.markSaved(item.path, item.request, root)
        assertTrue(m.canStore)
        assertEquals(ExampleOutcome.Done("200 OK"), m.add(view()))
        assertEquals("later.examples.yaml", m.fileName)
    }
}
