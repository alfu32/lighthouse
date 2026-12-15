package lh.app

import lh.app.vm.AppController
import lh.app.vm.InheritedViews
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Owner report: variables declared in the ACTIVE ENVIRONMENT must reach collection- and folder-level values (headers, vars, body,
 * auth, query, baseUrl); a request inside the folder must not be told they are missing.
 */
class EnvReachesScopesTest {
    private class Fixture(val c: AppController, val root: Path, val folder: String)

    private fun fixture(activeEnv: Boolean = true): Fixture {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val folder = c.workspace.createFolder(root, "", "Users")
        val ws = c.workspace
        ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(
            baseUrl = "{{host}}/api",
            headers = listOf(KeyValue("X-Env", "{{envOnly}}")),
            vars = listOf(KeyValue("fromCollection", "{{envOnly}}-c")),
            query = listOf(KeyValue("tenant", "{{envOnly}}")),
        ))
        ws.repo.saveFolderMeta(root, folder, ws.repo.loadFolderMeta(root, folder).copy(
            headers = listOf(KeyValue("X-Folder", "{{fromCollection}}")),
            vars = listOf(KeyValue("fromFolder", "{{envOnly}}-f")),
            auth = AuthSpec.Bearer("{{envOnly}}"),
            body = Body.Text("application/json", """{"t":"{{envOnly}}"}"""),
        ))
        ws.reload(root)
        ws.envRepo.save(root, Environment("dev", listOf(KeyValue("envOnly", "E"), KeyValue("host", "http://h"))))
        ws.refreshEnvironments(root)
        if (activeEnv) ws.setActiveEnvironment(root, "dev")
        return Fixture(c, root, folder)
    }

    private fun Fixture.tab() = run {
        val saved = c.workspace.createRequest(root, folder, "R", "POST", "/users")
        c.workspace.saveRequest(root, saved.path, saved.request.copy(http = saved.request.http!!.copy(inheritBody = true)))
        c.openRequest(root, saved.path, preview = false)!!
    }

    @Test
    fun requestInsideFolderSeesEnvironmentVariablesThroughCollectionAndFolderValues() {
        val f = fixture()
        val tab = f.tab()
        val p = f.c.prepare(tab)
        assertEquals(emptySet(), p.unresolved, "nothing is missing: every name is defined in the active environment")
        val http = p.resolved.request.http!!
        assertEquals("http://h/api/users", http.url)
        assertEquals("E", http.headers.single { it.key == "X-Env" }.value)
        assertEquals("E-c", http.headers.single { it.key == "X-Folder" }.value)
        assertEquals("Bearer E", http.headers.single { it.key == "Authorization" }.value)
        assertEquals(Body.Text("application/json", """{"t":"E"}"""), http.body, "the inherited default body is interpolated too")
        assertEquals("E", http.query.single { it.key == "tenant" }.value)
    }

    @Test
    fun inheritedViewsAndTheUiContextTreatEnvironmentVariablesAsResolved() {
        val f = fixture()
        val tab = f.tab()
        val ctx = f.c.variableContext(tab)
        for (n in listOf("envOnly", "host", "fromCollection", "fromFolder")) assertTrue(ctx.lookup(n) != null, "$n resolves in the UI context")
        val view = InheritedViews.forTab(f.c, tab)
        assertTrue(view.vars.isNotEmpty())
    }

    @Test
    fun settingsEditorsKnowTheActiveEnvironment() {
        val f = fixture()
        val ctx = f.c.scopeVariableContext(f.root, f.folder)
        for (n in listOf("envOnly", "host", "fromCollection")) assertTrue(ctx.lookup(n) != null, "$n resolves in the folder settings context")
        assertEquals("dev", f.c.activeEnvironmentName(f.root))
        val colCtx = f.c.scopeVariableContext(f.root, null)
        assertTrue(colCtx.lookup("envOnly") != null && colCtx.lookup("host") != null)
        assertTrue(colCtx.lookup("fromFolder") == null, "folder variables are not visible from the collection level")
    }

    @Test
    fun withoutAnActiveEnvironmentTheNamesAreReallyMissing() {
        val f = fixture(activeEnv = false)
        val p = f.c.prepare(f.tab())
        assertTrue("envOnly" in p.unresolved)
    }

    // ---- the mismatches between "what the editor says" and "what a send resolves" (found against the previous code) --------------

    private fun script(c: AppController, root: Path, vararg updates: lh.runner.VarUpdate) = c.sessionVars.record(
        root.toString(), c.activeEnvironmentName(root),
        lh.runner.ScriptCall(lh.runner.ScriptPhase.POST_RESPONSE, "x", "x.req.yaml", lh.runner.ScriptRequestView("GET", "", emptyList(), null), null, emptyMap(), emptyList(), 1, 1),
        lh.runner.ScriptOutcome(updates = updates.toList()),
    )

    @Test
    fun dotEnvVariablesOfTheCollectionAreNotReportedMissing() {
        val f = fixture()
        val ws = f.c.workspace
        java.nio.file.Files.writeString(f.root.resolve(".env"), "DOTV=fromdotenv\n")
        ws.repo.saveConfig(f.root, ws.collection(f.root)!!.loaded.config.copy(loadDotEnv = true, headers = listOf(KeyValue("X-Dot", "{{DOTV}}"))))
        ws.reload(f.root)
        val p = f.c.prepare(f.tab())
        assertEquals(emptySet(), p.unresolved, ".env opted in: the runner resolves DOTV, so the notice must too")
        assertEquals("fromdotenv", p.resolved.request.http!!.headers.single { it.key == "X-Dot" }.value)
    }

    @Test
    fun runtimeAndGlobalVariablesSetByScriptsAreKnownToThePreviewAndTheEditors() {
        val f = fixture()
        val ws = f.c.workspace
        ws.repo.saveConfig(f.root, ws.collection(f.root)!!.loaded.config.copy(headers = listOf(KeyValue("X-Run", "{{rt}}"), KeyValue("X-Glob", "{{gl}}"))))
        ws.reload(f.root)
        val tab = f.tab()
        assertTrue(setOf("rt", "gl").all { it in f.c.prepare(tab).unresolved }, "before any script ran they really are missing")
        script(f.c, f.root, lh.runner.VarUpdate(lh.vars.Scope.RUNTIME, "rt", "R"), lh.runner.VarUpdate(lh.vars.Scope.GLOBAL, "gl", "G"))
        val p = f.c.prepare(tab)
        assertEquals(emptySet(), p.unresolved)
        val h = p.resolved.request.http!!.headers
        assertEquals("R", h.single { it.key == "X-Run" }.value)
        assertEquals("G", h.single { it.key == "X-Glob" }.value)
        assertTrue(f.c.frozenVariables(tab).lookup("rt") != null && f.c.frozenScopeVariables(f.root, f.folder).lookup("gl") != null)
    }

    @Test
    fun aCollectionVariableChangedByAScriptIsSeenByThePreview() {
        val f = fixture()
        script(f.c, f.root, lh.runner.VarUpdate(lh.vars.Scope.COLLECTION, "fromCollection", "changed"))
        val h = f.c.prepare(f.tab()).resolved.request.http!!.headers
        assertEquals("changed", h.single { it.key == "X-Folder" }.value, "X-Folder = {{fromCollection}} sees the script's change, as a send does")
    }

    @Test
    fun anEnvironmentVariableChangedByAScriptWinsOverTheFileInThePreviewToo() {
        val f = fixture()
        script(f.c, f.root, lh.runner.VarUpdate(lh.vars.Scope.ENVIRONMENT, "envOnly", "S"))
        assertEquals("S", f.c.prepare(f.tab()).resolved.request.http!!.headers.single { it.key == "X-Env" }.value)
    }

    @Test
    fun theFrozenViewFlagsABrokenDefinitionAtTheDefinitionSite() {
        val f = fixture()
        val ws = f.c.workspace
        ws.repo.saveFolderMeta(f.root, f.folder, ws.repo.loadFolderMeta(f.root, f.folder).copy(vars = listOf(KeyValue("bad", "{{nowhere}}"), KeyValue("good", "{{envOnly}}"))))
        ws.reload(f.root)
        val frozen = f.c.frozenVariables(f.tab())
        assertEquals(setOf("nowhere"), frozen["bad"]!!.unresolved)
        assertTrue(frozen["good"]!!.ok)
        assertEquals("E", frozen["good"]!!.value)
    }
}
