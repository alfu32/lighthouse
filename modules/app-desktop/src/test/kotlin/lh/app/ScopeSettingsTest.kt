package lh.app

import lh.app.vm.HeaderOverrides
import lh.app.vm.InheritedHeader
import lh.app.vm.InheritedScript
import lh.app.vm.InheritedVar
import lh.app.vm.InheritedView
import lh.app.vm.InheritedViews
import lh.app.vm.ScopeSettings
import lh.app.vm.ScopeSettingsModel
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import lh.storage.CollectionConfig
import lh.storage.FolderMeta
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InheritedViewTest {
    private val config = CollectionConfig(
        name = "c",
        headers = listOf(KeyValue("Accept", "application/json"), KeyValue("X-Team", "core"), KeyValue("X-Old", "1")),
        vars = listOf(KeyValue("host", "https://c.example"), KeyValue("tenant", "acme")),
        auth = AuthSpec.Bearer("collection-token"),
        body = Body.Text("application/json", "{\"from\":\"collection\"}"),
        scripts = Scripts(pre = "// c-pre", post = "// c-post", tests = "// c-tests"),
    )
    private val outer = "users" to FolderMeta(
        headers = listOf(KeyValue("X-Team", "users"), KeyValue("X-Old", "", enabled = false)),
        vars = listOf(KeyValue("host", "https://users.example")),
        scripts = Scripts(pre = "// u-pre", tests = "// u-tests"),
    )
    private val inner = "users/admin" to FolderMeta(
        auth = AuthSpec.Basic("root", "pw"),
        body = Body.Text("application/json", "{\"from\":\"admin\"}"),
        vars = listOf(KeyValue("host", "https://admin.example"), KeyValue("hidden", "x", enabled = false)),
        scripts = Scripts(pre = "// a-pre"),
    )
    private val request = Request(name = "r", http = HttpSpec(url = "/x"))

    @Test
    fun headersTrackTheLevelThatWinsAndDropDisabledOnes() {
        val v = InheritedView.compute(config, listOf(outer, inner), request)
        assertEquals(listOf("Accept", "X-Team"), v.headers.map { it.header.key })
        assertEquals("collection", v.headers[0].origin)
        assertEquals("users", v.headers[1].origin)
        assertEquals("users", v.headers[1].header.value)
        assertTrue(v.headers.all { it.status == InheritedHeader.Status.ACTIVE })
    }

    @Test
    fun requestHeaderOverridesOrRemovesAnInheritedOne() {
        val own = HttpSpec(url = "/x", headers = listOf(KeyValue("accept", "text/plain"), KeyValue("X-Team", "", enabled = false)))
        val v = InheritedView.compute(config, listOf(outer), request.copy(http = own))
        assertEquals(InheritedHeader.Status.OVERRIDDEN, v.headers.first { it.header.key == "Accept" }.status)
        assertEquals(InheritedHeader.Status.DISABLED_BY_REQUEST, v.headers.first { it.header.key == "X-Team" }.status)
    }

    @Test
    fun overrideHelpersEditTheRequestsOwnHeaders() {
        val own = listOf(KeyValue("Accept", "x"), KeyValue("Other", "o"))
        assertEquals(listOf(KeyValue("Other", "o"), KeyValue("accept", "y")), HeaderOverrides.override(own, "accept", "y"))
        assertEquals(listOf(KeyValue("Other", "o"), KeyValue("Accept", "", enabled = false)), HeaderOverrides.disable(own, "Accept"))
        assertEquals(listOf(KeyValue("Other", "o")), HeaderOverrides.restore(own, "ACCEPT"))
    }

    @Test
    fun nearestFolderBodyWinsAndTheRequestMustOptIn() {
        val v = InheritedView.compute(config, listOf(outer, inner), request)
        assertEquals("users/admin", v.body!!.origin)
        assertFalse(v.bodyActive, "not active until the request opts in")
        val on = InheritedView.compute(config, listOf(outer, inner), request.copy(http = HttpSpec(url = "/x", inheritBody = true)))
        assertTrue(on.bodyActive)
        val ownBody = InheritedView.compute(config, listOf(outer, inner), request.copy(http = HttpSpec(url = "/x", inheritBody = true, body = Body.Text("text/plain", "mine"))))
        assertFalse(ownBody.bodyActive, "a body of its own wins")
        assertEquals("collection", InheritedView.compute(config, listOf(outer), request).body!!.origin)
        assertNull(InheritedView.compute(config.copy(body = null), listOf(outer), request).body)
        // an explicit None at a folder stops the walk: the collection default is not inherited below it
        val stop = InheritedView.compute(config, listOf("users" to FolderMeta(body = Body.None)), request).body!!
        assertEquals(Body.None, stop.body); assertEquals("users", stop.origin)
    }

    @Test
    fun queryParametersInheritWithTheSameRulesAsHeaders() {
        val c = config.copy(query = listOf(KeyValue("page", "1"), KeyValue("lang", "en"), KeyValue("debug", "1")))
        val f = "users" to FolderMeta(query = listOf(KeyValue("page", "2"), KeyValue("debug", "", enabled = false)))
        val own = request.copy(http = HttpSpec(url = "/x", query = listOf(KeyValue("lang", "de"))))
        val v = InheritedView.compute(c, listOf(f), own).query
        assertEquals(listOf("page", "lang"), v.map { it.header.key })
        assertEquals("2", v[0].header.value); assertEquals("users", v[0].origin)
        assertEquals(InheritedHeader.Status.ACTIVE, v[0].status)
        assertEquals(InheritedHeader.Status.OVERRIDDEN, v[1].status)
        assertEquals(listOf(KeyValue("Page", "z"), KeyValue("page", "q")), HeaderOverrides.override(listOf(KeyValue("Page", "z")), "page", "q", ignoreCase = false))
    }

    @Test
    fun authResolvesToTheNearestExplicitLevel() {
        assertEquals("users/admin", InheritedView.compute(config, listOf(outer, inner), request).auth.origin)
        val c = InheritedView.compute(config, listOf(outer), request).auth
        assertEquals("collection", c.origin); assertTrue(c.inherited)
        val own = InheritedView.compute(config, listOf(inner), request.copy(auth = AuthSpec.NoAuth)).auth
        assertEquals("request", own.origin); assertFalse(own.inherited)
        assertEquals("none", InheritedView.compute(CollectionConfig(name = "e"), emptyList(), request).auth.origin)
    }

    @Test
    fun scriptsAreInExecutionOrderWithTheRequestsOwnSlot() {
        val r = request.copy(scripts = Scripts(pre = "// r-pre", post = "// r-post"))
        val v = InheritedView.compute(config, listOf(outer, inner), r)
        assertEquals(listOf("collection", "users", "users/admin", "request"), v.scripts(InheritedScript.Phase.PRE).map { it.origin })
        assertEquals(listOf("request", "collection"), v.scripts(InheritedScript.Phase.POST).map { it.origin })
        assertEquals(listOf("users", "collection"), v.scripts(InheritedScript.Phase.TESTS).map { it.origin })
        assertEquals(listOf(true, false, false, false), v.scripts(InheritedScript.Phase.PRE).map { it.own }.reversed())
        assertEquals(6, v.inheritedScriptCount)
    }

    @Test
    fun variablesShowWhichDefinitionWins() {
        val r = request.copy(vars = listOf(KeyValue("tenant", "mine")))
        val v = InheritedView.compute(config, listOf(outer, inner), r).vars
        fun row(name: String, origin: String) = v.first { it.variable.key == name && it.origin == origin }
        assertEquals(InheritedVar.Status.SHADOWED, row("host", "collection").status)
        assertEquals("users/admin", row("host", "collection").shadowedBy, "names the winning definition")
        assertEquals(InheritedVar.Status.SHADOWED, row("host", "users").status)
        assertEquals("users/admin", row("host", "users").shadowedBy)
        assertEquals(InheritedVar.Status.WINS, row("host", "users/admin").status)
        assertEquals(InheritedVar.Status.SHADOWED, row("tenant", "collection").status)
        assertEquals("request", row("tenant", "collection").shadowedBy)
        assertEquals(InheritedVar.Status.DISABLED, row("hidden", "users/admin").status)
        assertTrue(v.none { it.origin == "request" }, "the request's own variables are not listed as inherited")
    }

    @Test
    fun noInheritanceMeansEmptyViews() {
        val v = InheritedView.compute(CollectionConfig(name = "e"), emptyList(), request)
        assertTrue(v.headers.isEmpty() && v.vars.isEmpty() && v.scripts.isEmpty() && v.body == null)
    }
}

