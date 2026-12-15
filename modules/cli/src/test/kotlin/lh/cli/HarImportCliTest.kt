package lh.cli

import lh.storage.CollectionRepository
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `lh import capture.har`: auto-detection, options, and secrets never landing in request files. */
class HarImportCliTest {
    @TempDir lateinit var tmp: Path

    private val har = """
        {"log":{"version":"1.2","entries":[
          {"_resourceType":"fetch","request":{"method":"GET","url":"https://api.example.test/v1/items?limit=5","headers":[{"name":"Authorization","value":"Bearer live-cli-token"},{"name":"Host","value":"api.example.test"}],"queryString":[{"name":"limit","value":"5"}]},
           "response":{"status":200,"headers":[{"name":"Content-Type","value":"application/json"}],"content":{"mimeType":"application/json","text":"{\"items\":[]}"}}},
          {"_resourceType":"image","request":{"method":"GET","url":"https://api.example.test/logo.png","headers":[]},"response":{"status":200,"headers":[],"content":{"mimeType":"image/png","size":0}}}
        ]}}
    """.trimIndent()

    private fun write(name: String = "capture.har"): Path = tmp.resolve(name).also { Files.writeString(it, har) }

    @Test fun importsAHarFileAndKeepsSecretsOutOfRequestFiles(): Unit {
        val out = tmp.resolve("col")
        val r = captureCli("import", write().toString(), "-o", out.toString())
        assertEquals(0, r.code, r.all)
        assertTrue("imported 1 request(s)" in r.out, r.all)
        assertTrue("skipped 1 static asset entry" in r.err, r.all)
        assertTrue("secret variables" in r.err, r.all)
        assertFalse("live-cli-token" in r.err + r.out, r.all)
        val files = Files.walk(out).use { s -> s.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".yaml") }.toList() }
        assertTrue(files.isNotEmpty())
        files.filter { !it.toString().contains("environments") }.forEach { assertFalse("live-cli-token" in Files.readString(it), it.toString()) }
        val loaded = CollectionRepository().load(out)
        val req = Files.walk(out).use { s -> s.filter { it.fileName.toString().endsWith(".req.yaml") }.toList() }.single()
        val text = Files.readString(req)
        assertTrue("{{bearer_token}}" in text && "{{baseUrl}}/v1/items" in text, text)
        assertTrue(loaded.diagnostics.isEmpty(), loaded.diagnostics.toString())
    }

    @Test fun detectsByContentWithoutTheHarExtensionAndHonoursOptions(): Unit {
        val out = tmp.resolve("col2")
        val r = captureCli("import", write("capture.json").toString(), "-o", out.toString(), "--include-static", "--no-responses", "--flat", "--keep-headers")
        assertEquals(0, r.code, r.all)
        assertTrue("imported 2 request(s)" in r.out, r.all)
        assertFalse("skipped 1 static" in r.err, r.all)
        assertFalse(Files.walk(out).use { s -> s.anyMatch { it.fileName.toString().contains("example") } })
    }

    @Test fun anUnreadableHarIsAnErrorNotACrash(): Unit {
        val bad = tmp.resolve("bad.har").also { Files.writeString(it, "{\"log\": {broken") }
        val r = captureCli("import", bad.toString(), "-o", tmp.resolve("x").toString())
        assertEquals(ExitCodes.CONFIG, r.code, r.all)
    }
}
