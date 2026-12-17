package lh.app.proto.sql

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import lh.app.newController
import lh.app.tempDir
import lh.app.vm.ResponseState
import lh.model.Request
import lh.model.SqlParam
import lh.model.SqlSpec
import lh.sql.SqlColumn
import lh.sql.SqlFlavor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The SQL editor's logic without a window: parameters, run selection, copy formats, schema completion and a real send through the controller against H2. */
class SqlVmTest {
    private val cols = listOf(SqlColumn("id", "INTEGER", "number"), SqlColumn("name", "VARCHAR", "text"), SqlColumn("blob", "BLOB", "binary"))
    private val rows = listOf(
        listOf(JsonPrimitive(1), JsonPrimitive("Ada, \"the\" first"), JsonPrimitive("AAEC")),
        listOf(JsonPrimitive(2), JsonNull, JsonNull),
    )

    @Test
    fun parametersFollowTheSqlAndKeepTheirValues() {
        val first = SqlParamSync.sync("select * from t where a = :a and b = :b", emptyList())
        assertEquals(listOf("a", "b"), first.map { it.name })
        val edited = first.map { if (it.name == "a") it.copy(value = "42", type = "int") else it }
        val next = SqlParamSync.sync("select * from t where a = :a and b = :b and c = :c", edited)
        assertEquals(listOf("a", "b", "c"), next.map { it.name })
        assertEquals("42", next[0].value)
        assertEquals(setOf("b"), SqlParamSync.unused("select :a, :c", next.filter { it.name != "c" } + SqlParam("b")).filter { it == "b" }.toSet())
        assertEquals(listOf("1", "2"), SqlParamSync.sync("select ?, ?", emptyList()).map { it.name })
        assertEquals(emptyList(), SqlParamSync.sync("select ':notaparam', 1::int", emptyList(), SqlFlavor.POSTGRES))
    }

    @Test
    fun theStatementUnderTheCaretIsChosen() {
        val sql = "select 1;\nselect 2;\n\nselect 3"
        assertEquals("select 1", SqlSelection.statementAt(sql, 0, 3)?.text)
        assertEquals("select 2", SqlSelection.statementAt(sql, 1, 8)?.text)
        assertEquals("select 3", SqlSelection.statementAt(sql, 3, 2)?.text)
        assertNull(SqlSelection.statementAt("  ", 0, 0))
        assertEquals(1 to 2, SqlSelection.position("ab\ncde", 5))
    }

    @Test
    fun resultsCopyAsTsvCsvJsonMarkdownAndInserts() {
        assertEquals("id\tname\tblob\n1\tAda, \"the\" first\t<3 bytes>\n2\t\t\n", SqlExport.format(SqlExport.Format.TSV, cols, rows))
        assertEquals("id,name,blob\n1,\"Ada, \"\"the\"\" first\",<3 bytes>\n2,,\n", SqlExport.format(SqlExport.Format.CSV, cols, rows))
        val json = SqlExport.format(SqlExport.Format.JSON, cols, rows)
        assertTrue("\"name\": null" in json && "\"id\": 1" in json, json)
        val md = SqlExport.format(SqlExport.Format.MARKDOWN, cols, rows)
        assertTrue(md.startsWith("| id | name | blob |\n| ---: | --- | --- |"), md)
        assertTrue("| 2 | NULL | NULL |" in md, md)
        val ins = SqlExport.format(SqlExport.Format.INSERTS, cols, rows, table = "people")
        assertEquals("INSERT INTO people (\"id\", \"name\", \"blob\") VALUES (1, 'Ada, \"the\" first', X'000102');\n" +
            "INSERT INTO people (\"id\", \"name\", \"blob\") VALUES (2, NULL, NULL);\n", ins)
    }

