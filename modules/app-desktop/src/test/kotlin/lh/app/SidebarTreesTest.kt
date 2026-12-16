package lh.app

import lh.app.vm.LibraryScope
import lh.app.vm.RequireSupport
import lh.app.vm.SKind
import lh.app.vm.SNode
import lh.app.vm.ScriptFileModel
import lh.app.vm.ScriptLibraryOps
import lh.app.vm.SidebarTrees
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The three sidebar tree models: Global first, one node per open collection, closing a collection removes its nodes. */
class SidebarTreesTest {
    private class Fx(val home: Path, val c: lh.app.vm.AppController, val a: Path, val b: Path)

    private fun write(p: Path, text: String) { Files.createDirectories(p.parent); Files.writeString(p, text) }

    private fun fx(): Fx {
        val home = tempDir(); val c = newController(home)
        val a = tempDir("col-a-"); val b = tempDir("col-b-")
        c.workspace.createCollection(a, "Alpha"); c.workspace.createCollection(b, "Beta")
        val ra = c.workspace.collection(a)!!.root; val rb = c.workspace.collection(b)!!.root
        return Fx(home, c, ra, rb)
    }

    private fun nodes(l: List<SNode>) = l.flatMap { it.walk().toList() }

    @Test fun variablesTreeHasGlobalThenEveryCollectionWithEnvironmentsAndDefiningFolders() {
        val f = fx(); val ws = f.c.workspace
        ws.envRepo.save(f.a, Environment("dev", listOf(KeyValue("k", "v")))); ws.envRepo.save(f.a, Environment("prod")); ws.refreshEnvironments(f.a)
        ws.setActiveEnvironment(f.a, "prod")
        val fa = ws.createFolder(f.a, "", "Orders"); ws.createFolder(f.a, "", "Plain")
        ws.repo.saveFolderMeta(f.a, fa, ws.repo.loadFolderMeta(f.a, fa).copy(vars = listOf(KeyValue("x", "1"))))
        ws.reload(f.a)
        val tree = SidebarTrees.variables(f.c)
        assertEquals(listOf("Global", "Alpha", "Beta"), tree.map { it.label })
        assertEquals(SKind.GLOBAL, tree[0].kind)
        val alpha = tree[1]
        assertEquals(listOf("Collection variables", "Environments", "Orders"), alpha.children.map { it.label }, "Plain defines nothing and is hidden")
        val envs = alpha.children[1].children
        assertEquals(listOf("dev", "prod"), envs.map { it.label })
        assertEquals(listOf(false, true), envs.map { it.bold }); assertEquals("●", envs[1].marker); assertNull(envs[0].marker)
        assertEquals(SKind.FOLDER_VARS, alpha.children[2].kind)
        val all = SidebarTrees.variables(f.c, showAllFolders = true)[1].children.map { it.label }
        assertContains(all, "Plain")
        assertEquals(listOf("Global", "Alpha", "Beta"), tree.map { it.label })
    }

    @Test fun closingACollectionRemovesItsNodesFromEveryTree() {
        val f = fx()
        write(f.a.resolve("_scripts/lib.js"), "module.exports = 1;")
        f.c.history.record(Request(name = "h", http = HttpSpec("GET", "http://127.0.0.1/")), 200, 3, f.a.toString())
        assertEquals(listOf("Global", "Alpha", "Beta"), SidebarTrees.scripts(f.c).map { it.label })
        assertEquals(listOf("Global", "Alpha", "Beta"), SidebarTrees.history(f.c).map { it.label })
        f.c.closeTabsFor(f.a); f.c.workspace.close(f.a)
        for (t in listOf(SidebarTrees.variables(f.c), SidebarTrees.scripts(f.c), SidebarTrees.history(f.c))) assertEquals(listOf("Global", "Beta"), t.map { it.label })
        assertTrue(f.c.history.entries.value.isEmpty(), "its history left memory")
        f.c.workspace.open(f.a)
        assertEquals(1, SidebarTrees.history(f.c)[2].walk().count { it.kind == SKind.ENTRY }, "and came back with the collection")
    }

