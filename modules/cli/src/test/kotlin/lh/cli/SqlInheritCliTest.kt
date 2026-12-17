package lh.cli

import lh.model.*
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import lh.storage.FolderMeta

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** FR-SQL-07: `lh run` resolves the collection's and folders' Database settings the way the desktop does. */
class SqlInheritCliTest {
    @TempDir lateinit var tmp: Path

    private fun sqlReq(name: String, text: String, vararg a: Assertion) = Request(name = name, protocol = "sql", sql = SqlSpec(sql = text), assertions = a.toList())

    /** A SQLite file inside the collection (no trust needed), a Database block on the collection and a folder, requests that only hold SQL. */
    private fun build(): Path {
        val root = tmp.resolve("col"); val repo = CollectionRepository()
        repo.create(root, "inh")
        val db = root.resolve("t.db").toString().replace('\\', '/')
        repo.saveConfig(root, CollectionConfig(name = "inh", vars = listOf(KeyValue("db.url", "jdbc:sqlite:$db"), KeyValue("other.url", "jdbc:sqlite:" + root.resolve("o.db").toString().replace('\\', '/'))),
            sql = SqlDefaults(connection = "{{db.url}}", maxRows = 2)))
        // folders run before root requests: create the table up front
        java.sql.DriverManager.getConnection("jdbc:sqlite:$db").use { c -> c.createStatement().use { it.execute("create table t(id integer)"); it.execute("insert into t values (1),(2),(3)") } }
        repo.createRequest(root, "", sqlReq("02 limited", "select id from t order by id", Assertion("row-count", op = "eq", value = "2")))
        repo.createFolder(root, "Other", FolderMeta(name = "Other", sql = SqlDefaults(connection = "{{other.url}}", maxRows = 5)))
        repo.createRequest(root, "Other", sqlReq("01 own db", "create table if not exists o(id integer); delete from o; insert into o values (9); select id from o", Assertion("row-count", op = "eq", value = "1")))
        repo.createRequest(root, "Other", Request(name = "02 request wins", protocol = "sql", sql = SqlSpec(connection = "{{db.url}}", maxRows = 3, sql = "select id from t order by id"), assertions = listOf(Assertion("row-count", op = "eq", value = "3"))))
        return root
    }

    @Test fun `a collection run, a folder run and a single request run all use the inherited connection`() {
        val root = build()
        val all = captureCli("run", root.toString())
        assertEquals(0, all.code, all.out + all.err)
        val folder = captureCli("run", root.toString(), "--folder", "Other")
        assertEquals(0, folder.code, folder.out + folder.err)
        val single = captureCli("run", root.toString(), "--request", "02 limited")
        assertEquals(0, single.code, single.out + single.err)
        assertContains(single.out, "02 limited")
    }

    @Test fun `a data driven run resolves variables of the inherited connection per iteration`() {
        val root = tmp.resolve("dd"); val repo = CollectionRepository()
        repo.create(root, "dd")
        repo.saveConfig(root, CollectionConfig(name = "dd", sql = SqlDefaults(connection = "jdbc:sqlite:" + root.resolve("{{file}}.db").toString().replace('\\', '/'))))
        repo.createRequest(root, "", sqlReq("01 q", "create table if not exists t(a integer); select count(*) as n from t", Assertion("status", op = "eq", value = "200")))
        val data = tmp.resolve("rows.csv"); Files.writeString(data, "file\none\ntwo\n")
        val r = captureCli("run", root.toString(), "--data", data.toString())
        assertEquals(0, r.code, r.out + r.err)
        assertTrue(Files.exists(root.resolve("one.db")) && Files.exists(root.resolve("two.db")), "each iteration used its own value of {{file}}")
    }

