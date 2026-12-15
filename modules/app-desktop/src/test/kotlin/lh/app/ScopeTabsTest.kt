package lh.app

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.app.vm.AppController
import lh.app.vm.SessionScopeTab
import lh.model.KeyValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Collection and folder settings are editor tabs: one per scope, re-focused when asked again, closed and followed like request tabs. */
class ScopeTabsTest {
    private class Fixture(val c: AppController, val root: java.nio.file.Path)

    private fun fixture(home: java.nio.file.Path = tempDir()): Fixture {
        val c = newController(home)
        val (root, _) = buildInheritanceDemo(c, tempDir("col-").resolve("c"))
        return Fixture(c, root.toAbsolutePath().normalize())
    }

    @Test
    fun oneTabPerScopeAndAskingAgainRevealsTheOpenOne() {
        val f = fixture()
        val tabs = f.c.scopeTabs
        val revealed = mutableListOf<Any>()
        val job = f.c.scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { tabs.reveal.collect { revealed += it } }
        try {
            val col = tabs.open(f.root)
            val folder = tabs.open(f.root, "orders")
            assertEquals(2, tabs.tabs.value.size)
            assertTrue(col.isCollection)
            assertFalse(folder.isCollection)
            assertNotSame(col, folder)

            assertSame(col, tabs.open(f.root), "asking again returns the open tab")
            assertSame(folder, tabs.open(f.root, "orders"))
            assertEquals(2, tabs.tabs.value.size, "no duplicate tabs")
            assertEquals(listOf<Any>(col, folder, col, folder), revealed, "every request to open reveals the tab, new or not")
        } finally { job.cancel() }
    }

    @Test
    fun restoringAWorkspaceDoesNotStealFocus() {
        val f = fixture()
        val revealed = mutableListOf<Any>()
        val job = f.c.scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { f.c.scopeTabs.reveal.collect { revealed += it } }
        try {
            f.c.scopeTabs.open(f.root, "orders", reveal = false)
            assertEquals(1, f.c.scopeTabs.tabs.value.size)
            assertTrue(revealed.isEmpty())
        } finally { job.cancel() }
    }

    @Test
    fun editsMakeTheTabDirtyAndSavingCleansIt() {
        val f = fixture()
        val tab = f.c.scopeTabs.open(f.root, "orders")
        assertFalse(tab.dirty)
        assertEquals(emptyList(), f.c.scopeTabs.dirtyTabs())
        tab.update { it.copy(headers = it.headers + KeyValue("X-New", "1")) }
        assertEquals(listOf(tab), f.c.scopeTabs.dirtyTabs())
        assertTrue(tab.save())
        assertEquals(emptyList(), f.c.scopeTabs.dirtyTabs())
        assertTrue(f.c.workspace.repo.loadFolderMeta(f.root, "orders").headers.any { it.key == "X-New" })
    }

    @Test
    fun closingACollectionOrDeletingAFolderClosesItsSettingsTabs() {
        val f = fixture()
        val col = f.c.scopeTabs.open(f.root)
        f.c.scopeTabs.open(f.root, "orders")
        f.c.scopeTabs.open(f.root, "orders/admin")

        f.c.closeTabsFor(f.root, "orders")
        assertEquals(listOf(col), f.c.scopeTabs.tabs.value, "the folder and the folder below it are gone, the collection stays")

        f.c.closeTabsFor(f.root)
        assertEquals(emptyList(), f.c.scopeTabs.tabs.value)
    }

    @Test
    fun renamingAFolderMovesItsOpenTabsAndNestedOnes() = runBlocking {
        val f = fixture()
        val orders = f.c.scopeTabs.open(f.root, "orders")
        val admin = f.c.scopeTabs.open(f.root, "orders/admin")
        val col = f.c.scopeTabs.open(f.root)
        orders.update { it.copy(headers = it.headers + KeyValue("X-Pending", "1")) }

        f.c.onMoved(f.root, "orders", "sales")

        assertEquals("sales", orders.folderPath)
        assertEquals("sales/admin", admin.folderPath)
        assertEquals("", col.folderPath)
        assertEquals("sales", orders.state.value.location, "the state changes so the tab header refreshes")
        assertTrue(orders.dirty, "unsaved edits survive the move")
        assertSame(orders, f.c.scopeTabs.find(f.root, "sales"))
    }

    @Test
    fun settingsTabsAreRestoredWithTheSession() {
        val home = tempDir()
        val first = fixture(home)
        first.c.scopeTabs.open(first.root)
        first.c.scopeTabs.open(first.root, "orders/admin")
        first.c.persistSession()
        val expected = listOf(SessionScopeTab(first.root.toString(), ""), SessionScopeTab(first.root.toString(), "orders/admin"))
        assertEquals(expected, first.c.settings.value.scopeTabs)

        val second = newController(home)
        second.restoreSession()
        assertEquals(expected, second.scopeTabs.toSession())
        assertTrue(second.scopeTabs.tabs.value.all { !it.dirty })
    }

    @Test
    fun aFolderThatNoLongerExistsIsSkippedOnRestore() {
        val home = tempDir()
        val first = fixture(home)
        first.c.scopeTabs.open(first.root, "orders/admin")
        first.c.persistSession()
        java.nio.file.Files.walk(first.root.resolve("orders")).sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.delete(it) }

        val second = newController(home)
        second.restoreSession()   // must not throw
        assertEquals(1, second.workspace.collections.value.size)
    }

    @Test
    fun openingARequestAgainAsksTheWindowToBringItsTabForward() = runBlocking {
        val f = fixture()
        val path = f.c.workspace.collection(f.root)!!.loaded.requests().first().path
        val seen = mutableListOf<AppController.UiEvent>()
        val job = f.c.scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) { f.c.events.collect { seen += it } }
        try {
            val tab = f.c.openRequest(f.root, path, preview = false)!!
            f.c.scopeTabs.open(f.root)          // a settings tab is now in front
            f.c.openRequest(f.root, path, preview = false)   // click the same request again: no state change, but the tab must come forward
            f.c.activate(tab)
            assertEquals(3, seen.filterIsInstance<AppController.UiEvent.RevealTab>().count { it.tab === tab })
        } finally { job.cancel() }
    }
}