class ScopeSettingsModelTest {
    private fun setup(): Triple<lh.app.vm.AppController, java.nio.file.Path, String> {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val folder = c.workspace.createFolder(root, "", "Users")
        return Triple(c, root, folder)
    }

    @Test
    fun folderSettingsSaveToFolderYamlAndKeepTheOrder() {
        val (c, root, folder) = setup()
        val ws = c.workspace
        val a = ws.createRequest(root, folder, "A").path
        val b = ws.createRequest(root, folder, "B").path
        ws.repo.reorder(root, folder, listOf(b.substringAfterLast('/'), a.substringAfterLast('/')))
        val orderBefore = ws.repo.loadFolderMeta(root, folder).order
        assertTrue(orderBefore.isNotEmpty())

        val m = ScopeSettingsModel(ws, root, folder)
        assertFalse(m.dirty)
        m.update { it.copy(headers = listOf(KeyValue("X-A", "1")), auth = AuthSpec.Bearer("t"), body = Body.Text("application/json", "{}"),
            scripts = Scripts(pre = "console.log(1)"), vars = listOf(KeyValue("k", "v", secret = true)), docs = "# Users") }
        assertTrue(m.dirty)
        assertTrue(m.save())
        assertFalse(m.dirty)

        val onDisk = ws.repo.loadFolderMeta(root, folder)
        assertEquals(orderBefore, onDisk.order)
        assertEquals("Users", onDisk.name)
        assertEquals(listOf(KeyValue("X-A", "1")), onDisk.headers)
        assertEquals(AuthSpec.Bearer("t"), onDisk.auth)
        assertEquals(Body.Text("application/json", "{}"), onDisk.body)
        assertEquals("console.log(1)", onDisk.scripts.pre)
        assertEquals(listOf(KeyValue("k", "v", secret = true)), onDisk.vars)
        assertEquals("# Users", onDisk.docs)
        assertTrue(Files.isRegularFile(root.resolve(folder).resolve("_folder.yaml")))

        // the open workspace sees the change, so inheritance uses it
        val tab = c.openRequest(root, a, preview = false)!!
        val eff = c.effective(tab)
        assertEquals(AuthSpec.Bearer("t"), eff.auth)
        assertEquals(listOf("X-A"), eff.inheritedHeaders.map { it.key })
        assertEquals(listOf(true), InheritedViews.forTab(c, tab).headers.map { it.origin == folder })
    }

