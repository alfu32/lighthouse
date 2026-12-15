package lh.importers

import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Runs every `conformance/<category>/<case>/input*` through auto-detection + the importer and compares the
 * serialized [ImportResult] (model + diagnostics) with `expected.json`.
 * Regenerate goldens (then review the diff!) with: `UPDATE_GOLDEN=1 ./gradlew :importers:test`.
 */
class ConformanceTest {
    private val root: Path = Paths.get(System.getProperty("lh.conformance.dir") ?: error("lh.conformance.dir not set"))
    private val update = System.getenv("UPDATE_GOLDEN")?.isNotEmpty() == true

    private val categoryFormat = mapOf(
        "postman" to "postman-collection",
        "postman-env" to "postman-environment",
        "bruno" to "bruno",
        "insomnia" to "insomnia",
        "curl" to "curl",
        "openapi" to "openapi",
        "wsdl" to "wsdl",
        "har" to "har",
    )

    private fun cases(): List<Triple<String, Path, Path>> =
        categoryFormat.keys.flatMap { cat ->
            val dir = root.resolve(cat)
            if (!dir.isDirectory()) emptyList()
            else Files.list(dir).use { it.filter { p -> p.isDirectory() }.sorted().toList() }.map { caseDir ->
                val input = Files.list(caseDir).use { s -> s.filter { it.name.startsWith("input") }.findFirst().orElse(null) }
                Triple(cat, caseDir, input)
            }
        }

    @TestFactory
    fun conformance(): List<DynamicTest> = cases().map { (cat, caseDir, input) ->
        DynamicTest.dynamicTest("$cat/${caseDir.name}") {
            assertNotNull(input, "no input* file in $caseDir")
            val importer = assertNotNull(Importers.detect(input), "no importer detected for $input")
            assertEquals(categoryFormat.getValue(cat), importer.id, "wrong importer detected for $cat/${caseDir.name}")
            val result = importer.import(input)
            val actual = goldenJson.encodeToString(ImportResult.serializer(), result) + "\n"
            val expectedFile = caseDir.resolve("expected.json")
            if (update || !Files.exists(expectedFile)) {
                Files.writeString(expectedFile, actual)
            } else {
                assertEquals(Files.readString(expectedFile), actual, "golden mismatch for $cat/${caseDir.name}; run UPDATE_GOLDEN=1 and review")
            }
        }
    }

    @org.junit.jupiter.api.Test
    fun `corpus is not empty`() {
        kotlin.test.assertTrue(cases().size >= 15, "expected the conformance corpus to contain at least 15 cases, found ${cases().size}")
    }
}
