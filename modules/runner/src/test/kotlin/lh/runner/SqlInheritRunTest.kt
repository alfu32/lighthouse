package lh.runner

import kotlinx.coroutines.runBlocking
import lh.http.HttpEngineConfig
import lh.model.Assertion
import lh.model.KeyValue
import lh.model.Request
import lh.model.SqlDefaults
import lh.model.SqlSpec
import lh.storage.CollectionConfig
import lh.storage.FolderMeta
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Connection per collection or folder (FR-SQL-07), end to end through the runner. */
class SqlInheritRunTest {
    @TempDir lateinit var tmp: Path

    private val n = System.nanoTime()
    private val url1 = "jdbc:h2:mem:inh1_$n;DB_CLOSE_DELAY=-1"
    private val url2 = "jdbc:h2:mem:inh2_$n;DB_CLOSE_DELAY=-1"
    private fun q(name: String, text: String, vararg a: Assertion, tweak: (SqlSpec) -> SqlSpec = { it }) =
        Request(name = name, protocol = "sql", sql = tweak(SqlSpec(sql = text)), assertions = a.toList())
    private fun exec(col: lh.storage.LoadedCollection, o: RunOptions = RunOptions()) =
        runBlocking { Runner(Engines.default(HttpEngineConfig(cookieStore = null))).run(Planner.plan(col), null, o) }

    @Test fun `requests with only sql run on the collection's connection, a folder and a request override it`() {
        val cfg = CollectionConfig(
            name = "c", vars = listOf(KeyValue("db.url", url1), KeyValue("db2.url", url2), KeyValue("db.password", "pw-inh-1", secret = true)),
            sql = SqlDefaults(connection = "{{db.url}}", user = "sa", password = "{{db.password}}", maxRows = 2),
        )
        // the wrong-user folder may run first: make sure the database already exists with the right credentials
        java.sql.DriverManager.getConnection(url1, "sa", "pw-inh-1").use { }
        java.sql.DriverManager.getConnection(url2, "sa", "pw-inh-1").use { it.createStatement().execute("create table b(id int)") }
        val col = buildCollection(
            tmp.resolve("a"), cfg,
            root = listOf(
                q("01 setup", "create table a(id int); insert into a values (1),(2),(3); create table everywhere(id int)", Assertion("status", op = "eq", value = "200")),
                q("02 count", "select id from a order by id", Assertion("row-count", op = "eq", value = "2")),                      // collection maxRows = 2
                q("03 own limit", "select id from a order by id", Assertion("row-count", op = "eq", value = "3")) { it.copy(maxRows = 1000) }, // explicit value wins even when it equals the built-in default
                q("04 own connection", "select 'ok' as v", Assertion("column", path = "V")) { it.copy(connection = "{{db2.url}}") },
            ),
            folders = mapOf(
                "Other" to (FolderMeta(name = "Other", sql = SqlDefaults(connection = "{{db2.url}}")) to listOf(
                    q("01 sees b", "select count(*) as c from b", Assertion("status", op = "eq", value = "200")),       // folder connection, user and password from the collection
                )),
                "Wrong" to (FolderMeta(name = "Wrong", sql = SqlDefaults(user = "nobody")) to listOf(q("01 bad user", "select 1"))),
            ),
        )
        val r = exec(col)
        val byName = r.items.associateBy { it.name }
        listOf("01 setup", "02 count", "03 own limit", "04 own connection", "01 sees b").forEach { nm ->
            val i = byName.getValue(nm); assertTrue(i.error == null, "$nm: $i"); i.tests.forEach { t -> assertTrue(t.passed, "$nm: $t") }
        }
        assertTrue(byName.getValue("01 bad user").error != null, "the folder's user overrides the collection's")
        assertFalse(r.toString().contains("pw-inh-1") || lh.report.JsonReporter().render(r).contains("pw-inh-1"))
    }

    @Test fun `inherited values resolve in the request's variable scope`() {
        val cfg = CollectionConfig(name = "c", vars = listOf(KeyValue("db.url", url1)), sql = SqlDefaults(connection = "{{db.url}}", user = "sa"))
        val col = buildCollection(
            tmp.resolve("b"), cfg,
            root = listOf(q("01 root", "create table r(id int); select 1", Assertion("status", op = "eq", value = "200"))),
            folders = mapOf("F" to (FolderMeta(name = "F", vars = listOf(KeyValue("db.url", url2))) to listOf(
                q("01 in folder", "select count(*) from r", Assertion("status", op = "eq", value = "500")),   // folder variable points at the other database, which has no table r
            ))),
        )
        val r = exec(col)
        assertTrue(r.items.all { it.error == null && it.tests.all { t -> t.passed } }, r.items.toString())
    }

    @Test fun `no connection anywhere gives the clear error that names the Database tab`() {
        val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c"), root = listOf(q("01", "select 1")))
        val err = exec(col).items.single().error.orEmpty()
        assertTrue("no connection" in err && "Database tab" in err, err)
    }

    @Test fun `trust still applies to an inherited connection to a file outside the collection`() {
        val outside = Files.createTempDirectory("lh-outside").resolve("secret.db")
        val outUrl = "jdbc:sqlite:" + outside.toString().replace('\\', '/')
        try {
            fun build(name: String, url: String) = buildCollection(tmp.resolve(name), CollectionConfig(name = "c", sql = SqlDefaults(connection = url)), root = listOf(q("01", "create table t(a int); select 1")))
            val untrusted = exec(build("u", outUrl)).items.single()
            assertTrue(untrusted.error.orEmpty().contains("needs a trusted collection"), untrusted.toString())
            assertFalse(Files.exists(outside), "nothing was created")
            val trusted = exec(build("t", outUrl), RunOptions(sqlTrusted = true)).items.single()
            assertTrue(trusted.error == null, trusted.toString())
            assertTrue(Files.exists(outside))
            // a file inside the collection needs no trust, also as a folder default
            val dir2 = tmp.resolve("in2")
            val inside = "jdbc:sqlite:${dir2.toString().replace('\\', '/')}/data.db"
            val col2 = buildCollection(dir2, CollectionConfig(name = "c"), folders = mapOf("D" to (FolderMeta(sql = SqlDefaults(connection = inside)) to listOf(q("01", "select 1")))))
            assertTrue(exec(col2).items.single().error == null)
        } finally { outside.parent.toFile().deleteRecursively() }
    }
}
