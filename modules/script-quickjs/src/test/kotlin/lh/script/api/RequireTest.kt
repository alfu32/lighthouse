package lh.script.api

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import lh.script.api.Fixtures.run

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RequireTest {
    @BeforeAll fun natives() = Fixtures.requireNatives()
    @TempDir lateinit var tmp: Path

    private fun layout(): Path {
        val root = Files.createDirectories(tmp.resolve("collection-${System.nanoTime()}"))
        Files.createDirectories(root.resolve("lib/deep")); Files.createDirectories(root.resolve("folder"))
        Files.writeString(root.resolve("lib/util.js"), "const deep = require('./deep/inner'); exports.double = x => x * 2; exports.inner = deep.name; exports.dir = __dirname; exports.file = __filename;")
        Files.writeString(root.resolve("lib/deep/inner.js"), "const _ = require('lodash'); module.exports = { name: _.capitalize('inner'), up: require('../util.js') && 1 };")
        Files.writeString(root.resolve("lib/config.json"), """{"region":"eu","retries":3}""")
        Files.writeString(root.resolve("lib/pkg/index.js".replace("pkg/", "")), "module.exports = 'index-in-lib';")
        Files.writeString(root.resolve("folder/local.js"), "module.exports = { who: 'folder-local' };")
        Files.writeString(root.resolve("counter.js"), "let n = 0; module.exports = { inc: () => ++n };")
        return root
    }

    private fun go(script: String, root: Path, dir: String = "/"): ScriptOutcome =
        kotlinx.coroutines.runBlocking { Fixtures.session(root = root).run(script, Fixtures.post().copy(scriptDir = dir), trusted = true) }

    @Test fun relativeModulesJsonAndTransitiveBundledDependenciesResolve() {
        val root = layout()
        val o = go("""
            const u = require('./lib/util'); const cfg = require('./lib/config.json'); const idx = require('./lib');
            lh.variables.set('r', JSON.stringify({d: u.double(4), inner: u.inner, region: cfg.region, retries: cfg.retries, idx, dir: u.dir, file: u.file}));
        """, root)
        assertTrue(o.ok, o.error.toString())
        assertEquals(JsonPrimitive("""{"d":8,"inner":"Inner","region":"eu","retries":3,"idx":"index-in-lib","dir":"/lib","file":"/lib/util.js"}"""), o.variables.local["r"])
    }

    @Test fun scriptDirectoryControlsRelativeResolution() {
        val root = layout()
        val o = go("lh.variables.set('who', require('./local').who)", root, dir = "/folder")
        assertTrue(o.ok, o.error.toString()); assertEquals(JsonPrimitive("folder-local"), o.variables.local["who"])
    }

    @Test fun modulesAreCachedPerRunAndNotAcrossRuns() {
        val root = layout()
        val script = "const a = require('./counter'); const b = require('./counter.js'); a.inc(); lh.variables.set('n', b.inc());"
        assertEquals(JsonPrimitive(2), go(script, root).variables.local["n"]); assertEquals(JsonPrimitive(2), go(script, root).variables.local["n"])
    }

    @Test fun pathTraversalIsRejected() {
        val root = layout(); Files.writeString(tmp.resolve("secret.js"), "module.exports = 'stolen';")
        for (spec in listOf("../secret", "../../etc/passwd", "./lib/../../secret", "/../secret")) {
            val o = go("require('$spec')", root)
            assertFalse(o.ok, "should reject $spec"); assertEquals("ModuleResolutionError", o.error!!.name); assertContains(o.error!!.message, "escapes the collection folder")
        }
    }

    @Test fun symlinksCannotEscapeTheCollection() {
        val root = layout(); val outside = tmp.resolve("outside-${System.nanoTime()}.js"); Files.writeString(outside, "module.exports = 'outside';")
        val link = root.resolve("lib/link.js")
        try { Files.createSymbolicLink(link, outside) } catch (e: Exception) { org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlinks unsupported"); return }
        val o = go("require('./lib/link')", root)
        assertFalse(o.ok); assertContains(o.error!!.message, "symlink escapes")
    }

    @Test fun missingFilesAndMissingRootGiveClearErrors() {
        val root = layout()
        assertContains(go("require('./nope')", root).error!!.message, "Cannot find module './nope'")
        val noRoot = kotlinx.coroutines.runBlocking { Fixtures.session().run("require('./x')", Fixtures.post(), trusted = true) }
        assertContains(noRoot.error!!.message, "collection root")
    }

    @Test fun oversizedModulesAreRefused() {
        val root = layout(); Files.write(root.resolve("big.js"), ByteArray(1_100_000) { ' '.code.toByte() })
        assertContains(go("require('./big')", root).error!!.message, "too large")
    }

    @Test fun dynamicRequireOnlyWorksForStaticallyKnownModules() {
        val root = layout()
        val ok = go("require('./lib/util'); const name = './lib/util'; lh.variables.set('v', require(name).double(2));", root); assertTrue(ok.ok, ok.error.toString())
        val bad = go("const name = './lib/' + 'util'; require(name);", root); assertFalse(bad.ok); assertContains(bad.error!!.message, "Cannot find module")
    }

    @Test fun cyclicRequiresDoNotHang() {
        val root = layout(); Files.writeString(root.resolve("a.js"), "exports.a = 1; const b = require('./b'); exports.fromB = b.b;"); Files.writeString(root.resolve("b.js"), "const a = require('./a'); exports.b = 2; exports.sawA = a.a;")
        val o = go("lh.variables.set('r', JSON.stringify(require('./a')))", root); assertTrue(o.ok, o.error.toString()); assertEquals(JsonPrimitive("""{"a":1,"fromB":2}"""), o.variables.local["r"])
    }

    @Test fun localModulesRunInTheSandboxWithNoExtraPowers() {
        val root = layout(); Files.writeString(root.resolve("evil.js"), "module.exports = { fs: typeof require('fs') }")
        val o = go("require('./evil').fs", root); assertFalse(o.ok); assertContains(o.error!!.message, "Cannot find module 'fs'")
    }
}
