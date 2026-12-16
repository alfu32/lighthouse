package lh.cli

import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExchangeCliTest {
    @TempDir lateinit var tmp: Path

    private val secret = "s3cr3t-token-value-42"

    private fun collection(base: String): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "x")
        repo.saveConfig(root, CollectionConfig(name = "x", baseUrl = base, auth = AuthSpec.Bearer("{{tok}}"), vars = listOf(KeyValue("tok", secret, true, true))))
        repo.createRequest(root, "", Request(name = "01 post", http = HttpSpec("POST", "/p?x=1", headers = listOf(KeyValue("X-Mine", "1")), body = Body.Text("application/json", """{"note":"hello","k":"{{tok}}"}"""))))
        return root
    }

    @Test fun `verbose prints the sent request and response head curl style with secrets masked`() {
        RecordingServer().use { srv ->
            val r = captureCli("run", collection(srv.base).toString(), "-v")
            assertEquals(0, r.code, r.all)
            assertContains(r.err, "> POST /p?x=1 HTTP/1.1")
            assertContains(r.err, "> X-Mine: 1")
            assertContains(r.err, "> Authorization: ****")
            assertContains(r.err, "> Host: 127.0.0.1:")
            assertContains(r.err, "< HTTP/1.1 200 ")
            assertContains(r.err.lowercase(), "< content-type: application/json")
            assertFalse(r.err.contains(secret) || r.out.contains(secret), "secret leaked:\n${r.all}")
            // the server really received what was printed
            assertEquals("Bearer $secret", srv.seen.single().headers["authorization"])
        }
    }

    @Test fun `without verbose nothing is printed and json report carries exchanges with headers only`() {
        RecordingServer().use { srv ->
            val outDir = tmp.resolve("rep")
            val r = captureCli("run", collection(srv.base).toString(), "-r", "json", "-o", outDir.toString())
            assertEquals(0, r.code, r.all)
            assertFalse(r.err.contains("> POST"))
            val json = Files.readString(outDir.resolve("lh-report.json"))
            assertContains(json, "\"exchanges\"")
            assertContains(json, "\"httpVersion\"")
            assertContains(json, "X-Mine")
            assertFalse(json.contains("\"body\":") || json.contains("\"body\": "), "bodies need --report-bodies:\n$json")
            assertFalse(json.contains(secret))
        }
    }

    @Test fun `report-bodies adds masked bodies and still never the secret`() {
        RecordingServer().use { srv ->
            val outDir = tmp.resolve("rep2")
            val r = captureCli("run", collection(srv.base).toString(), "-r", "json", "-o", outDir.toString(), "--report-bodies")
            assertEquals(0, r.code, r.all)
            val json = Files.readString(outDir.resolve("lh-report.json"))
            assertContains(json, "hello")
            assertTrue(json.contains("****"))
            assertFalse(json.contains(secret), json)
        }
    }
}