    @Test fun scriptsTreeListsLibrariesNestedDirsScriptsAndShadowing() {
        val f = fx(); val ws = f.c.workspace
        write(f.c.globalScriptsDir.resolve("who.js"), "module.exports = 'g';"); write(f.c.globalScriptsDir.resolve("util/strings.js"), "")
        write(f.a.resolve("_scripts/who.js"), "module.exports = 'c';"); write(f.a.resolve("_scripts/lodash.js"), "")
        val folder = ws.createFolder(f.a, "", "api")
        write(f.a.resolve("$folder/_scripts/who.js"), "")
        ws.repo.saveConfig(f.a, ws.collection(f.a)!!.loaded.config.copy(scripts = Scripts(pre = "console.log(1)\nconsole.log(2)")))
        ws.createRequest(f.a, folder, "Call")
        val rp = ws.collection(f.a)!!.loaded.requests().single().path
        ws.saveRequest(f.a, rp, ws.collection(f.a)!!.loaded.requests().single().request.copy(scripts = Scripts(tests = "t()")))
        ws.reload(f.a)

        val tree = SidebarTrees.scripts(f.c)
        val global = tree[0]
        assertEquals(listOf("util", "who.js"), global.children.map { it.label }, "directories first, nested dirs shown")
        assertEquals(listOf("strings.js"), global.children[0].children.map { it.label })
        val alpha = tree[1]
        assertEquals(listOf("Libraries", "Collection scripts", "api"), alpha.children.map { it.label })
        val libs = alpha.children[0].children
        assertEquals("hidden by bundled module", libs.first { it.label == "lodash.js" }.detail); assertTrue(libs.first { it.label == "lodash.js" }.dim)
        assertEquals("shadows global library", libs.first { it.label == "who.js" }.detail)
        val phases = alpha.children[1].children
        assertEquals(listOf("Pre-request", "Post-response", "Tests"), phases.map { it.label })
        assertEquals(listOf("2 lines", "add…", "add…"), phases.map { it.detail }); assertEquals(listOf(false, true, true), phases.map { it.dim })
        val api = alpha.children[2]
        assertEquals("shadows collection, global library", api.children[0].children.single().detail)
        assertTrue(nodes(tree).none { it.kind == SKind.REQUEST }, "request scripts are off by default")
        val withReq = nodes(SidebarTrees.scripts(f.c, showRequestScripts = true)).single { it.kind == SKind.REQUEST }
        assertEquals(listOf("Tests"), withReq.children.map { it.label })
    }

    @Test fun libraryOperationsValidateNamesAndStayInsideTheLibrariesFolder() {
        val f = fx(); val ops = ScriptLibraryOps(f.c)
        val file = ops.create(LibraryScope(f.a), "lib/auth")
        assertEquals(f.a.resolve("_scripts/lib/auth.js"), file); assertTrue(Files.readString(file).contains("module.exports"))
        for (bad in listOf("../x", "a/../../b", "", "a b/..", "sp\\ace")) assertFailsWith<IllegalArgumentException>(bad) { ops.create(LibraryScope(f.a), bad) }
        assertFailsWith<IllegalArgumentException> { ops.create(LibraryScope(f.a), "lib/auth") }
        val copy = ops.duplicate(file); assertEquals("auth-copy.js", copy.fileName.toString())
        val renamed = ops.rename(copy, "token"); assertEquals("token.js", renamed.fileName.toString())
        ops.delete(renamed); assertTrue(!Files.exists(renamed))
        val g = ops.create(LibraryScope(null), "shared"); assertEquals(f.c.globalScriptsDir.resolve("shared.js"), g)
        val folder = f.c.workspace.createFolder(f.a, "", "api")
        assertEquals(f.a.resolve("$folder/_scripts/x.js"), ops.create(LibraryScope(f.a, folder), "x"))
        // a folder named "scripts" with requests still loads as a folder (the libraries use _scripts)
        f.c.workspace.createFolder(f.a, "", "scripts"); f.c.workspace.createRequest(f.a, "scripts", "R")
        assertTrue(f.c.workspace.collection(f.a)!!.loaded.requests().any { it.path.startsWith("scripts/") })
        assertTrue(f.c.workspace.collection(f.a)!!.loaded.items.none { it.path.endsWith("_scripts") }, "_scripts is not a request folder")
    }

