package lh.app

import kotlinx.coroutines.runBlocking
import lh.app.vm.AppController
import lh.app.vm.HistoryStore
import lh.app.vm.RequestTabModel
import lh.app.vm.SettingsStore
import lh.app.vm.VarOrigin
import lh.app.vm.VariablesManager
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import lh.vars.PassphraseKeyProvider
import lh.vars.Scope
import lh.vars.SecretCipher
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Variables tab's model: scopes in precedence order, winners and shadows, globals file, runtime values, moving values between scopes. */
class VariablesManagerTest {
    private fun controller(home: Path, cipher: SecretCipher? = null): AppController = AppController(
        settingsStore = SettingsStore(home.resolve("settings.yaml")), history = HistoryStore(home.resolve("history.json")), engine = FakeEngine(),
        cipher = cipher, recentsFile = home.resolve("recent.json"), oauthStore = lh.auth.InMemoryTokenStore(),
    )

    private class Fx(val c: AppController, val root: Path, val tab: RequestTabModel)

    private fun fixture(home: Path = tempDir(), cipher: SecretCipher? = null): Fx {
        val c = controller(home, cipher)
        val root = tempDir("col-")
        val ws = c.workspace
        ws.createCollection(root, "Demo")
        ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(vars = listOf(KeyValue("host", "https://c.example"), KeyValue("tenant", "acme"))))
        val api = ws.createFolder(root, "", "api")
        val v2 = ws.createFolder(root, api, "v2")
        ws.repo.saveFolderMeta(root, api, ws.repo.loadFolderMeta(root, api).copy(vars = listOf(KeyValue("x", "from-api"), KeyValue("host", "https://api.example"))))
        ws.repo.saveFolderMeta(root, v2, ws.repo.loadFolderMeta(root, v2).copy(vars = listOf(KeyValue("x", "from-v2"))))
        ws.reload(root)
        ws.envRepo.save(root, Environment("dev", listOf(KeyValue("host", "http://dev.example"), KeyValue("url", "{{host}}/{{tenant}}"))))
        ws.refreshEnvironments(root); ws.setActiveEnvironment(root, "dev")
        val item = ws.createRequest(root, v2, "Orders", "GET", "{{url}}/orders/{{missing}}")
        ws.saveRequest(root, item.path, item.request.copy(vars = listOf(KeyValue("x", "from-request"))))
        c.globals.replaceAll(listOf(KeyValue("host", "http://global.example"), KeyValue("g1", "one")))
        c.sessionVars.put(Scope.RUNTIME, "tok", "abc")
        val tab = c.openRequest(root, item.path, preview = false)!!
        return Fx(c, root, tab)
    }

    @Test
    fun scopesAreListedHighestFirstWithCounts() {
        val f = fixture()
        val m = VariablesManager(f.c)
        val entries = m.scopes()
        assertEquals(listOf("iteration", "runtime", "request", "folder:api/v2", "folder:api", "environment:dev", "collection", "global"), entries.map { it.id })
        assertEquals(listOf(0, 1, 1, 1, 2, 2, 2, 2), entries.map { it.count })
        // the order is exactly Scope.entries reversed (folders sit where FOLDER does)
        assertEquals(Scope.entries.asReversed(), entries.map { it.scope }.distinct())
        assertFalse(entries.first().editable)
    }

    @Test
    fun resolvedViewReportsWinnerShadowsChainsAndUnresolved() {
        val f = fixture()
        val m = VariablesManager(f.c)
        val rows = m.resolved().associateBy { it.name }
        // x: request beats inner folder beats outer folder
        val x = rows.getValue("x").info
        assertEquals(VarOrigin.REQUEST, x.origin)
        assertEquals("from-request", x.value)
        assertEquals(listOf("from-v2"), x.shadows.filter { it.origin == VarOrigin.FOLDER }.map { it.value }.take(1))
        // host: folder beats environment beats collection beats global; all lower ones are shadows
        val host = rows.getValue("host")
        assertEquals(VarOrigin.FOLDER, host.info.origin)
        assertEquals("https://api.example", host.info.value)
        assertEquals(listOf(VarOrigin.ENVIRONMENT, VarOrigin.COLLECTION, VarOrigin.GLOBAL), host.info.shadows.map { it.origin })
        assertEquals("folder:api", host.entryId)
        // {{a}} -> {{b}} chain: url = {{host}}/{{tenant}} expands
        assertEquals("https://api.example/acme", rows.getValue("url").info.value)
        assertEquals("{{host}}/{{tenant}}", rows.getValue("url").info.raw)
        assertEquals("runtime", rows.getValue("tok").entryId)
        // the request uses {{missing}}, nothing defines it
        assertEquals(setOf("missing"), m.unresolvedUsed())
        assertTrue("missing" !in rows)
        // filter
        assertEquals(listOf("tenant"), m.resolved("ten").map { it.name })
    }

    @Test
    fun cyclesAreReportedNotLooped() {
        val f = fixture()
        val m = VariablesManager(f.c)
        m.setRows(m.entry("collection")!!, listOf(KeyValue("a", "{{b}}"), KeyValue("b", "{{a}}"), KeyValue("c", "{{nope}}")))
        val rows = m.resolved().associateBy { it.name }
        assertNotNull(rows.getValue("a").info.problem)
        assertTrue("cycle" in rows.getValue("a").info.problem!!)
        assertTrue("not defined" in rows.getValue("c").info.problem!!)
    }

    @Test
    fun contextCanBeAFolderWhichHidesTheRequestScope() {
        val f = fixture()
        val m = VariablesManager(f.c)
        m.select(m.contexts().first { it.folderPath == "api" })
        assertEquals(listOf("iteration", "runtime", "folder:api", "environment:dev", "collection", "global"), m.scopes().map { it.id })
        assertEquals("from-api", m.resolved().first { it.name == "x" }.info.value)
    }

    @Test
    fun globalsSurviveARestartAndSecretsStayOutOfTheYaml() {
        val home = tempDir()
        val cipher = SecretCipher(PassphraseKeyProvider("pw".toCharArray()), iterations = 1_000)
        val a = controller(home, cipher)
        assertNull(a.globals.replaceAll(listOf(KeyValue("k", "v"), KeyValue("pw", "hunter2", secret = true))))
        val file = home.resolve("globals.yaml")
        assertTrue(Files.isRegularFile(file))
        assertFalse("hunter2" in Files.readString(file))
        a.close()
        val b = controller(home, cipher)
        assertEquals(mapOf("k" to "v", "pw" to "hunter2"), b.sessionVars.globals())
        assertEquals(setOf("pw"), b.sessionVars.secretGlobalNames())
    }

    @Test
    fun aSecretGlobalWithoutAKeyIsRefusedNotWrittenInPlainText() {
        val home = tempDir()
        val c = controller(home, null)
        val err = c.globals.replaceAll(listOf(KeyValue("pw", "hunter2", secret = true)))
        assertNotNull(err)
        assertTrue(c.globals.warning.value!!.contains("could not be saved"))
        val file = home.resolve("globals.yaml")
        assertFalse(Files.exists(file) && "hunter2" in Files.readString(file))
        assertEquals("hunter2", c.sessionVars.globals()["pw"])   // kept in memory
    }

    @Test
    fun aCorruptedGlobalsFileWarnsAndIsLeftAloneUntilTheUserEdits() {
        val home = tempDir()
        val file = home.resolve("globals.yaml")
        Files.writeString(file, "vars: [broken\n  : :")
        val c = controller(home)
        assertTrue(c.globals.warning.value!!.contains("left untouched"))
        assertTrue(c.sessionVars.globals().isEmpty())
        // a script's global is held in memory; the file is not touched
        c.globals.scriptSet("s", "1", persist = true)
        assertEquals("vars: [broken\n  : :", Files.readString(file))
        assertEquals("1", c.sessionVars.globals()["s"])
        // the user edits: now it is written
        assertNull(c.globals.replaceAll(listOf(KeyValue("fixed", "yes"))))
        assertNull(c.globals.warning.value)
        assertTrue("fixed" in Files.readString(file))
    }

    private fun sendScript(f: Fx, script: String) {
        f.c.trust(f.root)
        f.tab.update { it.copy(http = HttpSpec("GET", "http://x/a"), scripts = Scripts(pre = script)) }
        runBlocking { f.c.send(f.tab).join() }
    }

    @Test
    fun scriptGlobalsSetPersistsWhenTheSettingIsOn() {
        val f = fixture()
        assertTrue(f.c.settings.value.scriptsChangeGlobals)
        sendScript(f, "lh.globals.set('fromScript', 'yes')")
        assertEquals("yes", f.c.sessionVars.globals()["fromScript"])
        assertTrue("fromScript" in Files.readString(f.c.settingsStore.file.resolveSibling("globals.yaml")))
        assertTrue(f.c.globals.overlaid().isEmpty())
    }

    @Test
    fun scriptGlobalsStayInMemoryWhenTheSettingIsOff() {
        val f = fixture()
        f.c.updateSettings { it.copy(scriptsChangeGlobals = false) }
        sendScript(f, "lh.globals.set('fromScript', 'yes'); lh.globals.set('g1', 'changed')")
        assertEquals("yes", f.c.sessionVars.globals()["fromScript"])
        assertEquals("changed", f.c.sessionVars.globals()["g1"])
        val text = Files.readString(f.c.settingsStore.file.resolveSibling("globals.yaml"))
        assertFalse("fromScript" in text)
        assertTrue("one" in text)
        assertEquals(setOf("fromScript", "g1"), f.c.globals.overlaid())
        // a restart sees the saved values only
        val again = controller(f.c.settingsStore.file.parent)
        assertEquals("one", again.sessionVars.globals()["g1"])
        assertNull(again.sessionVars.globals()["fromScript"])
    }

    @Test
    fun runtimeValuesShowTheirOriginAndAreGoneAfterARestart() {
        val f = fixture()
        sendScript(f, "lh.variables.set('token', 'abc123')")
        val m = VariablesManager(f.c)
        val e = m.runtimeEntries().getValue("token")
        assertTrue("pre-request script of Orders" in e.origin, e.origin)
        assertTrue(e.at > 0)
        assertTrue("abc123" == f.c.sessionVars.runtime()["token"])
        m.removeRuntime("token")
        assertNull(f.c.sessionVars.runtime()["token"])
        m.clearRuntime()
        assertTrue(m.runtimeEntries().isEmpty())
        f.c.sessionVars.put(Scope.RUNTIME, "again", "1")
        val restarted = controller(f.c.settingsStore.file.parent)
        assertTrue(restarted.sessionVars.runtime().isEmpty())
    }

    @Test
    fun promotingARuntimeValueWritesTheEnvironmentFileAndLeavesRuntime() {
        val f = fixture()
        val m = VariablesManager(f.c)
        val target = m.targets().first { it.origin == VarOrigin.ENVIRONMENT }
        assertNull(m.promote("tok", target))
        assertNull(f.c.sessionVars.runtime()["tok"])
        val env = f.c.workspace.loadEnvironment(f.root, "dev")!!
        assertEquals("abc", env.vars.first { it.key == "tok" }.value)
        assertEquals(VarOrigin.ENVIRONMENT, VariablesManager(f.c).resolved().first { it.name == "tok" }.info.origin)
    }

    @Test
    fun copyAndMoveBetweenScopes() {
        val f = fixture()
        val m = VariablesManager(f.c)
        val from = m.entry("collection")!!
        assertNull(m.copyTo("tenant", from, m.targets().first { it.origin == VarOrigin.GLOBAL }, move = false))
        assertEquals("acme", f.c.sessionVars.globals()["tenant"])
        assertTrue(m.rows(m.entry("collection")!!).any { it.key == "tenant" })
        assertNull(m.copyTo("tenant", m.entry("collection")!!, m.targets().first { it.origin == VarOrigin.ENVIRONMENT }, move = true))
        assertFalse(m.rows(m.entry("collection")!!).any { it.key == "tenant" })
        assertTrue(m.rows(m.entry("environment:dev")!!).any { it.key == "tenant" && it.value == "acme" })
    }

    @Test
    fun editingACollectionVariableGoesIntoTheOpenSettingsDraftAndWaitsForItsSave() {
        val f = fixture()
        val settings = f.c.scopeTabs.open(f.root, "", reveal = false)
        settings.update { it.copy(baseUrl = "https://unsaved.example") }    // unsaved edit in the tab
        val m = VariablesManager(f.c)
        assertNull(m.setRows(m.entry("collection")!!, m.rows(m.entry("collection")!!) + KeyValue("added", "1")))
        assertTrue(settings.draft.vars.any { it.key == "added" })
        assertTrue(settings.dirty)
        assertFalse(f.c.workspace.collection(f.root)!!.loaded.config.vars.any { it.key == "added" }, "not saved to the file until the tab's Save")
        assertTrue(settings.save())
        assertTrue(f.c.workspace.collection(f.root)!!.loaded.config.vars.any { it.key == "added" })
    }

    @Test
    fun editingWithACleanSettingsTabOrNoTabSavesAtOnceAndRequestEditsGoToTheRequestDraft() {
        val f = fixture()
        val m = VariablesManager(f.c)
        assertNull(m.setRows(m.entry("folder:api")!!, listOf(KeyValue("only", "1"))))
        assertEquals(listOf("only"), f.c.workspace.repo.loadFolderMeta(f.root, "api").vars.map { it.key })
        assertNull(m.setRows(m.entry("request")!!, listOf(KeyValue("r", "2"))))
        assertEquals(listOf("r"), f.tab.draft.vars.map { it.key })
        assertTrue(f.tab.state.value.dirty)
    }

    @Test
    fun importAndExportGlobalsUseTheEnvironmentShape() {
        val f = fixture()
        val m = VariablesManager(f.c)
        val out = tempDir().resolve("export.yaml")
        assertNull(m.exportGlobals(out))
        assertTrue("g1" in Files.readString(out))
        Files.writeString(out, "name: globals\nvars:\n  - key: imported\n    value: yes\n")
        assertNull(m.importGlobals(out))
        assertEquals(mapOf("imported" to "yes"), f.c.sessionVars.globals())
        Files.writeString(out, "not: [yaml")
        assertNotNull(m.importGlobals(out))
        assertEquals(mapOf("imported" to "yes"), f.c.sessionVars.globals())
    }

    @Test
    fun theWordingNoLongerSaysThisSession() {
        val f = fixture()
        val targets = VariablesManager(f.c).targets().map { it.label }
        assertTrue(targets.none { "this session" in it }, targets.toString())
        assertTrue("global (saved, all collections)" in targets)
        assertTrue("runtime (until the app closes)" in targets)
    }
}
