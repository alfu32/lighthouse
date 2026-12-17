package lh.storage

import lh.model.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-SQL-07: connection and option defaults per collection or folder: file format and resolution. */
class SqlInheritanceTest {
    private val repo = CollectionRepository()
    private fun tempDir(): Path = Files.createTempDirectory("lh-sql-inherit")
    private fun req(tweak: (SqlSpec) -> SqlSpec = { it }) = Request(name = "q", protocol = "sql", sql = tweak(SqlSpec(sql = "select 1")))
    private val coll = SqlDefaults(connection = "{{db.url}}", user = "{{db.user}}", password = "{{db.password}}", maxRows = 500, timeoutSeconds = 10, readOnly = true,
        transaction = "rollback", fetchSize = 50, stopOnError = false, schema = "public", catalog = "shop", properties = listOf(KeyValue("ApplicationName", "lh"), KeyValue("a", "coll")))

    @Test fun `collection, folder and nested folder defaults round trip and nothing is written when unset`() {
        val root = tempDir()
        try {
            repo.create(root, "c")
            assertFalse("sql" in Files.readString(root.resolve(Layout.COLLECTION_FILE)), "no sql block when unset")
            repo.saveConfig(root, repo.load(root).config.copy(sql = coll))
            repo.createFolder(root, "A", FolderMeta(name = "A", sql = SqlDefaults(connection = "{{a.url}}")))
            repo.createFolder(root, "A/B", FolderMeta(name = "B", sql = SqlDefaults(user = "bob", maxRows = 7)))
            repo.createFolder(root, "Plain", FolderMeta(name = "Plain"))
            val loaded = repo.load(root)
            assertEquals(coll, loaded.config.sql)
            assertEquals(SqlDefaults(connection = "{{a.url}}"), (loaded.find("A") as FolderItem).meta.sql)
            assertEquals(SqlDefaults(user = "bob", maxRows = 7), (loaded.find("A/B") as FolderItem).meta.sql)
            assertNull((loaded.find("Plain") as FolderItem).meta.sql)
            val text = Files.readString(root.resolve("A/B/${Layout.FOLDER_FILE}"))
            assertTrue("user: bob" in text && "maxRows: 7" in text && "connection" !in text && "password" !in text && "null" !in text, text)
            assertFalse("sql" in Files.readString(root.resolve("Plain/${Layout.FOLDER_FILE}")))
        } finally { root.toFile().deleteRecursively() }
    }

    @Test fun `request files from before still read, explicit values stay explicit and new requests write only what was set`() {
        val old = LhYaml.decodeRequest("format: 1\nname: Old\nprotocol: sql\nsql:\n  connection: \"{{db.url}}\"\n  sql: select 1\n  maxRows: 1000\n  readOnly: false\n")
        assertEquals(1000, old.sql!!.maxRows); assertEquals(false, old.sql!!.readOnly)
        assertNull(old.sql!!.timeoutSeconds); assertNull(old.sql!!.stopOnError)
        // an old file without any option: all inherit
        val bare = LhYaml.decodeRequest("format: 1\nname: Old\nprotocol: sql\nsql:\n  connection: x\n  sql: select 1\n")
        assertNull(bare.sql!!.maxRows); assertEquals(1000, bare.sql!!.rowLimit); assertEquals(30, bare.sql!!.timeout); assertEquals("autocommit", bare.sql!!.txMode); assertTrue(bare.sql!!.stopsOnError)
        val written = LhYaml.encodeRequest(bare)
        assertFalse("maxRows" in written || "timeoutSeconds" in written || "readOnly" in written || "stopOnError" in written, written)
        // explicitly choosing the built-in default is kept in the file (it overrides inherited defaults)
        val explicit = LhYaml.encodeRequest(Request(name = "e", protocol = "sql", sql = SqlSpec(maxRows = 1000, stopOnError = true)))
        assertTrue("maxRows: 1000" in explicit && "stopOnError: true" in explicit, explicit)
    }

    private fun eff(r: Request, c: SqlDefaults?, vararg folders: Pair<String, SqlDefaults?>) =
        SqlInheritance.effective(r, CollectionConfig(name = "c", sql = c), folders.map { (p, d) -> p to FolderMeta(name = p.substringAfterLast('/'), sql = d) })

