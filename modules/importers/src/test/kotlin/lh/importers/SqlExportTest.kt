package lh.importers

import lh.model.KeyValue
import lh.model.Request
import lh.model.SqlSpec
import kotlin.test.Test
import kotlin.test.assertFalse

/** SQL requests have no HTTP form: every exporter skips or flattens them with a warning and never leaks the password. */
class SqlExportTest {
    private val sql = Request(name = "q", protocol = "sql", sql = SqlSpec(connection = "jdbc:postgresql://db/shop", user = "app", password = "hunter2-pw", sql = "select 1"))
    private val collection = ImportedCollection("Db", ImportedFolder("Db", items = listOf(ImportedRequest(sql)), vars = listOf(KeyValue("a", "b"))))

    @Test
    fun everyExporterHandlesASqlRequestWithoutFailingOrLeakingThePassword() {
        val outputs = listOf(
            "postman" to PostmanExporter.export(collection).text,
            "insomnia" to InsomniaExporter.export(collection).text,
            "har" to HarExporter.export(collection).text,
            "curl" to CurlExporter.export(sql).text,
        )
        outputs.forEach { (n, text) -> assertFalse("hunter2-pw" in text, "$n leaked the password") }
    }
}
