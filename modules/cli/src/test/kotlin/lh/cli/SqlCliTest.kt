package lh.cli

import lh.model.*
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SqlCliTest {
    @TempDir lateinit var tmp: Path

    private fun collection(url: String, vararg requests: Request, extraVars: List<KeyValue> = emptyList()): Path {
        val root = tmp.resolve("col"); val repo = CollectionRepository()
        repo.create(root, "sqlcol")
        repo.saveConfig(root, CollectionConfig(name = "sqlcol", vars = listOf(KeyValue("db.url", url)) + extraVars))
        requests.forEach { repo.createRequest(root, "", it) }
        return root
    }

    @Test fun `lh run executes sql requests against sqlite and reports a summary without row data`() {
        val db = tmp.resolve("col/t.db").toString().replace('\\', '/')   // inside the collection folder: no trust needed
        val root = collection("jdbc:sqlite:$db",
            Request(name = "01 setup", protocol = "sql", sql = SqlSpec(connection = "{{db.url}}", sql = "create table t(id integer, name text); insert into t values (1, 'ann-private-row'), (2, 'bob')")),
            Request(name = "02 read", protocol = "sql", sql = SqlSpec(connection = "{{db.url}}", sql = "select * from t where id > :min", params = listOf(SqlParam("min", "int", "0"))),
                assertions = listOf(Assertion("row-count", op = "eq", value = "2"), Assertion("status", op = "eq", value = "200"))))
        val out = tmp.resolve("rep")
        val r = captureCli("run", root.toString(), "-r", "console", "-r", "json", "-r", "junit", "-o", out.toString())
        assertEquals(0, r.code, r.out + r.err)
        assertContains(r.out, "02 read")
        val json = Files.readString(out.resolve("lh-report.json"))
        assertTrue("sql: 1/1 statement(s) ok, 2 row(s)" in json, json)
        assertFalse("ann-private-row" in json, "report must not carry row data by default")
    }

    @Test fun `a failing statement exits 1 and a missing driver is reported with the way to add it`() {
        val root = collection("jdbc:h2:mem:cli1", Request(name = "01 bad", protocol = "sql", sql = SqlSpec(connection = "{{db.url}}", sql = "selec 1")))
        assertEquals(1, captureCli("run", root.toString()).code)
        val root2 = tmp.resolve("col2"); CollectionRepository().create(root2, "c2")
        CollectionRepository().createRequest(root2, "", Request(name = "01 ora", protocol = "sql", sql = SqlSpec(connection = "jdbc:oracle:thin:@//h:1521/x", sql = "select 1 from dual")))
        val r = captureCli("run", root2.toString())
        assertEquals(1, r.code, r.out + r.err)
        assertContains(r.out + r.err, "no driver for jdbc:oracle:")
    }

    @Test fun `driver option loads a jar and a bad jar is a config error`() {
        val h2 = Path.of(Class.forName("org.h2.Driver").protectionDomain.codeSource.location.toURI())
        val root = collection("jdbc:h2:mem:cli2", Request(name = "01 ok", protocol = "sql", sql = SqlSpec(connection = "{{db.url}}", sql = "select 1")))
        assertEquals(0, captureCli("run", root.toString(), "--driver", h2.toString()).code)
        val bad = tmp.resolve("bad.jar"); Files.write(bad, byteArrayOf(1, 2, 3))
        val r = captureCli("run", root.toString(), "--driver", bad.toString())
        assertEquals(3, r.code, r.out + r.err); assertContains(r.err + r.out, "cannot load JDBC driver")
    }

    @Test fun `sql url builds urls and sql test connects without the password on the command line`() {
        assertEquals("jdbc:postgresql://h:5432/d?sslmode=require\n", captureCli("sql", "url", "postgresql", "--host", "h", "--db", "d", "--opt", "sslmode=require").out.replace("\r\n", "\n"))
        assertEquals("jdbc:oracle:thin:@//h:1521/svc\n", captureCli("sql", "url", "oracle", "--host", "h", "--db", "svc").out.replace("\r\n", "\n"))
        val db = tmp.resolve("x.db").toString().replace('\\', '/')
        val r = captureCli("sql", "test", "jdbc:sqlite:$db")
        assertEquals(0, r.code, r.out + r.err); assertContains(r.out, "SQLite")
        val bad = captureCli("sql", "test", "jdbc:oracle:thin:@//h/x")
        assertEquals(1, bad.code); assertContains(bad.err, "no driver")
        assertContains(captureCli("sql", "dialects").out, "postgresql")
        assertContains(captureCli("doctor").out + captureCli("doctor").err, "sql: bundled JDBC drivers")
    }

    @Test fun `files outside the collection and code features need --trust and the allowCodeExecution option`() {
        val outside = tmp.resolve("elsewhere"); Files.createDirectories(outside)
        val db = outside.resolve("o.db").toString().replace('\\', '/')
        val root = collection("jdbc:sqlite:$db", Request(name = "01 q", protocol = "sql", sql = SqlSpec(connection = "{{db.url}}", sql = "select 1")))
        val denied = captureCli("run", root.toString())
        assertEquals(1, denied.code, denied.out + denied.err)
        assertContains(denied.out + denied.err, "outside the collection folder")
        assertFalse(Files.exists(outside.resolve("o.db")), "the file was created although the run was refused")
        val ok = captureCli("run", root.toString(), "--trust")
        assertEquals(0, ok.code, ok.out + ok.err)

        // H2 INIT: trusted is not enough, the request must opt in
        val marker = tmp.resolve("ran.txt").toString().replace('\\', '/')
        val init = "jdbc:h2:mem:cli_init;INIT=" + "CREATE ALIAS MARK AS \$\$ void mark() throws Exception { new java.io.File(\"$marker\").createNewFile(); } \$\$".replace(";", "\\;")
        fun req(optIn: Boolean) = Request(name = "01 q", protocol = "sql", sql = SqlSpec(connection = "{{db.url}}", sql = "call mark()", allowCodeExecution = optIn))
        tmp.resolve("col").toFile().deleteRecursively()
        var r = captureCli("run", collection(init, req(false)).toString(), "--trust")
        assertEquals(1, r.code, r.out + r.err); assertContains(r.out + r.err, "allowCodeExecution")
        assertFalse(Files.exists(tmp.resolve("ran.txt")))
        tmp.resolve("col").toFile().deleteRecursively()
        r = captureCli("run", collection(init, req(true)).toString())
        assertEquals(1, r.code, r.out + r.err); assertFalse(Files.exists(tmp.resolve("ran.txt")))
        tmp.resolve("col").toFile().deleteRecursively()
        r = captureCli("run", collection(init, req(true)).toString(), "--trust")
        assertEquals(0, r.code, r.out + r.err); assertTrue(Files.exists(tmp.resolve("ran.txt")))

        // lh sql test: the same refusal unless --allow-sql-code
        val t = captureCli("sql", "test", "jdbc:h2:mem:cli_t;INIT=SET SCHEMA PUBLIC")
        assertEquals(1, t.code, t.out + t.err)
        assertEquals(0, captureCli("sql", "test", "jdbc:h2:mem:cli_t2;INIT=SET SCHEMA PUBLIC", "--allow-sql-code").code)
    }

    @Test fun `report-bodies adds the masked rows to the json report`() {
        val db = tmp.resolve("col/b.db").toString().replace('\\', '/')
        val root = collection("jdbc:sqlite:$db",
            Request(name = "01 q", protocol = "sql", sql = SqlSpec(connection = "{{db.url}}", sql = "select 'ann' as name, 'tok-row-secret-5' as token, 7 as n")), extraVars = listOf(KeyValue("apiToken", "tok-row-secret-5", secret = true)))
        val out = tmp.resolve("rep2")
        val r = captureCli("run", root.toString(), "-r", "json", "-o", out.toString(), "--report-bodies")
        assertEquals(0, r.code, r.out + r.err)
        val json = Files.readString(out.resolve("lh-report.json"))
        assertTrue("resultBody" in json && "ann" in json, json)
        assertFalse("tok-row-secret-5" in json, "a secret value in a row must be masked")
    }
}
