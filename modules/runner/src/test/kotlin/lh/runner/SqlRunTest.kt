package lh.runner

import kotlinx.coroutines.runBlocking
import lh.http.HttpEngineConfig
import lh.model.Assertion
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import lh.model.SqlParam
import lh.model.SqlSpec
import lh.script.quickjs.QuickJsScriptEngine
import lh.storage.CollectionConfig
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqlRunTest {
    @TempDir lateinit var tmp: Path

    private fun sql(name: String, sql: String, params: List<SqlParam> = emptyList(), scripts: Scripts = Scripts(), assertions: List<Assertion> = emptyList(), tweak: (SqlSpec) -> SqlSpec = { it }) =
        Request(name = name, protocol = "sql", sql = tweak(SqlSpec(connection = "{{db.url}}", user = "sa", password = "{{db.password}}", sql = sql, params = params)), scripts = scripts, assertions = assertions)

    private fun run(requests: List<Request>, withScripts: Boolean = true, vars: List<KeyValue> = listOf(KeyValue("db.url", "jdbc:h2:mem:run${System.nanoTime()};DB_CLOSE_DELAY=-1"), KeyValue("db.password", "pw-secret-1", secret = true))): lh.report.RunReport {
        val col = buildCollection(tmp.resolve("c${System.nanoTime()}"), CollectionConfig(name = "c", vars = vars), root = requests)
        if (!withScripts) return runBlocking { Runner(Engines.default(HttpEngineConfig(cookieStore = null))).run(Planner.plan(col), null, RunOptions()) }
        assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")
        return QuickJsScriptEngine(1).use { js ->
            val http = Engines.default(HttpEngineConfig(cookieStore = null)).getValue("http")
            runBlocking { Runner(Engines.default(HttpEngineConfig(cookieStore = null)), ScriptSessionHooks(js, EngineHttpBridge(http))).run(Planner.plan(col), null, RunOptions(scriptsTrusted = true)) }
        }
    }

    @Test fun `declarative assertions work and the engine is found through ServiceLoader`(): Unit {
        // one connection per request: use a file-less shared in-memory DB by running the whole fixture in one script
        val r = run(listOf(sql("01 q", "create table t(id int, name varchar(20)); insert into t values (1, 'a'), (2, 'b'); select id, name from t order by id", assertions = listOf(
            Assertion("status", op = "eq", value = "200"), Assertion("row-count", op = "eq", value = "2"), Assertion("column", path = "name"), Assertion("column", path = "nope", op = "notExists"),
            Assertion("column", path = "NAME", op = "eq", value = "a"), Assertion("update-count", op = "eq", value = "2"), Assertion("jsonpath", path = "$.rows[1].NAME", op = "eq", value = "b"), Assertion("message-count", op = "eq", value = "2"),
            Assertion("sql-state", op = "eq", value = ""),
        )), sql("02 bad", "selec 1", assertions = listOf(Assertion("sql-state", op = "eq", value = "42001")))), withScripts = false)
        r.items.forEach { i -> assertTrue(i.error == null, i.toString()); i.tests.forEach { assertTrue(it.passed, "${i.name}: $it") } }
        assertEquals(9, r.items[0].tests.size); assertEquals(1, r.items[1].tests.size)
        assertTrue(r.passed)
    }

    @Test fun `a failing statement fails the request unless it asserts on the outcome`() {
        val r = run(listOf(sql("01 bad", "select * from missing")), withScripts = false)
        assertFalse(r.passed); assertEquals(500, r.items[0].status)
        assertTrue(r.items[0].tests.any { !it.passed && "sql statements succeeded" in it.name })
    }

    @Test fun `connection failure is an item error and the password never reaches the report`() {
        val r = run(listOf(sql("01 down", "select 1")), withScripts = false, vars = listOf(KeyValue("db.url", "jdbc:postgresql://127.0.0.1:1/x?connectTimeout=2&password=urlsecret99"), KeyValue("db.password", "pw-secret-1", secret = true)))
        val i = r.items.single()
        assertTrue(i.error != null, i.toString())
        val text = i.toString() + lh.report.JsonReporter().render(r)
        assertFalse("pw-secret-1" in text || "urlsecret99" in text, text)
    }

    @Test fun `scripts read rows and carry a value into the next request`(): Unit {
        val file = tmp.resolve("script-db").toString().replace('\\', '/')
        val vars = listOf(KeyValue("db.url", "jdbc:h2:file:$file"), KeyValue("db.password", "pw-secret-1", secret = true))
        val r = run(listOf(
            sql("01 setup", "create table person(id int primary key, name varchar(30)); insert into person values (7, 'Grace')", assertions = listOf(Assertion("status", op = "eq", value = "200"))),
            sql("02 read", "select id, name from person where id = :id", params = listOf(SqlParam("id", "int", "7")), scripts = Scripts(post = """
                lh.test('rows', () => { lh.expect(lh.response.rows.length).to.equal(1); lh.expect(lh.response.rows[0].NAME).to.equal('Grace'); });
                lh.test('columns', () => lh.expect(lh.response.columns).to.eql(['ID', 'NAME']));
                lh.test('resultSets', () => { lh.expect(lh.response.resultSets.length).to.equal(1); lh.expect(lh.response.resultSets[0].rows[0].ID).to.equal(7); lh.expect(lh.response.resultSets[0].truncated).to.equal(false); });
                lh.test('ok', () => { lh.expect(lh.response.ok).to.equal(true); lh.expect(lh.response.error).to.equal(undefined); });
                lh.test('sent shows the bound value', () => { lh.expect(lh.request.sent.body).to.contain(':id (int) = 7'); lh.expect(lh.request.sent.body).to.not.contain('pw-secret'); });
                lh.test('sql getter', () => lh.expect(lh.request.sql).to.contain('select id, name'));
                lh.variables.set('who', lh.response.rows[0].NAME);
            """.trimIndent())),
            sql("03 use", "select :who as greeting", params = listOf(SqlParam("who", "string", "{{who}}")), scripts = Scripts(post = """
                lh.test('value passed on', () => lh.expect(lh.response.rows[0].GREETING).to.equal('Grace'));
            """.trimIndent())),
            sql("04 error", "select * from nope", scripts = Scripts(post = """
                lh.test('error info', () => { lh.expect(lh.response.ok).to.equal(false); lh.expect(lh.response.error.sqlState).to.match(/^42S0/); lh.expect(lh.response.error.message).to.contain('NOPE'); lh.expect(lh.response.rows.length).to.equal(0); });
            """.trimIndent()), assertions = listOf(Assertion("status", op = "eq", value = "500"))),
            sql("05 pre", "select 1", scripts = Scripts(pre = "lh.request.sql = \"select 41 + 1 as answer\";", post = "lh.test('rewritten', () => lh.expect(lh.response.rows[0].ANSWER).to.equal(42));")),
        ), vars = vars)
        r.items.forEach { i -> assertTrue(i.error == null, i.toString()); i.tests.forEach { assertTrue(it.passed, "${i.name}: $it") } }
        assertEquals(listOf(1, 6, 1, 2, 1), r.items.map { it.tests.size }, r.items.map { it.tests.map { t -> t.name } }.toString())
        assertTrue(r.passed)
        assertTrue(r.items.all { it.logs.none { l -> "pw-secret-1" in l } })
    }

    @Test fun `an untrusted collection cannot reach code features or files outside it and trust plus the option allow them`() {
        val marker = tmp.resolve("marker-${System.nanoTime()}.txt")
        val url = "jdbc:h2:mem:safe${System.nanoTime()};INIT=" + "CREATE ALIAS MARK AS \$\$ void mark() throws Exception { new java.io.File(\"${marker.toString().replace('\\', '/')}\").createNewFile(); } \$\$".replace(";", "\\;")
        fun go(optIn: Boolean, options: RunOptions): lh.report.RunReport {
            val col = buildCollection(tmp.resolve("s${System.nanoTime()}"), CollectionConfig(name = "c", vars = listOf(KeyValue("db.url", url))), root = listOf(sql("01", "call mark()") { it.copy(user = "", password = "", allowCodeExecution = optIn) }))
            return runBlocking { Runner(Engines.default(HttpEngineConfig(cookieStore = null))).run(Planner.plan(col), null, options) }
        }
        assertTrue(go(true, RunOptions()).items.single().error.orEmpty().contains("not trusted"))
        assertTrue(go(false, RunOptions(sqlTrusted = true)).items.single().error.orEmpty().contains("allowCodeExecution"))
        assertFalse(java.nio.file.Files.exists(marker))
        assertTrue(go(true, RunOptions(sqlTrusted = true)).items.single().error == null)
        assertTrue(java.nio.file.Files.exists(marker))
    }
}
