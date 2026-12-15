package lh.importers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HarExportTest {
    private val root = Paths.get(System.getProperty("lh.conformance.dir") ?: error("lh.conformance.dir not set"))
    private val update = System.getenv("UPDATE_GOLDEN")?.isNotEmpty() == true

    private fun requests(c: ImportedCollection): List<ImportedRequest> {
        fun walk(items: List<ImportedItem>): List<ImportedRequest> = items.flatMap { if (it is ImportedFolder) walk(it.items) else listOf(it as ImportedRequest) }
        return walk(c.root.items)
    }

    private fun sample(): ImportedCollection {
        val ex = ImportedExample("200 OK", 200, "OK", listOf(KeyValue("Content-Type", "application/json")), "{\"id\":7}")
        val items = listOf(
            ImportedRequest(Request(name = "get", http = HttpSpec("GET", "{{baseUrl}}/items", headers = listOf(KeyValue("X-A", "1"), KeyValue("X-Off", "2", enabled = false)), query = listOf(KeyValue("page", "2")))), listOf(ex)),
            ImportedRequest(Request(name = "post", http = HttpSpec("POST", "{{baseUrl}}/items", body = Body.Text("application/json", "{\"n\":\"{{who}}\"}")), auth = AuthSpec.Bearer("{{token}}"))),
            ImportedRequest(Request(name = "literal", http = HttpSpec("GET", "{{baseUrl}}/secret", headers = listOf(KeyValue("Authorization", "Bearer sk-live-123"))), auth = AuthSpec.Basic("u", "hunter2"))),
        )
        return ImportedCollection("Shop", ImportedFolder("Shop", items = items, vars = listOf(KeyValue("baseUrl", "https://shop.test"), KeyValue("who", "ann"))))
    }

    @Test fun `variables stay as written without an environment and resolve with one, secrets only on request`() {
        val env = Environment("prod", listOf(KeyValue("baseUrl", "https://prod.test"), KeyValue("token", "tok-secret", secret = true)))
        val plain = HarExporter.export(sample()).text
        assertTrue("{{baseUrl}}/items?page=2" in plain && "{{who}}" in plain, plain)
        val resolved = HarExporter.export(sample(), HarExportOptions(env)).text
        assertTrue("https://prod.test/items?page=2" in resolved && "\\\"n\\\":\\\"ann\\\"" in resolved, resolved)
        assertFalse("tok-secret" in resolved, "secret variable not written without --include-secrets")
        assertTrue("Bearer {{token}}" in resolved, resolved)
        assertFalse("hunter2" in resolved || "sk-live-123" in resolved || "X-Off" in resolved, resolved)
        val withSecrets = HarExporter.export(sample(), HarExportOptions(env, includeSecrets = true)).text
        assertTrue("Bearer tok-secret" in withSecrets && "sk-live-123" in withSecrets, withSecrets)
        assertTrue(HarExporter.export(sample()).diagnostics.any { "literal secret" in it.message })
    }

    @Test fun `export then import gives equivalent requests and examples`() {
        val har = HarExporter.export(sample(), HarExportOptions(Environment("e", emptyList()))).text
        val back = HarImporter.importText(har, "rt.har", HarOptions(dedupe = true, flat = true, keepAllHeaders = true))
        assertTrue(back.diagnostics.none { it.severity == Severity.ERROR }, back.diagnostics.toString())
        val reqs = requests(back.collection!!)
        assertEquals(3, reqs.size)
        val get = reqs.first { it.request.http!!.method == "GET" && it.request.http!!.url.contains("items") }
        assertTrue(get.request.http!!.url.endsWith("/items") && get.request.http!!.query == listOf(KeyValue("page", "2")), get.request.http.toString())
        assertTrue(get.request.http!!.headers.any { it.key == "X-A" && it.value == "1" })
        assertEquals(1, get.examples.size); assertEquals(200, get.examples[0].status); assertEquals("{\"id\":7}", get.examples[0].body)
        val post = reqs.first { it.request.http!!.method == "POST" }
        assertEquals("application/json", (post.request.http!!.body as Body.Text).contentType)
        assertEquals("{\"n\":\"ann\"}", (post.request.http!!.body as Body.Text).content)
        assertTrue(post.request.http!!.headers.any { it.key == "Authorization" && it.value == "Bearer {{token}}" }, post.request.http.toString())
    }

    @Test fun `output is a HAR 1_2 log with one entry per example`() {
        val log = Json.parseToJsonElement(HarExporter.export(sample()).text).jsonObject["log"]!!.jsonObject
        assertEquals("1.2", log["version"]!!.toString().trim('"'))
        assertEquals(3, log["entries"]!!.jsonArray.size)
    }

    /** Conformance golden: the Postman REST fixture exported as HAR (`conformance/export-har/<case>/expected.json`). */
    @Test fun `exported har matches the golden`() {
        val input = Files.list(root.resolve("postman/rest-api-v21")).use { s -> s.filter { it.fileName.toString().startsWith("input") }.findFirst().get() }
        val imported = Importers.import(input)
        val exported = HarExporter.export(imported.collection!!, HarExportOptions(imported.environments.firstOrNull()))
        val golden = root.resolve("export-har/rest-api-v21/expected.json")
        val actual = exported.text + goldenJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(Diagnostic.serializer()), exported.diagnostics) + "\n"
        if (update || !Files.exists(golden)) { Files.createDirectories(golden.parent); Files.writeString(golden, actual) }
        else assertEquals(Files.readString(golden), actual, "golden mismatch; run UPDATE_GOLDEN=1 and review")
    }
}
