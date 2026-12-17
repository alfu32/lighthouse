package lh.app.proto.sql

import kotlinx.serialization.json.JsonPrimitive
import lh.app.newController
import lh.app.tempDir
import lh.app.vm.AppController
import lh.app.vm.ResponseState
import lh.app.vm.SqlScopes
import lh.app.vm.VariablesManager
import lh.model.KeyValue
import lh.model.Request
import lh.model.SqlDefaults
import lh.model.SqlSpec
import lh.storage.FolderMeta
import lh.storage.SqlField
import lh.storage.SqlOrigin
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-SQL-07 without a window: the Database settings model, what a request tab sees, the helper's save targets and a real send through the controller. */
class SqlInheritVmTest {
    private val n = System.nanoTime()
    private val url = "jdbc:h2:mem:inhvm_$n;DB_CLOSE_DELAY=-1"

    private class Fixture(val c: AppController, val root: Path)

    private fun fixture(): Fixture {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Shop")
        c.workspace.repo.saveConfig(root, c.workspace.collection(root)!!.loaded.config.copy(vars = listOf(KeyValue("shop.url", url), KeyValue("shop.password", "pw-inh-vm-9", secret = true))))
        c.workspace.repo.createFolder(root, "Orders", FolderMeta(name = "Orders"))
        c.workspace.reload(root)
        return Fixture(c, root)
    }

    private fun Fixture.collectionSettings(d: SqlDefaults) = c.scopeTabs.open(root, "", reveal = false).also { m -> m.update { it.copy(sql = d) }; assertTrue(m.save()) }
    private fun Fixture.folderSettings(d: SqlDefaults) = c.scopeTabs.open(root, "Orders", reveal = false).also { m -> m.update { it.copy(sql = d) }; assertTrue(m.save()) }

