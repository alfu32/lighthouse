package lh.sql

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.model.KeyValue
import lh.model.SqlParam
import lh.model.SqlSpec
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqlExecutorTest {
    private val n = AtomicInteger()
    private fun mem() = "jdbc:h2:mem:t${System.nanoTime()}_${n.incrementAndGet()};DB_CLOSE_DELAY=-1"
    private fun run(sql: String, url: String = mem(), user: String = "", password: String = "", params: List<SqlParam> = emptyList(), tweak: (SqlSpec) -> SqlSpec = { it }, ctl: SqlControl = SqlControl()): SqlResult =
        SqlExecutor.run(SqlRun(tweak(SqlSpec(sql = sql, params = params)), url, user, password), ctl)

    @AfterTest fun cleanup() { SqlDrivers.clearUserJars() }

    @Test fun `ddl dml and query in one script`() {
        val r = run("""
            create table person(id int primary key auto_increment, name varchar(50), age int);
            insert into person(name, age) values ('Ann', 30), ('Bob', null);
            update person set age = 31 where name = 'Ann';
            select id, name, age from person order by id;
        """.trimIndent())
        assertTrue(r.ok, r.error.toString())
        assertEquals(listOf("ddl", "update", "update", "query"), r.statements.map { it.kind })
        assertEquals(2L, r.statements[1].updateCount)
        assertEquals(1, r.resultSets.size)
        val rs = r.resultSets[0]
        assertEquals(listOf("ID", "NAME", "AGE"), rs.columns.map { it.label })
        assertEquals(listOf("number", "text", "number"), rs.columns.map { it.kind })
        assertEquals(JsonPrimitive("Ann"), rs.rows[0][1]); assertEquals(JsonPrimitive(31), rs.rows[0][2])
        assertEquals(JsonNull, rs.rows[1][2], "NULL is JSON null")
        assertTrue(r.connection!!.product.contains("H2")); assertTrue(r.connection!!.url.startsWith("jdbc:h2:mem:"))
        val k = run("create table k(id int primary key auto_increment, v int); insert into k(v) values (5)")
        assertNotNull(k.statements[1].generatedKeys, "generated keys of an insert")
    }

    @Test fun `empty string is distinct from NULL`() {
        val r = run("select '' as e, cast(null as varchar) as n")
        assertEquals(JsonPrimitive(""), r.resultSets[0].rows[0][0]); assertEquals(JsonNull, r.resultSets[0].rows[0][1])
    }

    @Test fun `every parameter type binds`() {
        val ps = listOf(
            SqlParam("s", "string", "x'; drop table t; --"), SqlParam("i", "int", "7"), SqlParam("l", "long", "9007199254740993"), SqlParam("d", "decimal", "12345678901234567890.123456789"),
            SqlParam("b", "bool", "true"), SqlParam("dt", "date", "2024-05-17"), SqlParam("tm", "time", "13:45:10"), SqlParam("ts", "timestamp", "2024-05-17T13:45:10"),
            SqlParam("n", "null"), SqlParam("by", "bytes", java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))), SqlParam("j", "json", "{\"a\":[1,2]}"),
        )
        val r = run("select :s as s, :i as i, :l as l, :d as d, :b as b, :dt as dt, :tm as tm, :ts as ts, :n as n, :by as by", params = ps)
        assertTrue(r.ok, r.error.toString())
        val row = r.resultSets[0].rows[0]
        assertEquals("x'; drop table t; --", row[0].jsonPrimitive.content)
        assertEquals(7, row[1].jsonPrimitive.content.toInt())
        assertEquals("9007199254740993", row[2].jsonPrimitive.content, "longs beyond 2^53 are strings")
        assertEquals("12345678901234567890.123456789", row[3].jsonPrimitive.content, "wide decimals are strings")
        assertEquals("true", row[4].jsonPrimitive.content)
        assertEquals("2024-05-17", row[5].jsonPrimitive.content); assertEquals("13:45:10", row[6].jsonPrimitive.content); assertEquals("2024-05-17T13:45:10", row[7].jsonPrimitive.content)
        assertEquals(JsonNull, row[8])
        assertEquals("binary", r.resultSets[0].columns[9].kind); assertEquals("AQID", row[9].jsonPrimitive.content)
    }

    @Test fun `json value maps to parsed json`() {
        val r = run("create table j(v json); insert into j values (:j format json); select v from j", params = listOf(SqlParam("j", "string", "{\"a\":[1,2],\"b\":null}")))
        assertTrue(r.ok, r.error.toString())
        val cell = r.resultSets[0].rows[0][0]
        // H2 reports JSON columns as JSON text: parsed into a JSON object, not left as an escaped string
        assertTrue(cell is kotlinx.serialization.json.JsonObject, cell.toString())
        assertEquals(2, cell.jsonObject["a"]!!.jsonArray.size)
    }

    @Test fun `positional parameters and a repeated named parameter`() {
        val r = run("select ? + ?, :x + :x", params = listOf(SqlParam("1", "int", "1"), SqlParam("2", "int", "2"), SqlParam("x", "int", "5")).let { it }, tweak = { it })
        // mixing positional and named in one statement is an error
        assertFalse(r.ok); assertEquals("script", r.error!!.category)
        val r2 = run("select ? + ? as s", params = listOf(SqlParam("1", "int", "1"), SqlParam("2", "int", "2")))
        assertEquals(3, r2.resultSets[0].rows[0][0].jsonPrimitive.content.toInt())
        val r3 = run("select :x + :x as s", params = listOf(SqlParam("x", "int", "5")))
        assertEquals(10, r3.resultSets[0].rows[0][0].jsonPrimitive.content.toInt())
    }

    @Test fun `a missing parameter and a bad value are reported before and during execution`() {
        val missing = run("select :nope")
        assertEquals("script", missing.error!!.category); assertContains(missing.error!!.message, ":nope")
        val bad = run("select :i", params = listOf(SqlParam("i", "int", "abc")))
        assertFalse(bad.ok); assertContains(bad.error!!.message, "not a valid int")
    }

    @Test fun `maxRows truncates and flags it`() {
        val r = run("select x from system_range(1, 50)", tweak = { it.copy(maxRows = 10) })
        assertEquals(10, r.resultSets[0].rows.size); assertTrue(r.resultSets[0].truncated)
        val full = run("select x from system_range(1, 5)", tweak = { it.copy(maxRows = 10) })
        assertFalse(full.resultSets[0].truncated)
    }

    @Test fun `syntax error reports state code statement and line`() {
        val r = run("select 1;\n\nselec 2;")
        assertFalse(r.ok)
        val e = r.error!!
        assertEquals(1, e.statement); assertEquals("42001", e.sqlState); assertEquals(3, e.line)
        assertContains(e.message, "Syntax error")
        assertEquals(2, r.statements.size); assertTrue(r.statements[0].ok); assertFalse(r.statements[1].ok)
    }

    @Test fun `missing table and stopOnError false continues`() {
        val r = run("select * from nope; select 2 as two", tweak = { it.copy(stopOnError = false) })
        assertFalse(r.ok); assertEquals("42S04", r.error!!.sqlState)
        assertEquals(2, r.statements.size); assertTrue(r.statements[1].ok); assertEquals(1, r.resultSets.size)
        val stop = run("select * from nope; select 2 as two")
        assertEquals(2, stop.statements.size); assertTrue(stop.statements[1].skipped); assertEquals(0, stop.resultSets.size)
    }

    @Test fun `readOnly guard refuses writes before connecting`() {
        for (bad in listOf("delete from t", "insert into t values (1)", "drop table t", "create table x(a int)", "select 1; update t set a = 1", "with c as (select 1) delete from t", "select a into b from t", "pragma user_version = 3")) {
            val r = run(bad, url = "jdbc:h2:mem:never", tweak = { it.copy(readOnly = true) })
            assertEquals("guard", r.error?.category, bad); assertNull(r.connection, "must not connect: $bad")
        }
        for (ok in listOf("select 1", "SELECT 1; SHOW TABLES", "with c as (select 1 as a) select * from c", "explain select 1", "values (1)", "show tables")) {
            val r = run(ok, tweak = { it.copy(readOnly = true) })
            assertTrue(r.ok || r.error?.category != "guard", "$ok -> ${r.error}")
        }
    }

    @Test fun `transaction rollback leaves no changes and commit keeps them`() {
        val url = mem()
        assertTrue(run("create table t(a int)", url).ok)
        val rb = run("insert into t values (1); select count(*) from t", url, tweak = { it.copy(transaction = "rollback") })
        assertEquals(1, rb.resultSets[0].rows[0][0].jsonPrimitive.content.toInt(), "results still shown"); assertEquals("rolled back", rb.transaction)
        assertEquals(0, run("select count(*) from t", url).resultSets[0].rows[0][0].jsonPrimitive.content.toInt())
        val cm = run("insert into t values (1)", url, tweak = { it.copy(transaction = "commit") })
        assertEquals("committed", cm.transaction)
        assertEquals(1, run("select count(*) from t", url).resultSets[0].rows[0][0].jsonPrimitive.content.toInt())
        // an error in commit mode rolls everything back
        val err = run("insert into t values (2); select * from nope", url, tweak = { it.copy(transaction = "commit") })
        assertFalse(err.ok); assertContains(err.transaction, "rolled back")
        assertEquals(1, run("select count(*) from t", url).resultSets[0].rows[0][0].jsonPrimitive.content.toInt())
    }

    @Test fun `bad credentials on h2 are mapped to an authentication error and never echo the password`() {
        val file = Files.createTempDirectory("lh-sql-h2")
        try {
            val url = "jdbc:h2:file:${file.resolve("db").toString().replace('\\', '/')}"
            assertTrue(run("create table t(a int)", url, "sa", "right-pw").ok)
            val r = run("select 1", url, "sa", "wrong-pw-xyz")
            assertEquals("auth", r.error?.category, r.error.toString()); assertContains(r.error!!.message, "authentication failed")
            assertFalse("wrong-pw-xyz" in r.toJson())
        } finally { file.toFile().deleteRecursively() }
    }

    @Test fun `missing driver names the prefix and where to add it`() {
        val r = run("select 1", url = "jdbc:oracle:thin:@//h:1521/x")
        assertEquals("driver", r.error!!.category)
        assertContains(r.error!!.message, "no driver for jdbc:oracle:"); assertContains(r.error!!.message, "Preferences > Database drivers")
    }

    @Test fun `unreachable host is a network error and secrets in the url are masked`() {
        val r = run("select 1", url = "jdbc:postgresql://127.0.0.1:1/db?password=hunter2&connectTimeout=2")
        assertEquals("network", r.error?.category, r.error.toString())
        assertFalse("hunter2" in r.toJson())
        assertContains(r.error!!.message, "127.0.0.1")
    }

    @Test fun `not a jdbc url`() { assertEquals("script", run("select 1", url = "http://x").error!!.category); assertEquals("script", run("select 1", url = " ").error!!.category) }

    @Test fun `timeout interrupts a long query and cancel stops it`() {
        val sleep = "select count(*) from system_range(1, 100000000) a, system_range(1, 100000000) b"
        val t0 = System.nanoTime()
        val r = run(sleep, tweak = { it.copy(timeoutSeconds = 1) })
        assertFalse(r.ok); assertEquals("timeout", r.error!!.category, r.error.toString())
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 15_000)
        // cancel from another thread
        val ctl = SqlControl()
        val th = Thread { Thread.sleep(500); ctl.cancel() }.also { it.start() }
        val c = run(sleep, tweak = { it.copy(timeoutSeconds = 30) }, ctl = ctl)
        th.join()
        assertFalse(c.ok); assertTrue(c.error!!.category == "cancelled" || c.error!!.category == "timeout" || c.error!!.category == "statement", c.error.toString())
        assertContains(c.error!!.message.lowercase(), "cancel")
    }

    @Test fun `sqlite file database round trip with a blob and dates`() {
        val dir = Files.createTempDirectory("lh-sql-sqlite")
        try {
            val url = "jdbc:sqlite:${dir.resolve("a.db").toString().replace('\\', '/')}"
            val r = run("create table t(id integer primary key, b blob, n numeric, txt text); insert into t(b, n, txt) values (x'0102ff', 1.5, 'héllo'); select * from t", url)
            assertTrue(r.ok, r.error.toString())
            val row = r.resultSets[0].rows[0]
            assertEquals("AQL/", row[1].jsonPrimitive.content); assertEquals("héllo", row[3].jsonPrimitive.content)
            assertTrue(r.connection!!.product.contains("SQLite"))
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun `result keeps column metadata and warnings and multiple result sets`() {
        val r = run("select 1 as a; select 'x' as b, 2 as c")
        assertEquals(2, r.resultSets.size); assertEquals(listOf(0, 1), r.resultSets.map { it.statement })
        assertEquals("A", r.resultSets[0].columns[0].label)
    }

    @Test fun `sent text shows bound values and masks the password`() {
        val sent = StringBuilder()
        SqlExecutor.run(SqlRun(SqlSpec(sql = "select :a, :p", params = listOf(SqlParam("a", "int", "1"), SqlParam("p", "string", "topsecret"))), mem(), "", "topsecret"), sent = sent)
        assertContains(sent.toString(), ":a (int) = 1"); assertFalse("topsecret" in sent.toString())
    }

    @Test fun `result json round trips`() {
        val r = run("select 1 as a")
        assertEquals(r.resultSets, SqlResult.parse(r.toJson()).resultSets)
        assertEquals("1", SqlResult.parse(r.toJson()).resultSets[0].rows[0][0].jsonPrimitive.content)
    }

    @Test fun `connection properties are passed to the driver`() {
        val r = run("select 1", tweak = { it.copy(properties = listOf(KeyValue("bogus_property_does_not_fail", "1"))) })
        assertTrue(r.ok, r.error.toString())
    }
}
