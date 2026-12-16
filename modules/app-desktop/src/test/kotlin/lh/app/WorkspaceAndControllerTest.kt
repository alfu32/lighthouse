package lh.app

import kotlinx.coroutines.runBlocking
import lh.app.vm.ResponseState
import lh.app.vm.SessionTab
import lh.app.vm.ThemeMode
import lh.model.HttpSpec
import lh.model.Request
import lh.storage.Layout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class WorkspaceAndControllerTest {

    @Test
    fun createRenameDuplicateMoveDeleteRequestsAndFolders() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        val ws = c.workspace
        ws.createCollection(root, "Demo")
        val folder = ws.createFolder(root, "", "Users")
        val item = ws.createRequest(root, folder, "List users", "GET", "http://x/users")
        assertEquals("users/list-users.req.yaml", item.path)

        val renamed = ws.rename(root, item.path, "Get users")
        assertEquals("users/get-users.req.yaml", renamed)

        val copy = ws.duplicate(root, renamed)
        assertEquals("Get users copy", ws.request(root, copy)!!.request.name)

        val moved = ws.move(root, copy, "")
        assertEquals("get-users-copy.req.yaml", moved)
        assertNotNull(ws.request(root, moved))

        val newFolder = ws.rename(root, folder, "People")
        assertEquals("people", newFolder)
        assertNotNull(ws.request(root, "people/get-users.req.yaml"))
        assertEquals(listOf("people"), ws.folders(root))

        ws.delete(root, "people")
        assertNull(ws.request(root, "people/get-users.req.yaml"))
        assertEquals(1, ws.collection(root)!!.loaded.requests().count())
    }

    @Test
    fun rejectsMovingAFolderIntoItself() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val f = c.workspace.createFolder(root, "", "A")
        val ex = runCatching { c.workspace.move(root, f, "$f/sub") }.exceptionOrNull()
        assertIs<IllegalArgumentException>(ex)
    }

    @Test
    fun searchFindsRequestsByNameAndUrl() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        c.workspace.createRequest(root, "", "Create invoice", "POST", "http://x/invoices")
        assertEquals("Create invoice", c.workspace.search("invoice").single().name)
        assertEquals("Create invoice", c.workspace.search("invoices").single().name)
        assertTrue(c.workspace.search("zzz").isEmpty())
    }

    @Test
    fun previewTabsAreReplacedByTheNextPreviewAndPinnedWhenEdited() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val a = c.workspace.createRequest(root, "", "A").path
        val b = c.workspace.createRequest(root, "", "B").path
        val ta = c.openRequest(root, a)!!
        assertTrue(ta.state.value.preview)
        val tb = c.openRequest(root, b)!!
        assertEquals(1, c.tabs.value.size)
        assertSame(tb, c.activeTab.value)
        tb.update { it.copy(name = "B2") }
        assertFalse(tb.state.value.preview)
        assertTrue(tb.state.value.dirty)
        c.openRequest(root, a)
        assertEquals(2, c.tabs.value.size)
    }

    @Test
    fun saveClearsTheDirtyFlagAndPersistsToDisk() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val p = c.workspace.createRequest(root, "", "A").path
        val tab = c.openRequest(root, p, preview = false)!!
        assertFalse(tab.state.value.dirty)
        tab.update { it.copy(http = it.http!!.copy(url = "http://changed")) }
        assertTrue(tab.state.value.dirty)
        assertTrue(c.save(tab))
        assertFalse(tab.state.value.dirty)
        assertEquals("http://changed", c.workspace.repo.loadRequest(root, p).http!!.url)
    }

    @Test
    fun savingANewTabCreatesTheFile() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val tab = c.newRequest(root, Request(name = "Brand new", http = HttpSpec("POST", "http://n")))
        assertTrue(tab.state.value.dirty)
        c.save(tab)
        assertEquals("brand-new.req.yaml", tab.path)
        assertEquals("POST", c.workspace.repo.loadRequest(root, tab.path!!).http!!.method)
        assertFalse(tab.state.value.dirty)
    }

    @Test
    fun sendingUsesTheActiveEnvironmentAndRecordsHistory() {
        val home = tempDir()
        val engine = FakeEngine()
        val c = newController(home, engine)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        c.workspace.envRepo.save(root, lh.model.Environment("dev", listOf(lh.model.KeyValue("host", "http://dev.test"))))
        c.workspace.refreshEnvironments(root)
        c.workspace.setActiveEnvironment(root, "dev")
        val p = c.workspace.createRequest(root, "", "Ping", "GET", "{{host}}/ping").path
        val tab = c.openRequest(root, p)!!
        runBlocking { c.send(tab).join() }
        val state = tab.response.value
        assertIs<ResponseState.Done>(state)
        assertEquals("http://dev.test/ping", engine.sent.single().request.http!!.url)
        assertEquals(200, state.view.status)
        assertEquals("[info] hello", state.view.logs.single())
        val h = c.history.entries.value.single()
        assertEquals(200, h.status)
        assertEquals("{{host}}/ping", h.url)
        // history survives a restart: it lives in the collection (.lighthouse/history.json) and comes back with the collection
        c.persistSession()
        val restarted = newController(home)
        assertEquals(0, restarted.history.entries.value.size, "nothing is shown before the collection is open")
        restarted.restoreSession()
        assertEquals(1, restarted.history.entries.value.size)
        assertEquals(1, restarted.history.entriesOf(root).size)
    }

    @Test
    fun engineFailureBecomesAFailedState() {
        val c = newController(tempDir(), FakeEngine(fail = "connection refused"))
        val tab = c.newRequest(null, Request(name = "x", http = HttpSpec("GET", "http://nowhere")))
        runBlocking { c.send(tab).join() }
        val s = tab.response.value
        assertIs<ResponseState.Failed>(s)
        assertEquals("connection refused", s.message)
    }

    @Test
    fun sessionIsRestoredWithCollectionsTabsAndEnvironment() {
        val home = tempDir()
        val root = tempDir("col-")
        val first = newController(home)
        first.workspace.createCollection(root, "Demo")
        first.workspace.envRepo.save(root, lh.model.Environment("dev"))
        first.workspace.refreshEnvironments(root)
        first.workspace.setActiveEnvironment(root, "dev")
        val a = first.workspace.createRequest(root, "", "A").path
        val b = first.workspace.createRequest(root, "", "B").path
        first.openRequest(root, a, preview = false)
        first.openRequest(root, b, preview = false)
        first.persistSession()

        val second = newController(home)
        second.restoreSession()
        assertEquals(1, second.workspace.collections.value.size)
        assertEquals(listOf(a, b), second.tabs.value.map { it.path })
        assertEquals(b, second.activeTab.value?.path)
        assertEquals("dev", second.workspace.activeEnvironmentName(root))
        assertEquals(listOf(SessionTab(root.toAbsolutePath().normalize().toString(), a), SessionTab(root.toAbsolutePath().normalize().toString(), b)), second.settings.value.tabs)
    }

    @Test
    fun settingsRoundTripAndThemeResolution() {
        val home = tempDir()
        val c = newController(home)
        c.updateSettings { it.copy(theme = "dark", sidebarWidth = 333) }
        val again = newController(home)
        assertEquals(333, again.settings.value.sidebarWidth)
        assertEquals(ThemeMode.DARK, again.theme())
        assertTrue(ThemeMode.DARK.isDark(false))
        assertFalse(ThemeMode.LIGHT.isDark(true))
        assertTrue(ThemeMode.SYSTEM.isDark(true))
        assertTrue(ThemeMode.detectSystemDark(mapOf("GTK_THEME" to "Adwaita:dark")))
        assertFalse(ThemeMode.detectSystemDark(emptyMap()))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.of("garbage"))
        assertTrue(Layout.slug("A b") == "a-b")
    }

    @Test
    fun openTabsFollowRenamesAndMoves() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val folder = c.workspace.createFolder(root, "", "Users")
        val p = c.workspace.createRequest(root, folder, "List").path
        val tab = c.openRequest(root, p, preview = false)!!

        val renamed = c.workspace.rename(root, p, "Fetch")
        c.onMoved(root, p, renamed, "Fetch")
        assertEquals(renamed, tab.path)
        assertEquals("Fetch", tab.draft.name)
        assertFalse(tab.state.value.dirty)

        val newFolder = c.workspace.rename(root, folder, "People")
        c.onMoved(root, folder, newFolder)
        assertEquals("people/fetch.req.yaml", tab.path)
        assertTrue(c.save(tab))
        assertNotNull(c.workspace.request(root, "people/fetch.req.yaml"))
    }

    @Test
    fun unsavedEditsSurviveARename() {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val p = c.workspace.createRequest(root, "", "A", url = "http://a").path
        val tab = c.openRequest(root, p, preview = false)!!
        tab.update { it.copy(http = it.http!!.copy(url = "http://edited")) }
        val np = c.workspace.rename(root, p, "B")
        c.onMoved(root, p, np, "B")
        assertTrue(tab.state.value.dirty)
        assertEquals("http://edited", tab.draft.http!!.url)
    }

    @Test
    fun sampleCollectionHasRequestsAndEnvironments() {
        val c = newController(tempDir())
        val dir = tempDir("sample-")
        val oc = lh.app.vm.SampleCollection.create(c, dir)
        assertEquals("Getting started", oc.name)
        assertEquals(4, oc.loaded.requests().count())
        assertEquals(listOf("local", "public"), oc.environments)
        assertEquals("public", c.workspace.activeEnvironmentName(oc.root))
        val tab = c.openRequest(oc.root, "ping.req.yaml")!!
        val prepared = c.prepare(tab)
        assertEquals("https://httpbin.org/get", prepared.url)
        assertTrue(prepared.unresolved.isEmpty(), prepared.unresolved.toString())
    }
}
