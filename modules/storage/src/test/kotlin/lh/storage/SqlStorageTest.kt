package lh.storage

import lh.model.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** SQL requests: YAML round trip, minimal files, address, search and no driver paths anywhere in the format. */
class SqlStorageTest {
    private val repo = CollectionRepository()
    private fun tempDir(): Path = Files.createTempDirectory("lh-sql-storage")

    private val full = Request(name = "Orders", protocol = "sql", sql = SqlSpec(
        connection = "{{shop.url}}", user = "{{shop.user}}", password = "{{shop.password}}",
        sql = "select * from orders\nwhere id = :id and note = ?;\n-- done",
        params = listOf(SqlParam("id", "long", "{{orderId}}"), SqlParam("1", "string", "x"), SqlParam("off", "null", enabled = false)),
        maxRows = 50, timeoutSeconds = 5, readOnly = true, transaction = "rollback", fetchSize = 20, stopOnError = false, schema = "public", catalog = "shop",
        properties = listOf(KeyValue("ApplicationName", "lh")),
    ), assertions = listOf(Assertion("row-count", op = "gte", value = "1")), scripts = Scripts(post = "lh.test('x', () => {})"))

    @Test fun `round trip through a yaml file`() {
        val root = tempDir(); repo.create(root, "c")
        try {
            val path = repo.createRequest(root, "", full).path
            assertEquals(full, repo.loadRequest(root, path))
            val minimal = Request(name = "Min", protocol = "sql", sql = SqlSpec(connection = "jdbc:sqlite::memory:", sql = "select 1"))
            val p2 = repo.createRequest(root, "", minimal).path
            assertEquals(minimal, repo.loadRequest(root, p2))
            val text = Files.readString(root.resolve(p2))
            assertFalse("maxRows" in text || "timeoutSeconds" in text || "transaction" in text, "defaults are not written:\n$text")
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `address, spec presence and no headers`() {
        assertEquals("{{shop.url}}", ProtocolInheritance.url(full))
        assertTrue(ProtocolInheritance.hasSpec(full)); assertFalse(ProtocolInheritance.hasSpec(full.copy(sql = null)))
        assertFalse(ProtocolInheritance.supportsHeaders("sql"))
    }

    @Test fun `search finds a request by connection and by sql text`() {
        val root = tempDir(); repo.create(root, "c")
        try {
            repo.createRequest(root, "", full)
            val idx = SearchIndex(); idx.rebuild(repo.load(root))
            assertEquals(1, idx.search("shop.url").size); assertEquals(1, idx.search("from orders").size); assertEquals(0, idx.search("zzz").size)
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `the format has no driver path`() {
        assertTrue(SqlSpec::class.java.declaredFields.none { it.name.contains("driver", true) || it.name.contains("jar", true) })
        assertTrue(SqlParam::class.java.declaredFields.none { it.name.contains("driver", true) })
    }
}