    @Test fun `connection, user and password resolve independently to the nearest non blank value`() {
        val e = eff(req { it.copy(user = "me") }, SqlDefaults(connection = "c-url", user = "c-user", password = "c-pw"),
            "A" to SqlDefaults(connection = "a-url", password = ""), "A/B" to SqlDefaults(user = "b-user", password = "   "))
        assertEquals("a-url", e.spec.connection); assertEquals(SqlOrigin.Kind.FOLDER, e.origin(SqlField.CONNECTION).kind); assertEquals("A", e.origin(SqlField.CONNECTION).path)
        assertEquals("me", e.spec.user); assertEquals(SqlOrigin.REQUEST, e.origin(SqlField.USER))
        assertEquals("c-pw", e.spec.password); assertEquals(SqlOrigin.COLLECTION, e.origin(SqlField.PASSWORD))
        assertEquals("folder A", e.origin(SqlField.CONNECTION).label)
        val inner = eff(req(), SqlDefaults(connection = "c-url"), "A" to null, "A/B" to SqlDefaults(connection = "b-url"))
        assertEquals("b-url", inner.spec.connection); assertEquals("A/B", inner.origin(SqlField.CONNECTION).path)
        assertEquals(SqlOrigin.NONE, inner.origin(SqlField.USER)); assertEquals("", inner.spec.user)
    }

    @Test fun `options are null for inherit, an explicit value wins even when it is the built-in default`() {
        val e = eff(req { it.copy(maxRows = 1000, readOnly = false) }, coll, "A" to SqlDefaults(maxRows = 20, timeoutSeconds = 99))
        assertEquals(1000, e.spec.maxRows); assertEquals(SqlOrigin.REQUEST, e.origin(SqlField.MAX_ROWS))
        assertEquals(false, e.spec.readOnly); assertEquals(SqlOrigin.REQUEST, e.origin(SqlField.READ_ONLY))
        assertEquals(99, e.spec.timeoutSeconds); assertEquals("A", e.origin(SqlField.TIMEOUT).path)
        assertEquals("rollback", e.spec.transaction); assertEquals(SqlOrigin.COLLECTION, e.origin(SqlField.TRANSACTION))
        assertEquals(50, e.spec.fetchSize); assertEquals(false, e.spec.stopOnError); assertEquals("public", e.spec.schema); assertEquals("shop", e.spec.catalog)
        val none = eff(req(), null)
        assertNull(none.spec.maxRows); assertEquals(1000, none.spec.rowLimit); assertEquals(SqlOrigin.NONE, none.origin(SqlField.MAX_ROWS)); assertFalse(none.anyInherited)
    }

    @Test fun `properties merge by key, the nearer wins, a disabled entry removes a key`() {
        val e = eff(req { it.copy(properties = listOf(KeyValue("own", "1"), KeyValue("b", "x", enabled = false))) }, coll,
            "A" to SqlDefaults(properties = listOf(KeyValue("a", "folder"), KeyValue("b", "keep"))))
        val m = e.spec.properties.associate { it.key to it.value }
        assertEquals(mapOf("ApplicationName" to "lh", "a" to "folder", "own" to "1"), m)
        assertEquals(SqlOrigin.COLLECTION, e.propertyOrigins["ApplicationName"]); assertEquals("A", e.propertyOrigins["a"]?.path); assertEquals(SqlOrigin.REQUEST, e.propertyOrigins["own"])
    }

    @Test fun `allowCodeExecution, statements and parameters are never inherited`() {
        val r = req { it.copy(allowCodeExecution = false, params = listOf(SqlParam("p", "int", "1"))) }
        val e = eff(r, coll)
        assertFalse(e.spec.allowCodeExecution); assertEquals("select 1", e.spec.sql); assertEquals(r.sql!!.params, e.spec.params)
        assertTrue(SqlDefaults::class.java.declaredFields.none { it.name in setOf("allowCodeExecution", "sql", "params") })
    }

    @Test fun `Inheritance resolve puts the merged spec into the effective request and leaves other protocols alone`() {
        val cfg = CollectionConfig(name = "c", sql = SqlDefaults(connection = "{{db.url}}"))
        val e = Inheritance.resolve(cfg, listOf("F" to FolderMeta(name = "F", sql = SqlDefaults(user = "u"))), "F/q.req.yaml", req())
        assertEquals("{{db.url}}", e.request.sql!!.connection); assertEquals("u", e.request.sql!!.user); assertEquals("F", e.sql!!.origin(SqlField.USER).path)
        val http = Inheritance.resolve(cfg, emptyList(), "h.req.yaml", Request(name = "h", http = HttpSpec(url = "x")))
        assertNull(http.sql)
    }

    @Test fun `an explicit fetch size of 0 overrides an inherited one`() {
        val e = eff(req { it.copy(fetchSize = 0) }, coll)
        assertEquals(0, e.spec.fetchSize); assertEquals(SqlOrigin.REQUEST, e.origin(SqlField.FETCH_SIZE))
        assertEquals(50, eff(req(), coll).spec.fetchSize)
        assertTrue("fetchSize: 0" in LhYaml.encodeRequest(req { it.copy(fetchSize = 0) }))
    }
}
