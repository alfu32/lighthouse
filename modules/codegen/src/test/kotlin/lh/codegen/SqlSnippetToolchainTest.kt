package lh.codegen

import lh.model.Request
import lh.model.SqlParam
import lh.model.SqlSpec
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Syntax checks and real runs of the generated SQL snippets with the language tools that happen to be installed. Nothing is installed
 * and nothing touches the network: a missing tool skips its test (JUnit assumption), so CI machines without it stay green.
 */
class SqlSnippetToolchainTest {
    private val snippets = Snippets()
    private val options = SnippetOptions(variables = mapOf("shop.user" to "app-user", "shop.password" to "pw"), secretNames = setOf("shop.password"))

    private fun request(url: String, sql: String = SqlSnippetsTest.SQL, params: List<SqlParam> = listOf(SqlParam("status", "string", "paid"), SqlParam("id", "int", "42")), tx: String? = "rollback") =
        Request(name = "Orders", protocol = "sql", sql = SqlSpec(connection = url, user = "{{shop.user}}", password = "{{shop.password}}", sql = sql, params = params, transaction = tx))

    private inline fun <T> temp(block: (Path) -> T): T {
        val dir = Files.createTempDirectory("lh-sqlsnip")
        try { return block(dir) } finally { Tools.deleteTree(dir) }
    }

    private fun write(dir: Path, name: String, text: String): Path = dir.resolve(name).also { Files.createDirectories(it.parent); Files.writeString(it, text) }

    private fun tool(vararg names: String): String { val t = Tools.find(*names); assumeTrue(t != null, "${names.first()} is not installed"); return t!! }

    private fun checkAll(target: String, file: String, urls: List<String>, check: (Path, Path) -> Tools.Result) = temp { dir ->
        for ((i, url) in urls.withIndex()) {
            val f = write(dir, "u$i/$file", snippets.render(request(url), target, options))
            val r = check(dir.resolve("u$i"), f)
            assertTrue(r.ok, "$target for $url:\n${r.output}\n${Files.readString(f)}")
        }
    }

    private val urls = listOf(SqlSnippetsTest.PG_URL, SqlSnippetsTest.MY_URL, SqlSnippetsTest.MS_URL, SqlSnippetsTest.LITE_URL, SqlSnippetsTest.ORA_URL, SqlSnippetsTest.OTHER_URL)

    @Test
    fun javaCompilesForEveryDialect(): Unit {
        val javac = tool("javac")
        checkAll("sql-java", "Main.java", urls) { d, f -> Tools.run(d, javac, "-d", d.resolve("out").toString(), f.toString()) }
    }

    @Test
    fun theJavaSnippetRunsAgainstH2AndIteratesTheRowsAndCloses(): Unit {
        val javaBin = tool("java")
        val h2 = System.getProperty("java.class.path").split(java.io.File.pathSeparator).firstOrNull { Path.of(it).fileName.toString().startsWith("h2-") }
        assumeTrue(h2 != null, "the H2 driver is not on the test class path")
        temp { dir ->
            val sql = "create table t(id int primary key, name varchar(40), score decimal(5,2), seen boolean);\n" +
                "insert into t values (:id, :name, :score, :seen);\n" +
                "insert into t values (2, 'it''s :not a param', 1.5, false);\n" +
                "select id, name, score, seen from t where id >= :id order by id"
            val params = listOf(SqlParam("id", "int", "1"), SqlParam("name", "string", "a\"b\\c \${x}"), SqlParam("score", "decimal", "12.50"), SqlParam("seen", "bool", "true"))
            val r = request("jdbc:h2:mem:snip;DB_CLOSE_DELAY=-1", sql, params, tx = "commit").let { it.copy(sql = it.sql!!.copy(user = "", password = "")) }
            val src = write(dir, "Main.java", snippets.render(r, "sql-java", options))
            val run = Tools.run(dir, javaBin, "-cp", h2!!, src.toString(), env = mapOf("DB_USER" to "sa", "DB_PASSWORD" to ""))
            assertTrue(run.ok, run.output)
            val lines = run.output.lines().filter { it.isNotBlank() }
            assertTrue(lines.any { it.contains("row(s) affected") || it.contains("affected") }, run.output)
            assertTrue(lines.any { it.contains("a\"b\\c \${x}") && it.contains("12.50") && it.contains("true") }, run.output)
            assertTrue(lines.any { it.contains("it's :not a param") && it.contains("1.50") }, run.output)
            // the first row comes before the second: iteration in order
            assertTrue(run.output.indexOf("a\"b") < run.output.indexOf("it's :not"), run.output)
            // wrong credentials names: the program fails cleanly with a message instead of a stack trace
            val noEnv = Tools.run(dir, javaBin, "-cp", h2, src.toString())
            assertTrue(!noEnv.ok && "DB_USER" in noEnv.output, noEnv.output)
        }
    }

    @Test
    fun kotlinCompilesWhenKotlincIsInstalled(): Unit {
        val kotlinc = tool("kotlinc")
        temp { dir ->
            val f = write(dir, "Main.kt", snippets.render(request(SqlSnippetsTest.PG_URL), "sql-kotlin", options))
            val r = Tools.run(dir, kotlinc, f.toString(), "-d", dir.resolve("out").toString(), timeoutSec = 300)
            assertTrue(r.ok, r.output)
        }
    }

    @Test
    fun pythonCompilesForEveryDialect(): Unit {
        val py = tool("python3", "python")
        checkAll("sql-python", "query.py", urls) { d, f -> Tools.run(d, py, "-m", "py_compile", f.toString(), env = mapOf("PYTHONDONTWRITEBYTECODE" to "1")) }
        checkAll("sql-python-sqlalchemy", "query.py", urls) { d, f -> Tools.run(d, py, "-m", "py_compile", f.toString()) }
    }

