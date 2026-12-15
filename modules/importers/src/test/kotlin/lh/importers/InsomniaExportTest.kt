package lh.importers

import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.model.Request
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class InsomniaExportTest {
    private val root = Paths.get(System.getProperty("lh.conformance.dir") ?: error("lh.conformance.dir not set"))
    private val update = System.getenv("UPDATE_GOLDEN")?.isNotEmpty() == true

    private fun requests(c: ImportedCollection): List<Request> {
        fun walk(items: List<ImportedItem>): List<Request> = items.flatMap { if (it is ImportedFolder) walk(it.items) else listOf((it as ImportedRequest).request) }
        return walk(c.root.items)
    }

    /** Conformance golden: the Postman REST fixture exported as Insomnia v4 (`conformance/export-insomnia/<case>/expected.json`). */
    @Test fun `exported insomnia v4 matches the golden`() {
        val input = Files.list(root.resolve("postman/rest-api-v21")).use { s -> s.filter { it.fileName.toString().startsWith("input") }.findFirst().get() }
        val imported = Importers.import(input)
        val exported = InsomniaExporter.export(imported.collection!!, imported.environments, "2024-01-01T00:00:00.000Z")
        val golden = root.resolve("export-insomnia/rest-api-v21/expected.json")
        val actual = exported.text + goldenJson.encodeToString(kotlinx.serialization.builtins.ListSerializer(Diagnostic.serializer()), exported.diagnostics) + "\n"
        if (update || !Files.exists(golden)) { Files.createDirectories(golden.parent); Files.writeString(golden, actual) }
        else assertEquals(Files.readString(golden), actual, "golden mismatch; run UPDATE_GOLDEN=1 and review")
    }

    @Test fun `export then import keeps requests, folders, bodies, headers, variables and auth`() {
        val reqs = listOf(
            ImportedRequest(Request(name = "get", http = HttpSpec("GET", "{{baseUrl}}/a", headers = listOf(KeyValue("X-A", "1"), KeyValue("X-Off", "2", enabled = false)), query = listOf(KeyValue("q", "1")), body = Body.None), auth = AuthSpec.Bearer("{{token}}"), docs = "doc")),
            ImportedRequest(Request(name = "json", http = HttpSpec("POST", "{{baseUrl}}/b", body = Body.Text("application/json", "{\"a\":\"{{x}}\"}")), auth = AuthSpec.Basic("u", "p"))),
            ImportedRequest(Request(name = "form", http = HttpSpec("POST", "{{baseUrl}}/c", body = Body.Form(listOf(KeyValue("k", "v w")))), auth = AuthSpec.Digest("u", "p"))),
            ImportedRequest(Request(name = "multi", http = HttpSpec("POST", "{{baseUrl}}/d", body = Body.Multipart(listOf(MultipartPart("t", value = "x"), MultipartPart("f", filePath = "/tmp/a.txt")))), auth = AuthSpec.ApiKey("X-K", "v", "query"))),
            ImportedRequest(Request(name = "aws", http = HttpSpec("GET", "{{baseUrl}}/e"), auth = AuthSpec.AwsV4("AK", "SK", "ST", "eu-west-1", "s3"))),
            ImportedRequest(Request(name = "o1", http = HttpSpec("GET", "{{baseUrl}}/f"), auth = AuthSpec.OAuth1("ck", "cs", "t", "ts", "HMAC-SHA256"))),
            ImportedRequest(Request(name = "hawk", http = HttpSpec("GET", "{{baseUrl}}/g"), auth = AuthSpec.Hawk("id", "key", "sha1", includePayloadHash = true))),
            ImportedRequest(Request(name = "asap", http = HttpSpec("GET", "{{baseUrl}}/h"), auth = AuthSpec.Asap("iss", "aud", "iss/k", "PEM", subject = "sub"))),
            ImportedRequest(Request(name = "edge", http = HttpSpec("GET", "{{baseUrl}}/i"), auth = AuthSpec.EdgeGrid("a", "b", "c"))),
        )
        val c = ImportedCollection("RT", ImportedFolder("RT", "root doc", items = listOf(ImportedFolder("Sub", items = reqs.takeLast(2), vars = listOf(KeyValue("fv", "1")))) + reqs.take(7), vars = listOf(KeyValue("baseUrl", "https://x.test"), KeyValue("token", "tk"))))
        val exported = InsomniaExporter.export(c, listOf(Environment("prod", listOf(KeyValue("baseUrl", "https://prod.test")))))
        assertTrue(exported.diagnostics.any { it.severity == Severity.WARNING && "EdgeGrid" in it.message }, exported.diagnostics.toString())
        assertTrue("{{ _.baseUrl }}/a" in exported.text)
        val back = InsomniaImporter.importText(exported.text, "rt.json")
        assertTrue(back.diagnostics.none { it.severity == Severity.ERROR }, back.diagnostics.toString())
        val got = requests(back.collection!!).associateBy { it.name }
        fun eqAuth(name: String, expected: AuthSpec) = assertEquals(expected, got.getValue(name).auth, name)
        eqAuth("get", AuthSpec.Bearer("{{token}}")); eqAuth("json", AuthSpec.Basic("u", "p")); eqAuth("form", AuthSpec.Digest("u", "p"))
        eqAuth("multi", AuthSpec.ApiKey("X-K", "v", "query")); eqAuth("aws", AuthSpec.AwsV4("AK", "SK", "ST", "eu-west-1", "s3"))
        eqAuth("o1", AuthSpec.OAuth1("ck", "cs", "t", "ts", "HMAC-SHA256")); eqAuth("hawk", AuthSpec.Hawk("id", "key", "sha1", includePayloadHash = true))
        eqAuth("asap", AuthSpec.Asap("iss", "aud", "iss/k", "PEM", subject = "sub")); eqAuth("edge", AuthSpec.Inherit)
        val get = got.getValue("get").http!!
        assertEquals("{{baseUrl}}/a", get.url); assertEquals(listOf(KeyValue("q", "1")), get.query)
        assertEquals(listOf(KeyValue("X-A", "1"), KeyValue("X-Off", "2", enabled = false)), get.headers)
        assertEquals(Body.Text("application/json", "{\"a\":\"{{x}}\"}"), got.getValue("json").http!!.body)
        assertEquals(Body.Form(listOf(KeyValue("k", "v w"))), got.getValue("form").http!!.body)
        assertEquals(Body.Multipart(listOf(MultipartPart("t", value = "x"), MultipartPart("f", filePath = "/tmp/a.txt"))), got.getValue("multi").http!!.body)
        assertEquals(listOf("baseUrl", "token"), back.collection!!.root.vars.map { it.key })
        assertEquals("prod", back.environments.single().name)
        assertEquals("Sub", (back.collection!!.root.items.first { it is ImportedFolder } as ImportedFolder).name)
        assertEquals(listOf(KeyValue("fv", "1")), (back.collection!!.root.items.first { it is ImportedFolder } as ImportedFolder).vars)
    }
}