    @Test
    fun completionOffersKeywordsAndWithASchemaTablesAndColumns() {
        val schema = SqlSchemaInfo(listOf(
            SqlTable("PUBLIC", "ORDERS", "TABLE", listOf("ID" to "INTEGER", "TOTAL" to "DECIMAL")),
            SqlTable("PUBLIC", "CUSTOMERS", "TABLE", listOf("ID" to "INTEGER", "EMAIL" to "VARCHAR")),
        ))
        val kw = SqlCompletions.complete("sel", 3, null).map { it.label }
        assertTrue("SELECT" in kw && "ORDERS" !in kw)
        val tables = SqlCompletions.complete("select * from ord", 17, schema).map { it.label }
        assertEquals("ORDERS", tables.first())
        val text = "select o.t from orders o join customers c on c.id = o.id"
        val members = SqlCompletions.complete(text, 10, schema).map { it.label }
        assertEquals(listOf("TOTAL"), members)
        val cm = SqlCompletions.complete("select c. from customers c", 9, schema).map { it.label }
        assertEquals(setOf("ID", "EMAIL"), cm.toSet())
        assertEquals(listOf("ORDERS", "CUSTOMERS"), SqlCompletions.complete("select * from PUBLIC.", 21, schema).map { it.label }.let { it })
    }

    @Test
    fun sendsThroughTheControllerRunsOnlyTheSelectionAndReadsTheSchema() {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val url = "jdbc:h2:mem:vmtest_${System.nanoTime()};DB_CLOSE_DELAY=-1"
        val tab = c.newRequest(null, Request(name = "q", protocol = "sql", sql = SqlSpec(connection = url, sql = "create table people(id int primary key, name varchar(20)); insert into people values (1,'Ada'),(2,'Grace'); select * from people where id = :id",
            params = listOf(SqlParam("id", "int", "2")))))
        fun await(): ResponseState.Done {
            val end = System.currentTimeMillis() + 30_000
            while (System.currentTimeMillis() < end) { (tab.response.value as? ResponseState.Done)?.let { return it }; if (tab.response.value is ResponseState.Failed) error((tab.response.value as ResponseState.Failed).message); Thread.sleep(25) }
            error("timed out")
        }
        c.send(tab)
        val done = await()
        val res = lh.sql.SqlResult.parse(String(done.view.bodyBytes))
        assertTrue(res.ok, res.toString())
        assertEquals(listOf("Grace"), res.resultSets.single().rows.map { (it[1] as JsonPrimitive).content })

        // run selection: only the chosen text is sent and the saved draft keeps the whole script
        tab.setResponse(ResponseState.Idle)
        tab.sendTransform = { r -> r.copy(sql = r.sql!!.copy(sql = "select count(*) as n from people")) }
        c.send(tab)
        val second = lh.sql.SqlResult.parse(String(await().view.bodyBytes))
        assertTrue(second.ok, second.toString())
        assertEquals("2", (second.resultSets.single().rows.single().single() as JsonPrimitive).content)
        assertTrue(tab.draft.sql!!.sql.startsWith("create table"))
        assertNull(tab.sendTransform)

        val schema = SqlSchemaCache.load(url, "", "")
        val t = schema.tables.single { it.name.equals("people", true) }
        assertEquals(listOf("ID", "NAME"), t.columns.map { it.first })
        assertIs<SqlSchemaInfo>(SqlSchemaCache.get(url))
    }

    @Test
    fun anUntrustedCollectionAsksBeforeOpeningAFileOutsideItAndDoesNothingWhenDeclined() {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val c = newController(home)
        val root = tempDir("col-")
        c.workspace.createCollection(root, "Db")
        val outside = tempDir("outside-").resolve("o.db")
        val item = c.workspace.repo.createRequest(root, "", Request(name = "q", protocol = "sql", sql = SqlSpec(connection = "jdbc:sqlite:" + outside.toString().replace('\\', '/'), sql = "select 1")))
        c.workspace.reload(root)
        var asked = 0; var answer = false
        c.trustPrompt = { _, _ -> asked++; answer }
        val tab = c.openRequest(root, item.path, preview = false)!!
        fun await(): ResponseState {
            val end = System.currentTimeMillis() + 30_000
            while (System.currentTimeMillis() < end) { tab.response.value.let { if (it is ResponseState.Done || it is ResponseState.Failed) return it }; Thread.sleep(25) }
            error("timed out")
        }
        c.send(tab)
        val declined = await()
        assertEquals(1, asked)
        assertTrue(declined is ResponseState.Failed && "outside the collection folder" in declined.message, declined.toString())
        assertTrue(!java.nio.file.Files.exists(outside), "the database file was created although trust was declined")
        assertTrue(!c.isTrusted(root))

        answer = true; tab.setResponse(ResponseState.Idle)
        c.send(tab)
        assertIs<ResponseState.Done>(await())
        assertEquals(2, asked)
        assertTrue(c.isTrusted(root) && java.nio.file.Files.exists(outside))

        // a request that stays inside the folder (or in memory) never asks
        asked = 0
        val mem = c.workspace.repo.createRequest(root, "", Request(name = "m", protocol = "sql", sql = SqlSpec(connection = "jdbc:h2:mem:vm_trust", sql = "select 1")))
        c.workspace.reload(root)
        val t2 = c.openRequest(root, mem.path, preview = false)!!
        c.revokeTrust(root); c.send(t2)
        val end = System.currentTimeMillis() + 30_000
        while (t2.response.value !is ResponseState.Done && System.currentTimeMillis() < end) Thread.sleep(25)
        assertEquals(0, asked)
    }

