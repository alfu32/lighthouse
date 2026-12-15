package lh.app

import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.app.vm.VarInfo
import lh.app.vm.VarOrigin
import lh.app.vm.VarSite
import lh.app.vm.VarTarget
import lh.app.vm.VarWrite
import lh.app.vm.VariableInspector
import lh.editor.VariableState
import lh.keepass.KdbxCipher
import lh.keepass.KdbxVersion
import lh.keepass.KdfSettings
import lh.keepass.KeePassDatabase
import lh.model.Environment
import lh.model.KeyValue
import lh.vars.Scope
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Headless tests of the `{{variable}}` value popover's model: origin, shadowing, masking, deferral, and writing to scopes. */
class VariableInspectorTest {
    private class Fixture(val c: AppController, val root: Path, val folder: String, val tab: RequestTabModel) {
        val inspector = VariableInspector(c, VarSite.OfRequest(tab))
    }

    private fun fixture(): Fixture {
        val c = newController(tempDir())
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Demo")
        val folder = c.workspace.createFolder(root, "", "Users")
        val ws = c.workspace
        ws.repo.saveConfig(root, ws.collection(root)!!.loaded.config.copy(vars = listOf(
            KeyValue("host", "collection-host"), KeyValue("tok", "s3cret", secret = true), KeyValue("onlyCol", "c"),
        )))
        ws.repo.saveFolderMeta(root, folder, ws.repo.loadFolderMeta(root, folder).copy(vars = listOf(KeyValue("inFolder", "f"), KeyValue("host", "folder-host"))))
        ws.reload(root)
        ws.envRepo.save(root, Environment("dev", listOf(KeyValue("host", "env-host"), KeyValue("base", "{{host}}/api"), KeyValue("envOnly", "e"))))
        ws.refreshEnvironments(root)
        ws.setActiveEnvironment(root, "dev")
        val saved = ws.createRequest(root, folder, "R", "GET", "{{host}}/x")
        val tab = c.openRequest(root, saved.path, preview = false)!!
        tab.update { it.copy(vars = listOf(KeyValue("reqVar", "r"))) }
        return Fixture(c, root, folder, tab)
    }

    @Test
    fun resolvesValueOriginAndWhatItShadows(): Unit {
        val f = fixture()
        val host = f.inspector.inspect("host")
        // folder > environment > collection: the folder wins, the environment and the collection are shadowed
        assertEquals(VarOrigin.FOLDER, host.origin)
        assertEquals("folder-host", host.value)
        assertEquals(VariableState.Resolved, host.state)
        assertEquals(listOf(VarOrigin.ENVIRONMENT, VarOrigin.COLLECTION), host.shadows.map { it.origin })
        assertEquals(listOf("env-host", "collection-host"), host.shadows.map { it.value })
        assertTrue(f.folder in host.originDetail, host.originDetail)
        assertEquals(VarOrigin.ENVIRONMENT, f.inspector.inspect("envOnly").origin)
        assertTrue("\"dev\"" in f.inspector.inspect("envOnly").originDetail)
        assertEquals(VarOrigin.COLLECTION, f.inspector.inspect("onlyCol").origin)
        assertEquals(VarOrigin.REQUEST, f.inspector.inspect("reqVar").origin)
        assertEquals(VarOrigin.FOLDER, f.inspector.inspect("inFolder").origin)
    }

    @Test
    fun valueIsExpandedAndTheExpressionKeptWhenItDiffers(): Unit {
        val f = fixture()
        val base = f.inspector.inspect("base")
        assertEquals("folder-host/api", base.value, "expanded against the final stack")
        assertEquals("{{host}}/api", base.raw)
        assertNull(f.inspector.inspect("onlyCol").raw, "no raw line when it equals the value")
    }

    @Test
    fun secretsAreMaskedUntilRevealed(): Unit {
        val f = fixture()
        val tok = f.inspector.inspect("tok")
        assertTrue(tok.secret)
        assertEquals(VariableState.Secret, tok.state)
        assertEquals(VarInfo.MASK, tok.display(reveal = false))
        assertEquals("s3cret", tok.display(reveal = true))
        assertEquals("c", f.inspector.inspect("onlyCol").display(reveal = false), "only secrets are masked")
    }

    @Test
    fun undefinedAndDynamicAndProcessEnv(): Unit {
        val f = fixture()
        val missing = f.inspector.inspect("nope.sub.var")
        assertEquals(VariableState.Unresolved, missing.state)
        assertFalse(missing.defined)
        assertNull(missing.editTarget)

        val guid = f.inspector.inspect("\$guid")
        assertEquals(VariableState.Dynamic, guid.state)
        assertEquals(VarOrigin.DYNAMIC, guid.origin)
        assertNotNull(guid.value)
        assertNull(guid.editTarget, "dynamic values are read-only")

        // process env is opt-in per collection
        val off = f.inspector.inspect("process.env.PATH")
        assertEquals(VariableState.Unresolved, off.state)
        assertTrue(off.note!!.contains("off"))
        val ws = f.c.workspace
        ws.repo.saveConfig(f.root, ws.collection(f.root)!!.loaded.config.copy(allowProcessEnv = true))
        ws.reload(f.root)
        val on = f.inspector.inspect("process.env.PATH")
        assertEquals(VariableState.External, on.state)
        assertEquals(VarOrigin.PROCESS_ENV, on.origin)
        assertTrue(on.secret, "process environment values are masked until revealed")
        assertNull(on.editTarget)
    }

