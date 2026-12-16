package lh.cli

import lh.model.HttpSpec
import lh.model.Request
import lh.model.Scripts
import lh.script.quickjs.QuickJsScriptEngine
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Script libraries through `lh run`: `_scripts/` of folders and the collection are automatic, global ones only with `--scripts DIR`. */
class ScriptLibrariesCliTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun natives() = assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")

    private fun write(p: Path, text: String) { Files.createDirectories(p.parent); Files.writeString(p, text) }

    private fun collection(preScript: String): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "libs")
        repo.saveConfig(root, CollectionConfig(name = "libs"))
        repo.createFolder(root, "api")
        write(root.resolve("_scripts/lib/auth.js"), "exports.token = () => 'tok-' + require('lib/salt').salt;")
        write(root.resolve("_scripts/lib/salt.js"), "exports.salt = 'collection-salt';")
        write(root.resolve("api/_scripts/svc.js"), "const a = require('lib/auth'); exports.header = () => a.token() + '/folder';")
        repo.createRequest(root, "api", Request(name = "call", http = HttpSpec("GET", "{{base}}/call"), scripts = Scripts(pre = preScript)))
        return root
    }

    @Test fun folderLibraryRequiringACollectionLibraryRunsWithoutAnyOption() {
        RecordingServer().use { srv ->
            val root = collection("lh.request.headers.add({ key: 'X-Tok', value: require('svc').header() });")
            val r = captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}")
            assertEquals(0, r.code, r.all)
            assertEquals("tok-collection-salt/folder", srv.seen.single { it.path == "/call" }.headers["x-tok"])
        }
    }

    @Test fun globalLibrariesNeedTheScriptsOption() {
        RecordingServer().use { srv ->
            val glob = tmp.resolve("global-libs"); write(glob.resolve("stamp.js"), "exports.v = 'global-stamp';")
            val root = collection("lh.request.headers.add({ key: 'X-G', value: require('stamp').v });")
            val withOpt = captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}", "--scripts", glob.toString())
            assertEquals(0, withOpt.code, withOpt.all)
            assertEquals("global-stamp", srv.seen.single { it.path == "/call" }.headers["x-g"])
        }
    }

    @Test fun theDesktopGlobalFolderIsNeverReadImplicitly() {
        val oldHome = System.getProperty("lh.home")
        val home = tmp.resolve("fake-home"); write(home.resolve("scripts/stamp.js"), "exports.v = 'from-desktop-folder';")
        System.setProperty("lh.home", home.toString())
        try {
            RecordingServer().use { srv ->
                val root = collection("lh.request.headers.add({ key: 'X-G', value: require('stamp').v });")
                val r = captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}")
                assertNotEquals(0, r.code, r.all)
                assertTrue("Cannot find module 'stamp'" in r.all, r.all)
                assertTrue(srv.seen.none { it.headers["x-g"] != null }, "the desktop folder was read")
            }
        } finally { if (oldHome == null) System.clearProperty("lh.home") else System.setProperty("lh.home", oldHome) }
    }
}