    @Test
    fun theSqlite3PythonSnippetRunsAgainstATemporaryFile(): Unit {
        val py = tool("python3", "python")
        assumeTrue(Tools.run(Path.of("."), py, "-c", "import sqlite3").ok, "python has no sqlite3 module")
        temp { dir ->
            val db = dir.resolve("shop.db").toString().replace('\\', '/')
            val sql = "create table t(id integer primary key, name text, score real);\n" +
                "insert into t values (:id, :name, :score);\n" +
                "insert into t values (2, 'x :nope 100%', 0.5);\n" +
                "select id, name, score from t where id >= :id and name like :pattern or id = :id order by id"
            val params = listOf(SqlParam("id", "int", "1"), SqlParam("name", "string", "o'brien \"q\" \\ \${x}"), SqlParam("score", "double", "2.5"), SqlParam("pattern", "string", "%"))
            val script = write(dir, "query.py", snippets.render(request("jdbc:sqlite:$db", sql, params, tx = "commit"), "sql-python", options))
            val run = Tools.run(dir, py, script.toString())
            assertTrue(run.ok, run.output)
            assertTrue(run.output.contains("o'brien \"q\" \\ \${x}") && run.output.contains("2.5"), run.output)
            assertTrue(run.output.contains("x :nope 100%"), run.output)
            assertTrue(run.output.indexOf("o'brien") < run.output.indexOf("x :nope"), run.output)
            // the rows were committed: the file holds them
            val check = Tools.run(dir, py, "-c", "import sqlite3,sys; print(sqlite3.connect(sys.argv[1]).execute('select count(*) from t').fetchone()[0])", db)
            assertEquals("2", check.output.trim())
        }
    }

    @Test
    fun theSqlite3CommandLineScriptRunsAgainstATemporaryFile(): Unit {
        val sqlite = tool("sqlite3")
        temp { dir ->
            val db = dir.resolve("shop.db").toString().replace('\\', '/')
            val sql = "create table t(id integer primary key, name text);\ninsert into t values (:id, :name);\nselect id, name from t where name = :name"
            val params = listOf(SqlParam("id", "int", "7"), SqlParam("name", "string", "o'brien \"q\" \\ x"))
            val script = write(dir, "query.sh", snippets.render(request("jdbc:sqlite:$db", sql, params, tx = "commit"), "sql-sqlite3", options))
            val sh = Tools.find("sh", "bash")
            assumeTrue(sh != null && !System.getProperty("os.name").lowercase().contains("win"), "no POSIX shell")
            val run = Tools.run(dir, sh!!, script.toString())
            assertTrue(run.ok, run.output + Files.readString(script))
            assertTrue(run.output.contains("o'brien \"q\" \\ x"), run.output)
        }
    }

    @Test
    fun javaScriptParsesForEveryDialect(): Unit {
        val node = tool("node")
        checkAll("sql-javascript", "query.js", urls) { d, f -> Tools.run(d, node, "--check", f.toString()) }
    }

    @Test
    fun goIsWellFormedForEveryDialect(): Unit {
        val gofmt = tool("gofmt")
        checkAll("sql-go", "main.go", urls) { d, f -> Tools.run(d, gofmt, "-e", f.toString()) }
    }

    @Test
    fun phpParsesForEveryDialect(): Unit {
        val php = tool("php")
        checkAll("sql-php", "query.php", urls) { d, f -> Tools.run(d, php, "-l", f.toString()) }
    }

    @Test
    fun rubyParsesForEveryDialect(): Unit {
        val ruby = tool("ruby")
        checkAll("sql-ruby", "query.rb", urls) { d, f -> Tools.run(d, ruby, "-c", f.toString()) }
    }

    @Test
    fun rustParsesWhenRustfmtIsInstalled(): Unit {
        val rustfmt = tool("rustfmt")
        // rustfmt exits non-zero for a formatting difference only with --check; plain --emit stdout fails on a syntax error
        checkAll("sql-rust", "main.rs", urls) { d, f -> Tools.run(d, rustfmt, "--edition", "2021", "--emit", "stdout", f.toString()) }
    }

    @Test
    fun typeScriptParsesWhenBunOrTscIsInstalled(): Unit {
        val bun = Tools.find("bun")
        val tsc = Tools.find("tsc")
        assumeTrue(bun != null || tsc != null, "neither bun nor tsc is installed")
        checkAll("sql-typescript", "query.ts", urls) { d, f ->
            if (bun != null) Tools.run(d, bun, "build", "--no-bundle", f.toString())
            else Tools.run(d, tsc!!, "--noEmit", "--skipLibCheck", "--target", "es2022", "--module", "nodenext", f.toString())
        }
    }

    @Test
    fun shellClientsParse(): Unit {
        val sh = tool("sh")
        assumeTrue(!System.getProperty("os.name").lowercase().contains("win"), "POSIX shell only")
        temp { dir ->
            for ((t, url) in mapOf("sql-psql" to SqlSnippetsTest.PG_URL, "sql-mysql" to SqlSnippetsTest.MY_URL, "sql-sqlcmd" to SqlSnippetsTest.MS_URL, "sql-sqlite3" to SqlSnippetsTest.LITE_URL, "sql-sqlplus" to SqlSnippetsTest.ORA_URL)) {
                val f = write(dir, "$t.sh", snippets.render(request(url), t, options))
                val r = Tools.run(dir, sh, "-n", f.toString())
                assertTrue(r.ok, "$t: ${r.output}")
            }
        }
    }
}