    @Test
    fun keePassReferencesAreDescribedAndNeverResolvedByLooking(): Unit {
        val f = fixture()
        // no database bound
        val unbound = f.inspector.inspect("kp:APIs/Stripe")
        assertEquals(VariableState.Unresolved, unbound.state)
        assertTrue(unbound.note!!.contains("No KeePass database"))

        val dir = tempDir()
        val db = dir.resolve("s.kdbx")
        KeePassDatabase.create(db, "pw".toCharArray(), name = "T", version = KdbxVersion.V4_0, cipher = KdbxCipher.AES256, kdf = KdfSettings.AesKdf(500)).use { d ->
            val apis = d.createGroup(d.root(), "APIs")
            d.createEntry(apis, "Stripe", "billing", "sk_live_pw".toCharArray(), "", "")
            d.save()
        }
        val session = f.c.secrets.bind(f.root, db, null)
        val locked = f.inspector.inspect("kp:APIs/Stripe")
        assertTrue(locked.deferred)
        assertNull(locked.value, "never resolved while locked")
        assertEquals(VariableState.External, locked.state)
        assertTrue(locked.note!!.contains("locked"))
        assertNull(f.inspector.resolveKeePass("kp:APIs/Stripe"), "a locked database is not opened by the popover")

        session.unlock("pw".toCharArray())
        val unlocked = f.inspector.inspect("kp:APIs/Stripe")
        assertTrue(unlocked.deferred)
        assertNull(unlocked.value, "unlocked, but still only resolved when the user clicks")
        assertTrue(unlocked.note!!.contains("click to resolve"))
        assertEquals("sk_live_pw", f.inspector.resolveKeePass("kp:APIs/Stripe"))
        assertEquals(VariableState.Unresolved, f.inspector.inspect("kp:APIs/Nope").state)
        session.close()
    }

    @Test
    fun saveWritesToTheScopeThatDefinesIt(): Unit {
        val f = fixture()
        val ws = f.c.workspace
        val before = f.c.variablesVersion.value

        // environment
        assertEquals(VarWrite.Ok, f.inspector.write(f.inspector.inspect("envOnly").editTarget!!, "envOnly", "e2"))
        assertEquals("e2", ws.loadEnvironment(f.root, "dev")!!.vars.single { it.key == "envOnly" }.value)
        assertEquals("e2", f.inspector.inspect("envOnly").value)
        // collection (secret flag kept)
        assertEquals(VarWrite.Ok, f.inspector.write(f.inspector.inspect("tok").editTarget!!, "tok", "new-secret"))
        val col = ws.collection(f.root)!!.loaded.config.vars.single { it.key == "tok" }
        assertEquals("new-secret", col.value); assertTrue(col.secret)
        // folder
        assertEquals(VarWrite.Ok, f.inspector.write(f.inspector.inspect("inFolder").editTarget!!, "inFolder", "f2"))
        assertEquals("f2", ws.repo.loadFolderMeta(f.root, f.folder).vars.single { it.key == "inFolder" }.value)
        // request (the draft, like the request's variable table)
        assertEquals(VarWrite.Ok, f.inspector.write(f.inspector.inspect("reqVar").editTarget!!, "reqVar", "r2"))
        assertEquals("r2", f.tab.draft.vars.single { it.key == "reqVar" }.value)
        assertTrue(f.c.variablesVersion.value >= before + 4, "every save tells the open editors")
    }

    @Test
    fun savingToAnotherScopeDefinesAnOverrideThatShadows(): Unit {
        val f = fixture()
        val info = f.inspector.inspect("onlyCol")
        val request = f.inspector.targets().first { it.origin == VarOrigin.REQUEST }
        assertEquals(VarWrite.Ok, f.inspector.write(request, "onlyCol", "override"))
        val after = f.inspector.inspect("onlyCol")
        assertEquals(VarOrigin.REQUEST, after.origin)
        assertEquals("override", after.value)
        assertEquals(listOf(VarOrigin.COLLECTION), after.shadows.map { it.origin })
        assertEquals("c", f.c.workspace.collection(f.root)!!.loaded.config.vars.single { it.key == "onlyCol" }.value, "the original stays")
        assertEquals(VarOrigin.COLLECTION, info.origin)
    }