    @Test fun `trust is still needed for an inherited file outside the collection and the report masks the connection`() {
        val outside = Files.createTempDirectory("lh-cli-out").resolve("x.db")
        val root = tmp.resolve("tr"); val repo = CollectionRepository()
        repo.create(root, "tr")
        repo.saveConfig(root, CollectionConfig(name = "tr", sql = SqlDefaults(connection = "jdbc:sqlite:" + outside.toString().replace('\\', '/'))))
        repo.createRequest(root, "", sqlReq("01 q", "select 1"))
        val refused = captureCli("run", root.toString())
        assertEquals(1, refused.code, refused.out + refused.err)
        assertContains(refused.out + refused.err, "trusted collection")
        assertFalse(Files.exists(outside))
        assertEquals(0, captureCli("run", root.toString(), "--trust").code)
        assertTrue(Files.exists(outside))
        outside.parent.toFile().deleteRecursively()

        // a password inherited from the collection never reaches the report
        val root2 = tmp.resolve("pw"); repo.create(root2, "pw")
        repo.saveConfig(root2, CollectionConfig(name = "pw", vars = listOf(KeyValue("p.pw", "inh-cli-secret-31", secret = true)), sql = SqlDefaults(connection = "jdbc:h2:mem:cliinh;DB_CLOSE_DELAY=-1", user = "sa", password = "{{p.pw}}")))
        repo.createRequest(root2, "", sqlReq("01 q", "select 1"))
        val out = tmp.resolve("rep")
        val ok = captureCli("run", root2.toString(), "-r", "json", "-o", out.toString(), "--secrets-file", Files.writeString(tmp.resolve("sec"), "p.pw=inh-cli-secret-31\n").toString())
        assertEquals(0, ok.code, ok.out + ok.err)
        assertFalse("inh-cli-secret-31" in Files.readString(out.resolve("lh-report.json")) + ok.out + ok.err)
    }
}

/** FR-SQL-08: `lh export --format sql` and what the other formats say about SQL requests. */
class SqlExportCliTest {
    @TempDir lateinit var tmp: Path

    private fun build(): Path {
        val root = tmp.resolve("col"); val repo = CollectionRepository()
        repo.create(root, "exp")
        repo.saveConfig(root, CollectionConfig(name = "exp", sql = SqlDefaults(connection = "{{db.url}}", password = "cli-literal-pw-5")))
        repo.createRequest(root, "", Request(name = "01 http", http = HttpSpec(url = "https://example.com")))
        repo.createFolder(root, "Reports", FolderMeta(name = "Reports"))
        repo.createRequest(root, "Reports", Request(name = "01 q", protocol = "sql", sql = SqlSpec(sql = "select 1"), docs = "Top level."))
        repo.createRequest(root, "", Request(name = "02 q", protocol = "sql", sql = SqlSpec(sql = "select 2;")))
        return root
    }

    @Test fun `sql format writes one script and counts what it left out`() {
        val root = build(); val out = tmp.resolve("out/all.sql")
        val r = captureCli("export", root.toString(), "--format", "sql", "-o", out.toString())
        assertEquals(0, r.code, r.out + r.err)
        val text = Files.readString(out)
        assertContains(text, "-- Reports / 01 q\n-- Top level.\n-- Connection: {{db.url}}\nselect 1;\n")
        assertContains(text, "select 2;\n")
        assertFalse("cli-literal-pw-5" in text)
        assertContains(r.err, "1 HTTP request was left out: an SQL script holds only SQL requests")
        assertContains(r.err, "exported 2 request(s)")
        val folder = captureCli("export", root.toString(), "--format", "sql", "--folder", "Reports")
        assertEquals(0, folder.code, folder.err); assertContains(folder.out, "-- exp / Reports"); assertFalse("select 2" in folder.out)
        assertEquals(3, captureCli("export", root.toString(), "--folder", "Reports").code)
    }

    @Test fun `other formats leave SQL requests out and say how many and why`() {
        val root = build()
        for (f in listOf("postman", "insomnia", "har", "curl")) {
            val r = captureCli("export", root.toString(), "--format", f)
            assertEquals(0, r.code, "$f: " + r.err)
            assertContains(r.err, "2 SQL requests were left out", message = f)
            assertFalse("select 1" in r.out || "cli-literal-pw-5" in r.out, f)
        }
        val bruno = captureCli("export", root.toString(), "--format", "bruno", "-o", tmp.resolve("bruno").toString())
        assertEquals(0, bruno.code, bruno.err); assertContains(bruno.err, "2 SQL requests were left out")
    }
}
