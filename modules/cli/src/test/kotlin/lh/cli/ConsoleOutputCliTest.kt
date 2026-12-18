package lh.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What `lh run` does with `console.*` output of scripts, per reporter (real QuickJS, real HTTP on 127.0.0.1). */
class ConsoleOutputCliTest {
    @TempDir lateinit var tmp: Path
    private val secret = "hunter2-very-secret"

    @BeforeEach fun natives() = assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")

    private fun collection(base: String): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "console")
        repo.saveConfig(root, CollectionConfig(name = "console", baseUrl = base))
        repo.createRequest(root, "", Request(name = "01 first", http = HttpSpec("GET", "/first"), scripts = Scripts(
            pre = "console.info('before the call')",
            post = "console.log({a: 1, b: [1, 2]}); console.warn('careful', 42); console.error('%s is %d', 'x', 3); console.log('token=' + variables.get('TOKEN'))",
            tests = "lh.test('ok', () => lh.expect(lh.response.code).to.equal(200)); console.debug('multi\\nline')",
        )))
        repo.createRequest(root, "", Request(name = "02 quiet", http = HttpSpec("GET", "/second")))
        return root
    }

    private fun secrets(): Path = tmp.resolve("secrets.env").also { Files.writeString(it, "TOKEN=$secret\n") }

    @Test fun consoleReporterPrintsScriptOutputUnderItsRequestWithLevelAndSource() {
        RecordingServer().use { srv ->
            val root = collection(srv.base)
            val r = captureCli("run", root.toString(), "--trust", "--secrets-file", secrets().toString(), "-r", "console")
            assertEquals(0, r.code, r.all)
            val lines = r.out.lines()
            val first = lines.indexOfFirst { "01 first" in it }
            val second = lines.indexOfFirst { "02 quiet" in it }
            assertTrue(first in 0 until second, r.all)
            val mine = lines.subList(first, second)
            assertTrue(mine.any { it == "      > console.info [pre-request · request] before the call" }, mine.toString())
            assertTrue(mine.any { it == "      > console.log [post-response · request] {\"a\":1,\"b\":[1,2]}" }, mine.toString())
            assertTrue(mine.any { it == "      > console.warn [post-response · request] careful 42" }, mine.toString())
            assertTrue(mine.any { it == "      > console.error [post-response · request] x is 3" }, mine.toString())
            assertTrue(mine.any { it == "      > console.debug [tests · request] multi" } && mine.any { it == "        line" }, mine.toString())
            assertFalse(lines.subList(second, lines.size).any { "console." in it }, "nothing under the request that wrote nothing")
            assertFalse(r.out.contains("[object Object]"))
            assertFalse(r.all.contains(secret), "secret masked in the console reporter")
            assertTrue(r.out.contains("token=****"), r.out)
        }
    }

    @Test fun jsonAndJunitReportsCarryTheLinesMaskedAndTapAndGithubStayMachineReadable() {
        RecordingServer().use { srv ->
            val root = collection(srv.base)
            val out = tmp.resolve("reports")
            val r = captureCli("run", root.toString(), "--trust", "--secrets-file", secrets().toString(), "-r", "json,junit,html", "-o", out.toString())
            assertEquals(0, r.code, r.all)
            val json = Json.parseToJsonElement(Files.readString(out.resolve("lh-report.json"))).jsonObject
            val item = json["items"]!!.jsonArray.first { it.jsonObject["name"]!!.jsonPrimitive.content == "01 first" }.jsonObject
            val logs = item["logs"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertTrue("[console] post-response (request) [warn] careful 42" in logs, logs.toString())
            assertTrue("[console] post-response (request) token=****" in logs, logs.toString())
            for (f in listOf("lh-report.json", "lh-report.xml", "lh-report.html")) assertFalse(Files.readString(out.resolve(f)).contains(secret), "$f must not contain the secret")
            assertTrue(Files.readString(out.resolve("lh-report.xml")).contains("careful 42"), "junit system-out has the console lines")
            for (id in listOf("tap", "github")) {
                val t = captureCli("run", root.toString(), "--trust", "--secrets-file", secrets().toString(), "-r", id)
                assertEquals(0, t.code, t.all)
                assertFalse(t.out.contains("console."), "$id output has no console lines: ${t.out}")
                assertFalse(t.out.contains("careful"), t.out)
            }
        }
    }

    @Test fun verboseRunPrintsTheNoteForATypedHeaderTheClientDropped() {
        RecordingServer().use { srv ->
            val root = tmp.resolve("hcol")
            val repo = CollectionRepository()
            repo.create(root, "h")
            repo.saveConfig(root, CollectionConfig(name = "h", baseUrl = srv.base))
            repo.createRequest(root, "", Request(name = "01 typed", http = HttpSpec("GET", "/h", headers = listOf(lh.model.KeyValue("Content-Length", "99"), lh.model.KeyValue("Connection", "keep-alive")))))
            val r = captureCli("run", root.toString(), "-v", "-r", "console")
            assertEquals(0, r.code, r.all)
            assertTrue(r.err.contains("* note: Content-Length: 99 was not sent: the client sets it from the request body."), r.err)
            assertFalse(r.err.lines().any { it.startsWith("> Content-Length") }, r.err)
            assertTrue(r.err.lines().any { it == "> Connection: keep-alive" }, r.err)
            assertEquals("", srv.seen.single().headers["content-length"].orEmpty())
        }
    }
}
