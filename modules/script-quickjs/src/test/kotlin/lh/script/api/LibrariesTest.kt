package lh.script.api

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LibrariesTest {
    @BeforeAll fun natives() = Fixtures.requireNatives()
    @TempDir lateinit var tmp: Path

    private fun write(p: Path, text: String) { Files.createDirectories(p.parent); Files.writeString(p, text) }

    private class Fx(val root: Path, val global: Path)

    private fun fx(): Fx {
        val base = Files.createDirectories(tmp.resolve("fx-${System.nanoTime()}"))
        val root = Files.createDirectories(base.resolve("col")); val global = Files.createDirectories(base.resolve("global"))
        write(global.resolve("who.js"), "module.exports = 'global';")
        write(global.resolve("only-global.js"), "module.exports = 'og';")
        write(root.resolve("_scripts/who.js"), "module.exports = 'collection';")
        write(root.resolve("_scripts/lib/auth.js"), "module.exports = { token: () => 'tok-' + require('who') };")
        write(root.resolve("api/_scripts/who.js"), "module.exports = 'api-folder';")
        write(root.resolve("api/v1/_scripts/who.js"), "module.exports = 'v1-folder';")
        return Fx(root, global)
    }

    private fun go(f: Fx, script: String, dir: String = "/", useGlobal: Boolean = true): ScriptOutcome = runBlocking {
        val s = ScriptSession(Fixtures.engine, SessionOptions(collectionRoot = f.root, globalLibraries = if (useGlobal) f.global else null))
        s.run(script, Fixtures.post().copy(scriptDir = dir), trusted = true)
    }
    private fun out(o: ScriptOutcome, k: String = "r") = (o.variables.local[k] as? JsonPrimitive)?.content

    @Test fun searchOrderIsFolderThenCollectionThenGlobal() {
        val f = fx()
        for ((dir, want) in listOf("/api/v1" to "v1-folder", "/api" to "api-folder", "/" to "collection", "/other" to "collection")) {
            val o = go(f, "lh.variables.set('r', require('who'))", dir); assertTrue(o.ok, o.error.toString()); assertEquals(want, out(o), dir)
        }
        Files.delete(f.root.resolve("_scripts/who.js"))
        assertEquals("global", out(go(f, "lh.variables.set('r', require('who'))")))
        assertEquals("og", out(go(f, "lh.variables.set('r', require('only-global'))", "/api/v1")))
    }

    @Test fun prefixesPickOneLevel() {
        val f = fx()
        val o = go(f, "lh.variables.set('r', [require('global:who'), require('collection:who'), require('folder:who')].join())", "/api/v1")
        assertTrue(o.ok, o.error.toString()); assertEquals("global,collection,v1-folder", out(o))
        val bad = go(f, "require('folder:who')", "/")
        assertFalse(bad.ok); assertContains(bad.error!!.message, "Cannot find module 'folder:who'")
    }

    @Test fun collectionLibraryCannotShadowGlobalPrefix() {
        val f = fx()
        assertEquals("global", out(go(f, "lh.variables.set('r', require('global:who'))", "/api")))
    }

    @Test fun bundledModulesKeepPriorityAndLibrariesWithBundledNamesAreShadowed() {
        val f = fx()
        write(f.root.resolve("_scripts/lodash.js"), "module.exports = 'fake';")
        val o = go(f, "lh.variables.set('r', typeof require('lodash').map)")
        assertEquals("function", out(o))
        val vis = ScriptLibraries.visible(f.root, "/api/v1", f.global)
        assertEquals("bundled module", vis.first { it.name == "lodash" }.shadowedBy)
        val who = vis.filter { it.name == "who" }
        assertEquals(listOf(ScriptLibraries.Origin.FOLDER, ScriptLibraries.Origin.FOLDER, ScriptLibraries.Origin.COLLECTION, ScriptLibraries.Origin.GLOBAL), who.map { it.origin })
        assertEquals(listOf(null, "folder library", "folder library", "folder library"), who.map { it.shadowedBy })
    }

    @Test fun transitiveRequiresAcrossLevelsAndNestedNames() {
        val f = fx()
        write(f.root.resolve("api/_scripts/svc.js"), "const a = require('lib/auth'); exports.go = () => a.token();")
        val o = go(f, "lh.variables.set('r', require('svc').go())", "/api/v1")
        assertTrue(o.ok, o.error.toString())
        assertEquals("tok-collection", out(o)) // auth is a collection lib: it searches from the collection scope, not from the folder
    }

    @Test fun cyclesAreHandled() {
        val f = fx()
        write(f.root.resolve("_scripts/a.js"), "exports.name = 'a'; const b = require('b'); exports.viaB = () => b.name;")
        write(f.root.resolve("_scripts/b.js"), "exports.name = 'b'; const a = require('a'); exports.viaA = () => a.name;")
        val o = go(f, "lh.variables.set('r', require('a').viaB() + require('b').viaA())")
        assertTrue(o.ok, o.error.toString()); assertEquals("ba", out(o))
    }

    @Test fun globalLibrariesCannotReachCollectionsAndRelativeStaysInGlobal() {
        val f = fx()
        write(f.global.resolve("peek.js"), "module.exports = () => require('collection:who');")
        val o = go(f, "require('global:peek')()")
        assertFalse(o.ok); assertContains(o.error!!.message, "global libraries cannot require collection")
        // a global library asking for a bare name never sees collection libraries
        write(f.global.resolve("bare.js"), "module.exports = require('lib/auth');")
        val o2 = go(f, "require('global:bare')")
        assertFalse(o2.ok); assertContains(o2.error!!.message, "Cannot find module 'lib/auth'")
        // relative requires from a global library stay in the global directory
        write(f.global.resolve("rel.js"), "module.exports = require('./who') + '/' + require('./sub/deep');")
        write(f.global.resolve("sub/deep.js"), "module.exports = require('../only-global');")
        assertEquals("global/og", out(go(f, "lh.variables.set('r', require('global:rel'))")))
        write(f.global.resolve("esc.js"), "module.exports = require('../col/_scripts/who');")
        val o3 = go(f, "require('global:esc')"); assertFalse(o3.ok); assertContains(o3.error!!.message, "escapes the global scripts folder")
    }

    @Test fun withoutGlobalDirectoryGlobalLibrariesAreInvisibleAndNotFoundNamesTheSearchPath() {
        val f = fx()
        Files.delete(f.root.resolve("_scripts/who.js")); Files.delete(f.root.resolve("api/_scripts/who.js")); Files.delete(f.root.resolve("api/v1/_scripts/who.js"))
        val o = go(f, "require('who')", "/api", useGlobal = false)
        assertFalse(o.ok); assertContains(o.error!!.message, "Cannot find module 'who'"); assertContains(o.error!!.message, "Searched libraries")
        assertContains(o.error!!.message, "api/_scripts"); assertFalse(o.error!!.message.contains(f.global.toString()))
        val o2 = go(f, "require('global:who')", "/api", useGlobal = false)
        assertFalse(o2.ok); assertContains(o2.error!!.message, "Cannot find module 'global:who'")
    }

    @Test fun traversalAndSymlinkEscapesAreRejected() {
        val f = fx(); write(f.root.resolve("secret.js"), "module.exports = 'stolen';")
        for (spec in listOf("../../secret", "lib/../../secret", "..", "global:../x")) {
            val o = go(f, "require('$spec')", "/api")
            assertFalse(o.ok, spec)
        }
        assertContains(go(f, "require('lib/../../secret')").error!!.message, "invalid library name")
        val outside = tmp.resolve("outside-${System.nanoTime()}.js"); Files.writeString(outside, "module.exports = 'outside';")
        try { Files.createSymbolicLink(f.root.resolve("_scripts/link.js"), outside) } catch (e: Exception) { org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlinks unsupported"); return }
        val o = go(f, "require('link')"); assertFalse(o.ok); assertContains(o.error!!.message, "symlink escapes")
    }

    @Test fun resolveForToolingFindsFilesAndJsonModules() {
        val f = fx(); write(f.root.resolve("_scripts/conf.json"), """{"a":1}""")
        val hit = assertNotNull(ScriptLibraries.resolve("conf.json", "/", f.root, f.global)); assertEquals("/_scripts/conf.json", hit.key)
        assertEquals("1", out(go(f, "lh.variables.set('r', String(require('conf.json').a))")))
        assertEquals("global:/who.js", ScriptLibraries.resolve("global:who", "/", f.root, f.global)!!.key)
        assertNull(ScriptLibraries.resolve("nope", "/", f.root, f.global))
        assertEquals(listOf("conf.json", "lib/auth", "who"), ScriptLibraries.names(f.root.resolve("_scripts")))
    }
}