    @Test
    fun theTabIsRestoredAndTheHistoryKeepsTheSqlEntryWithoutTheSecret() {
        val home = tempDir(); System.setProperty("lh.home", home.toString())
        val root = tempDir("col-")
        val c1 = newController(home)
        c1.workspace.createCollection(root, "Db")
        c1.workspace.repo.saveConfig(root, c1.workspace.collection(root)!!.loaded.config.copy(vars = listOf(lh.model.KeyValue("db.url", "jdbc:h2:mem:restore1"), lh.model.KeyValue("db.password", "pw-hist-secret-77", secret = true))))
        val item = c1.workspace.repo.createRequest(root, "", Request(name = "Restore me", protocol = "sql", sql = SqlSpec(connection = "{{db.url}}", password = "{{db.password}}", sql = "select 1 as one")))
        c1.workspace.reload(root)
        val tab = c1.openRequest(root, item.path, preview = false)!!
        c1.send(tab)
        val end = System.currentTimeMillis() + 30_000
        while (tab.response.value !is ResponseState.Done && System.currentTimeMillis() < end) Thread.sleep(25)
        assertIs<ResponseState.Done>(tab.response.value)
        val until = System.currentTimeMillis() + 10_000
        while (c1.history.entriesOf(root).isEmpty() && System.currentTimeMillis() < until) Thread.sleep(25)
        c1.persistSession()

        val c2 = newController(home)
        c2.restoreSession()
        val restored = c2.tabs.value.single()
        assertEquals("sql", restored.draft.protocol)
        assertEquals("{{db.url}}", restored.draft.sql!!.connection)
        val entries = c2.history.entriesOf(root)
        assertEquals(listOf("SQL"), entries.map { it.badge })
        assertEquals("{{db.url}}", entries.single().address)
        assertEquals("SQL", lh.app.proto.Protocols.badge(restored.draft))
        val all = root.resolve(".lighthouse").toFile().walkTopDown().filter { it.isFile }.joinToString("") { it.readText() }
        assertTrue("pw-hist-secret-77" !in all && "pw-hist-secret-77" !in home.toFile().walkTopDown().filter { it.isFile }.joinToString("") { it.readText() }, "the password reached a stored file")

        // the variables manager's "used but defined nowhere" sees the SQL request's references
        val t3 = c2.newRequest(root, Request(name = "u", protocol = "sql", sql = SqlSpec(connection = "{{nowhere.url}}", user = "{{nowhere.user}}", password = "{{nowhere.pw}}", sql = "select {{nowhere.col}} from t where a = :a",
            params = listOf(SqlParam("a", "string", "{{nowhere.param}}")))))
        assertEquals(setOf("nowhere.url", "nowhere.user", "nowhere.pw", "nowhere.col", "nowhere.param"), c2.prepare(t3).unresolved)
    }

    @Test
    fun theStatusLineShowsTheSqlStateOrACleanedMessage() {
        fun err(msg: String, state: String? = null, code: Int? = null, line: Int? = null) = lh.sql.SqlError(msg, state, code, 0, line)
        assertEquals("42S02: Table \"NOPE\" not found (this database is empty)  (line 3)",
            SqlResponsePanel.errorLine(err("Table \"NOPE\" not found (this database is empty); SQL statement:\nselect * from nope [42102-252]", "42S02", 42102, 3)))
        assertEquals("no such column: totl (code 1)  (line 3)", SqlResponsePanel.errorLine(err("[SQLITE_ERROR] SQL error or missing database (no such column: totl)", null, 1, 3)))
        assertEquals("connection refused", SqlResponsePanel.errorLine(err("connection refused")))
    }
}
