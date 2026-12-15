package lh.importers

import java.nio.file.Files
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** FR-WS-09: export → import must reproduce the same model (lossy constructs are reported, never silent). */
class RoundTripTest {
    private val conformance = Paths.get(System.getProperty("lh.conformance.dir"))

    private fun stripSeq(i: ImportedItem): ImportedItem = when (i) {
        is ImportedRequest -> i.copy(seq = null)
        is ImportedFolder -> i.copy(seq = null, items = i.items.map(::stripSeq))
    }
    private fun norm(c: ImportedCollection) = c.copy(root = stripSeq(c.root) as ImportedFolder)

    @Test fun `postman export reimports to the same model`() {
        for (case in listOf("rest-api-v21", "legacy-v20", "edge-cases")) {
            val first = PostmanCollectionImporter.import(conformance.resolve("postman/$case/input.json")).collection!!
            val exported = PostmanExporter.export(first)
            assertTrue(exported.diagnostics.none { it.severity == Severity.ERROR }, "$case: ${exported.diagnostics}")
            val second = PostmanCollectionImporter.importText(exported.text, "re.json")
            assertTrue(second.diagnostics.none { it.severity == Severity.ERROR }, "$case: ${second.diagnostics}")
            assertEquals(first, second.collection, "postman round trip differs for $case")
        }
    }

    @Test fun `postman environment round trip`() {
        val env = PostmanEnvironmentImporter.import(conformance.resolve("postman-env/environment/input.json")).environments.single()
        val back = PostmanEnvironmentImporter.importText(PostmanExporter.exportEnvironment(env).text).environments.single()
        assertEquals(env, back)
    }

    @Test fun `curl export reimports to the same requests`() {
        for (case in listOf("simple-get", "json-post", "multipart-form", "chrome-copy", "multi-with-vars", "urlencode-get", "options")) {
            val first = CurlImporter.import(conformance.resolve("curl/$case/input.txt")).collection!!
            val exported = CurlExporter.export(first)
            val second = CurlImporter.importText(exported.text, "re.txt").collection!!
            val a = first.root.items.map { (it as ImportedRequest).request }
            val b = second.root.items.map { (it as ImportedRequest).request }
            assertEquals(a, b, "curl round trip differs for $case\n${exported.text}")
        }
    }

    @Test fun `bruno write reimports to the same model`() {
        val src = conformance.resolve("bruno/petstore/input")
        val first = BrunoImporter.import(src)
        val dir = Files.createTempDirectory("lh-bruno-rt")
        val diags = BrunoExporter.write(first.collection!!, first.environments, dir)
        assertTrue(diags.none { it.severity == Severity.ERROR }, "$diags")
        val second = BrunoImporter.import(dir)
        assertTrue(second.diagnostics.none { it.severity == Severity.ERROR }, "${second.diagnostics}")
        assertEquals(norm(first.collection!!), norm(second.collection!!))
        assertEquals(first.environments.sortedBy { it.name }, second.environments.sortedBy { it.name })
        dir.toFile().deleteRecursively()
    }
}