    @Test fun findUsagesListsScriptsAndLibrariesThatRequireAFile() {
        val f = fx(); val ws = f.c.workspace; val ops = ScriptLibraryOps(f.c)
        write(f.a.resolve("_scripts/lib/auth.js"), "exports.t = 1;")
        write(f.a.resolve("_scripts/other.js"), "const a = require('lib/auth');")
        val folder = ws.createFolder(f.a, "", "api")
        ws.createRequest(f.a, folder, "Call"); val rp = ws.collection(f.a)!!.loaded.requests().single().path
        ws.saveRequest(f.a, rp, ws.collection(f.a)!!.loaded.requests().single().request.copy(scripts = Scripts(pre = "// x\nconst a = require('lib/auth');\nrequire('lodash');")))
        ws.repo.saveConfig(f.a, ws.collection(f.a)!!.loaded.config.copy(scripts = Scripts(post = "require('collection:lib/auth')")))
        write(f.b.resolve("_scripts/lib/auth.js"), "exports.t = 2;")          // same name in another collection: not a usage
        ws.reload(f.a)
        val u = ops.usages(f.a.resolve("_scripts/lib/auth.js"))
        assertEquals(3, u.size, u.toString())
        assertEquals(setOf("Alpha (collection) · post-response", "Alpha / api/call · pre-request", "Alpha / _scripts/other.js"), u.map { it.site.label }.toSet())
        assertEquals(2, u.first { it.site.requestPath != null }.line)
        assertTrue(ops.usages(f.a.resolve("_scripts/other.js")).isEmpty())
    }

    @Test fun requireSupportOffersLibrariesWithOriginAndBundledModulesAndFlagsUnresolvedSpecs() {
        val f = fx()
        write(f.c.globalScriptsDir.resolve("who.js"), ""); write(f.a.resolve("_scripts/lib/auth.js"), ""); write(f.a.resolve("_scripts/who.js"), "")
        write(f.a.resolve("api/_scripts/mine.js"), "")
        val s = RequireSupport(f.a, "/api", f.c.globalScriptsDir)
        val c = s.candidates()
        assertEquals(listOf("mine" to "folder", "lib/auth" to "collection", "who" to "collection"), c.filter { it.origin != "bundled" }.map { it.name to it.origin })
        assertContains(c.map { it.name }, "lodash")
        val text = "const a = require('lib/auth');\nconst b = require('nope');\nconst c = require('./x');\nrequire('lodash')"
        assertEquals(setOf(2, 3), s.problems(text).map { it.first }.toSet())
        assertContains(s.problems(text).first { it.first == 2 }.second, "Searched libraries")
        val at = text.indexOf("lib/auth") + 2
        assertEquals("lib/auth", s.specAt(text, at)!!.third)
        assertEquals(f.a.resolve("_scripts/lib/auth.js").toRealPath(), s.fileFor("lib/auth")!!.toRealPath())
        assertNull(s.fileFor("lodash"))
    }

    @Test fun scriptFileModelSavesRevertsAndShowsTheRequireCall() {
        val f = fx()
        write(f.a.resolve("_scripts/lib/auth.js"), "exports.a = 1;"); write(f.c.globalScriptsDir.resolve("auth.js"), "")
        val m = f.c.scriptFiles.open(f.a.resolve("_scripts/lib/auth.js"), f.a, reveal = false)
        assertEquals("require('lib/auth')", m.requireSnippet())
        m.update("exports.a = 2;"); assertTrue(m.dirty); m.revert(); assertEquals("exports.a = 1;", m.state.value.text)
        m.update("exports.a = 3;"); assertTrue(m.save()); assertEquals("exports.a = 3;", Files.readString(m.file)); assertTrue(!m.dirty)
        write(f.a.resolve("_scripts/auth.js"), "")                              // a collection library with a global one's name
        val g = f.c.scriptFiles.open(f.c.globalScriptsDir.resolve("auth.js"), null, reveal = false)
        assertEquals("require('global:auth')", g.requireSnippet(), "hidden for the collection: qualified")
        assertEquals(f.c.scriptFiles.find(m.file), m)
        f.c.scriptFiles.closeFor(f.a); assertNull(f.c.scriptFiles.find(m.file)); assertNotNull(f.c.scriptFiles.find(g.file))
    }
}