    @Test
    fun collectionSettingsSaveToLighthouseYamlAndKeepOtherFields() {
        val (c, root, _) = setup()
        val ws = c.workspace
        ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(allowProcessEnv = true, loadDotEnv = true))
        ws.reload(root)
        val m = ScopeSettingsModel(ws, root)
        assertTrue(m.isCollection)
        assertEquals("Demo", m.title)
        m.update { it.copy(baseUrl = "https://api.example.com", query = listOf(KeyValue("page", "1")), headers = listOf(KeyValue("Accept", "application/json")), body = Body.Form(listOf(KeyValue("a", "b"))), docs = "About") }
        assertTrue(m.save())
        val cfg = ws.repo.load(root).config
        assertEquals("https://api.example.com", cfg.baseUrl)
        assertEquals(listOf(KeyValue("Accept", "application/json")), cfg.headers)
        assertEquals(Body.Form(listOf(KeyValue("a", "b"))), cfg.body)
        assertEquals(listOf(KeyValue("page", "1")), cfg.query)
        assertEquals("About", cfg.description)
        assertEquals("Demo", cfg.name)
        assertTrue(cfg.allowProcessEnv && cfg.loadDotEnv, "fields the editor does not touch survive")
        assertEquals(cfg, ws.collection(root)!!.loaded.config)
    }

    @Test
    fun revertDropsEditsAndBodyDistinguishesNotSetFromNone() {
        val (c, root, folder) = setup()
        val m = ScopeSettingsModel(c.workspace, root, folder)
        m.update { it.copy(headers = listOf(KeyValue("A", "1"))) }
        assertTrue(m.dirty)
        m.revert()
        assertFalse(m.dirty)
        assertEquals(ScopeSettings(), m.draft)

        m.update { it.copy(body = Body.Text("text/plain", "x")) }
        assertTrue(m.save())
        // an explicit None is kept: it stops inheritance at this folder
        m.update { it.copy(body = Body.None) }
        assertTrue(m.save())
        assertEquals(Body.None, c.workspace.repo.loadFolderMeta(root, folder).body)
        assertFalse(m.dirty)
        // "not set" removes the key again
        m.update { it.copy(body = null) }
        assertTrue(m.save())
        assertNull(c.workspace.repo.loadFolderMeta(root, folder).body)
    }

    @Test
    fun saveFailureKeepsTheDraftAndReportsTheError() {
        val (c, root, _) = setup()
        val m = ScopeSettingsModel(c.workspace, root)
        m.update { it.copy(headers = listOf(KeyValue("A", "1"))) }
        c.workspace.close(root) // the collection is closed under the editor
        assertFalse(m.save())
        assertNotNull(m.state.value.error)
        assertTrue(m.dirty)
        assertEquals(listOf(KeyValue("A", "1")), m.draft.headers)
    }

    @Test
    fun summaryNamesWhatIsDefined() {
        assertEquals("nothing defined", ScopeSettingsModel.summarize(ScopeSettings()))
        assertEquals("2 headers, 1 query param, body, auth, 1 script, 1 variable", ScopeSettingsModel.summarize(ScopeSettings(
            headers = listOf(KeyValue("a", "1"), KeyValue("b", "2")), query = listOf(KeyValue("q", "1")), body = Body.Text("text/plain", "x"), auth = AuthSpec.NoAuth,
            scripts = Scripts(pre = "x"), vars = listOf(KeyValue("v", "1")))))
    }
}