    @Test
    fun addToDefinesAnUndefinedVariableInTheChosenScope(): Unit {
        val f = fixture()
        val missing = f.inspector.inspect("brand.new")
        assertFalse(missing.defined)
        val target = f.inspector.defaultAddTarget()
        assertEquals(VarOrigin.ENVIRONMENT, target.origin, "the active environment is the default")
        assertEquals("\"dev\"", "\"" + target.envName + "\"")
        assertEquals(VarWrite.Ok, f.inspector.write(target, "brand.new", "hello", secret = false))
        val now = f.inspector.inspect("brand.new")
        assertEquals(VariableState.Resolved, now.state)
        assertEquals(VarOrigin.ENVIRONMENT, now.origin)
        assertEquals("hello", now.value)

        // session scopes never touch a file
        assertEquals(VarWrite.Ok, f.inspector.write(VarTarget(VarOrigin.GLOBAL, "global"), "g1", "gv"))
        assertEquals("gv", f.c.sessionVars.globals()["g1"])
        assertEquals(VarOrigin.GLOBAL, f.inspector.inspect("g1").origin)
        assertEquals(VarWrite.Ok, f.inspector.write(VarTarget(VarOrigin.RUNTIME, "runtime"), "r1", "rv"))
        assertEquals(VarOrigin.RUNTIME, f.inspector.inspect("r1").origin)
        // a secret added to the collection keeps its flag
        val col = f.inspector.targets().first { it.origin == VarOrigin.COLLECTION }
        assertEquals(VarWrite.Ok, f.inspector.write(col, "sec1", "x", secret = true))
        assertTrue(f.inspector.inspect("sec1").secret)
    }

    @Test
    fun readOnlySourcesAreNotWritable(): Unit {
        val f = fixture()
        assertIs<VarWrite.Failed>(f.inspector.write(VarTarget(VarOrigin.DYNAMIC, "dynamic"), "\$guid", "x"))
        assertIs<VarWrite.Failed>(f.inspector.write(VarTarget(VarOrigin.PROCESS_ENV, "env"), "process.env.X", "x"))
        assertIs<VarWrite.Failed>(f.inspector.write(f.inspector.targets().first(), "", "x"), "a name is required")
    }

    @Test
    fun settingsTabWithUnsavedEditsKeepsThemAndReceivesTheChange(): Unit {
        val f = fixture()
        val tab = f.c.scopeTabs.open(f.root, "", reveal = false)
        tab.update { it.copy(baseUrl = "http://unsaved") }
        assertTrue(tab.dirty)
        val col = f.inspector.targets().first { it.origin == VarOrigin.COLLECTION }
        assertEquals(VarWrite.Ok, f.inspector.write(col, "viaTab", "v"))
        assertTrue(tab.dirty, "unsaved edits are kept, not saved behind the user's back")
        assertEquals("v", tab.draft.vars.single { it.key == "viaTab" }.value)
        assertNull(f.c.workspace.collection(f.root)!!.loaded.config.vars.firstOrNull { it.key == "viaTab" }, "not on disk until the tab is saved")
    }

    @Test
    fun scriptChangedEnvironmentValueIsReplacedBySaving(): Unit {
        val f = fixture()
        f.c.sessionVars.record(f.root.toString(), "dev", lh.runner.ScriptCall(lh.runner.ScriptPhase.POST_RESPONSE, "x", "x.req.yaml", lh.runner.ScriptRequestView("GET", "", emptyList(), null), null, emptyMap(), emptyList(), 1, 1), lh.runner.ScriptOutcome(updates = listOf(lh.runner.VarUpdate(Scope.ENVIRONMENT, "envOnly", "scripted"))))
        assertEquals("scripted", f.inspector.inspect("envOnly").value)
        assertTrue("script" in f.inspector.inspect("envOnly").originDetail)
        f.inspector.write(f.inspector.inspect("envOnly").editTarget!!, "envOnly", "from-popover")
        assertEquals("from-popover", f.inspector.inspect("envOnly").value, "the saved value is no longer hidden by the script's session value")
    }

    @Test
    fun scopeSiteSeesTheScopeAndCompletionListsVariablesWithScope(): Unit {
        val f = fixture()
        val scope = VariableInspector(f.c, VarSite.OfScope(f.root, null))
        assertEquals(VarOrigin.ENVIRONMENT, scope.inspect("host").origin, "a collection setting does not see folder variables")
        assertEquals("env-host", scope.inspect("host").value)
        assertFalse(scope.inspect("reqVar").defined, "nor request variables")
        val completions = f.inspector.completions("ho")
        assertEquals("host", completions.first().label)
        assertTrue("folder" in completions.first().detail, completions.first().detail)
        assertTrue(f.inspector.completions("tok").first().detail.contains(VarInfo.MASK), "secret previews are masked")
        assertTrue(f.inspector.completions("\$gu").any { it.label == "\$guid" })
    }
}
