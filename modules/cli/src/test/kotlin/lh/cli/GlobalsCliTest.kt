package lh.cli

import lh.model.Assertion
import lh.model.HttpSpec
import lh.model.Request
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `lh run --globals FILE`: the same YAML as the desktop globals file, passed explicitly; nothing is read implicitly. */
class GlobalsCliTest {
    @TempDir lateinit var tmp: Path

    private fun collection(): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "g")
        repo.saveConfig(root, CollectionConfig(name = "g"))
        repo.createRequest(root, "", Request(name = "ping", http = HttpSpec("GET", "{{gbase}}/p?k={{gk}}"), assertions = listOf(Assertion("status", op = "eq", value = "200"))))
        return root
    }

    @Test
    fun globalsFileFeedsTheGlobalScope() {
        RecordingServer().use { srv ->
            val file = tmp.resolve("globals.yaml")
            Files.writeString(file, "name: globals\nvars:\n  - key: gbase\n    value: ${srv.base}\n  - key: gk\n    value: v1\n  - key: off\n    value: x\n    enabled: false\n")
            val r = captureCli("run", collection().toString(), "--globals", file.toString())
            assertEquals(0, r.code, r.all)
            assertEquals("k=v1", srv.seen.single().query)
        }
    }

    @Test
    fun runtimeBeatsGlobals() {
        RecordingServer().use { srv ->
            val file = tmp.resolve("globals.yaml")
            Files.writeString(file, "name: globals\nvars:\n  - key: gbase\n    value: ${srv.base}\n  - key: gk\n    value: global\n")
            val r = captureCli("run", collection().toString(), "--globals", file.toString(), "--var", "gk=runtime")
            assertEquals(0, r.code, r.all)
            assertEquals("k=runtime", srv.seen.single().query)
        }
    }

    @Test
    fun unreadableGlobalsFileIsAConfigurationError() {
        val file = tmp.resolve("globals.yaml")
        Files.writeString(file, "name: [oops\n  - : :")
        val r = captureCli("run", collection().toString(), "--globals", file.toString())
        assertEquals(3, r.code, r.all)
        assertTrue("globals" in r.err.lowercase(), r.all)
    }

    @Test
    fun withoutTheOptionNoDesktopGlobalsFileIsRead() {
        val home = tmp.resolve("home"); Files.createDirectories(home)
        Files.writeString(home.resolve("globals.yaml"), "name: globals\nvars:\n  - key: gbase\n    value: http://127.0.0.1:1\n  - key: gk\n    value: z\n")
        val old = System.getProperty("lh.home"); System.setProperty("lh.home", home.toString())
        try {
            val r = captureCli("run", collection().toString())
            assertEquals(false, "127.0.0.1:1" in r.out + r.err, "the desktop globals file must not be read implicitly")
        } finally { if (old == null) System.clearProperty("lh.home") else System.setProperty("lh.home", old) }
    }
}