    private fun await(tab: lh.app.vm.RequestTabModel): ResponseState {
        val end = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < end) { tab.response.value.let { if (it is ResponseState.Done || it is ResponseState.Failed) return it }; Thread.sleep(25) }
        error("timed out")
    }

    @Test fun `settings save the Database block, an empty block writes nothing and the summary names the origins`() {
        val f = fixture()
        val m = f.collectionSettings(SqlDefaults(connection = "{{shop.url}}", user = "sa", password = "{{shop.password}}", maxRows = 500))
        val text = Files.readString(f.root.resolve("lighthouse.yaml"))
        assertTrue("sql:" in text && "connection: \"{{shop.url}}\"" in text.replace("'", "\"") && "maxRows: 500" in text, text)
        assertEquals("database", Regex("database").find(m.summary())?.value)
        // clearing everything removes the block again
        m.update { it.copy(sql = SqlDefaults()) }; assertTrue(m.dirty); m.update { it.copy(sql = null) }; assertTrue(m.save())
        assertFalse("sql" in Files.readString(f.root.resolve("lighthouse.yaml")))

        f.collectionSettings(SqlDefaults(connection = "{{shop.url}}", user = "sa", password = "{{shop.password}}", maxRows = 500))
        f.folderSettings(SqlDefaults(user = "orders_ro", readOnly = true))
        val e = SqlScopes.effectiveAt(f.c, f.root, "Orders", f.c.scopeTabs.find(f.root, "Orders")!!.draft.sql)
        val here = SqlScopes.hereOrigin(f.c, f.root, "Orders")
        val line = SqlScopes.summary(e, here) { f.c.frozenScopeVariables(f.root, "Orders").interpolate(it).text }
        assertTrue("jdbc:h2:mem:inhvm_" in line && "(from the collection)" in line, line)
        assertTrue("user orders_ro (set here)" in line && "read-only (set here)" in line && "row limit 500 (from the collection)" in line, line)
        assertFalse("pw-inh-vm-9" in line, line)
    }

    @Test fun `a request tab sees the inherited values with their origin and its own values override them`() {
        val f = fixture()
        f.collectionSettings(SqlDefaults(connection = "{{shop.url}}", user = "sa", password = "{{shop.password}}", maxRows = 500))
        f.folderSettings(SqlDefaults(user = "orders_ro"))
        val item = f.c.workspace.repo.createRequest(f.root, "Orders", Request(name = "q", protocol = "sql", sql = SqlSpec(sql = "select 1")))
        f.c.workspace.reload(f.root)
        val tab = f.c.openRequest(f.root, item.path, preview = false)!!
        val v = assertNotNull(SqlScopes.viewFor(f.c, tab))
        assertEquals("{{shop.url}}", v.effective.spec.connection)
        assertEquals(SqlOrigin.Kind.COLLECTION, v.effective.origin(SqlField.CONNECTION).kind)
        assertEquals("from the collection", SqlScopes.originText(v.effective.origin(SqlField.CONNECTION)))
        assertEquals("orders_ro", v.effective.spec.user); assertEquals("from folder Orders", SqlScopes.originText(v.effective.origin(SqlField.USER)))
        assertEquals(500, v.effective.spec.maxRows)
        // overriding: the request keeps seeing what it would inherit
        tab.update { r -> r.copy(sql = r.sql!!.copy(connection = "jdbc:h2:mem:own_$n", maxRows = 1000)) }
        val o = assertNotNull(SqlScopes.viewFor(f.c, tab))
        assertEquals(SqlOrigin.REQUEST, o.effective.origin(SqlField.CONNECTION)); assertEquals("{{shop.url}}", o.inherited.spec.connection)
        assertEquals(1000, o.effective.spec.maxRows); assertEquals(500, o.inherited.spec.maxRows)
        // "Use inherited": clearing the request's value (what the button does) gives the inherited one back
        tab.update { r -> r.copy(sql = r.sql!!.copy(connection = "", maxRows = null)) }
        val b = assertNotNull(SqlScopes.viewFor(f.c, tab))
        assertEquals("{{shop.url}}", b.effective.spec.connection); assertEquals(500, b.effective.spec.maxRows)
        // "Open <folder> settings" opens the tab and asks for its Database section
        val m = assertNotNull(SqlScopes.openSettings(f.c, f.root, b.inherited.origin(SqlField.USER)))
        assertEquals("Orders", m.folderPath); assertEquals("Database", m.section.value)
        assertEquals("", assertNotNull(SqlScopes.openSettings(f.c, f.root, b.inherited.origin(SqlField.CONNECTION))).folderPath)
    }

    @Test fun `a new SQL request starts blank, runs on the inherited connection and the password is not in the request file`() {
        val f = fixture()
        f.collectionSettings(SqlDefaults(connection = "{{shop.url}}", user = "sa", password = "{{shop.password}}"))
        val blank = lh.app.proto.Protocols.blank("sql", "New")
        assertEquals(SqlSpec(), blank.sql)
        val item = lh.app.proto.ProtoFiles.create(f.c, f.root, "Orders", "People", "sql")
        f.c.workspace.reload(f.root)
        val tab = f.c.openRequest(f.root, item.path, preview = false)!!
        assertEquals("", tab.draft.sql!!.connection)
        tab.update { r -> r.copy(sql = r.sql!!.copy(sql = "create table people(id int); insert into people values (7); select id from people")) }
        f.c.send(tab)
        val done = assertIs<ResponseState.Done>(await(tab))
        val res = lh.sql.SqlResult.parse(String(done.view.bodyBytes))
        assertTrue(res.ok, res.toString()); assertEquals("7", (res.resultSets.single().rows.single().single() as JsonPrimitive).content)
        assertTrue(res.connection!!.url.startsWith("jdbc:h2:mem:inhvm_"), res.connection.toString())
        assertTrue(f.root.toFile().walkTopDown().filter { it.isFile && (it.name.endsWith(".req.yaml") || it.name == "_folder.yaml") }.none { "pw-inh-vm-9" in it.readText() })
        // the history shows the inherited connection
        val until = System.currentTimeMillis() + 10_000
        while (f.c.history.entriesOf(f.root).isEmpty() && System.currentTimeMillis() < until) Thread.sleep(25)
        assertEquals("{{shop.url}}", f.c.history.entriesOf(f.root).first().address)
    }

    @Test fun `an inherited connection to a file outside the collection asks for trust and creates nothing when declined`() {
        val f = fixture()
        val outside = tempDir("outside-").resolve("o.db")
        f.collectionSettings(SqlDefaults(connection = "jdbc:sqlite:" + outside.toString().replace('\\', '/')))
        val item = f.c.workspace.repo.createRequest(f.root, "", Request(name = "q", protocol = "sql", sql = SqlSpec(sql = "select 1")))
        f.c.workspace.reload(f.root)
        var asked = 0; var answer = false
        f.c.trustPrompt = { _, _ -> asked++; answer }
        val tab = f.c.openRequest(f.root, item.path, preview = false)!!
        f.c.send(tab)
        val declined = await(tab)
        assertEquals(1, asked)
        assertTrue(declined is ResponseState.Failed && "outside the collection folder" in declined.message, declined.toString())
        assertFalse(Files.exists(outside))
        answer = true; tab.setResponse(ResponseState.Idle); f.c.send(tab)
        assertIs<ResponseState.Done>(await(tab))
        assertTrue(Files.exists(outside))
    }

    @Test fun `the helper's save targets write the Database block, keeping a pending draft of an open settings tab`() {
        val f = fixture()
        val item = f.c.workspace.repo.createRequest(f.root, "Orders", Request(name = "q", protocol = "sql", sql = SqlSpec(sql = "select 1")))
        f.c.workspace.reload(f.root)
        val tab = f.c.openRequest(f.root, item.path, preview = false)!!
        val targets = SqlScopes.targetsFor(f.c, tab, null)
        assertEquals(listOf("this collection's Database settings", "folder Orders's Database settings"), targets.map { it.label })
        assertEquals("saved", SqlScopes.setDefaults(f.c, targets[0], "{{db.url}}", "{{db.user}}", "{{db.password}}"))
        assertEquals(SqlDefaults(connection = "{{db.url}}", user = "{{db.user}}", password = "{{db.password}}"), f.c.workspace.collection(f.root)!!.loaded.config.sql)
        assertEquals("saved", SqlScopes.setDefaults(f.c, targets[1], "{{o.url}}", "", ""))
        assertEquals(SqlDefaults(connection = "{{o.url}}"), f.c.workspace.repo.loadFolderMeta(f.root, "Orders").sql)
        // an open settings tab with unsaved edits keeps them and only gets the values in its draft
        val m = f.c.scopeTabs.open(f.root, "Orders", reveal = false)
        m.update { it.copy(docs = "pending") }
        assertTrue(SqlScopes.setDefaults(f.c, targets[1], "{{p.url}}", "", "").startsWith("set in the open settings tab"))
        assertEquals("{{p.url}}", m.draft.sql!!.connection); assertEquals("{{o.url}}", f.c.workspace.repo.loadFolderMeta(f.root, "Orders").sql!!.connection)
        // from a settings tab the only target is that tab's own scope
        assertEquals(listOf("folder Orders's Database settings"), SqlScopes.targetsFor(f.c, null, m).map { it.label })
        assertNull(SqlScopes.targetsFor(f.c, null, null).firstOrNull())
    }

    @Test fun `variables used only by a Database block count as used, and unresolved ones are reported`() {
        val f = fixture()
        f.collectionSettings(SqlDefaults(connection = "{{shop.url}}", user = "{{nowhere.user}}"))
        val vm = VariablesManager(f.c)
        vm.select(lh.app.vm.ContextChoice("collection", "Collection"))
        assertEquals(setOf("nowhere.user"), vm.unresolvedUsed())
        val item = f.c.workspace.repo.createRequest(f.root, "", Request(name = "q", protocol = "sql", sql = SqlSpec(sql = "select 1")))
        f.c.workspace.reload(f.root)
        val tab = f.c.openRequest(f.root, item.path, preview = false)!!
        assertEquals(setOf("nowhere.user"), f.c.prepare(tab).unresolved)
    }

    @Test fun `the Database tab can tell what comes from above and what is only a built-in default`() {
        val f = fixture()
        f.collectionSettings(SqlDefaults(connection = "{{shop.url}}", maxRows = 500))
        val none = SqlScopes.effectiveAbove(f.c, f.root, "")
        assertNull(none.spec.maxRows); assertEquals(SqlOrigin.NONE, none.origin(SqlField.MAX_ROWS))
        val above = SqlScopes.effectiveAbove(f.c, f.root, "Orders")
        assertEquals(500, above.spec.maxRows); assertEquals("from the collection", SqlScopes.originText(above.origin(SqlField.MAX_ROWS)))
    }
}
