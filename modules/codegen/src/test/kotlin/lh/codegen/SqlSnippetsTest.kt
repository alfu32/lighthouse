package lh.codegen

import lh.model.KeyValue
import lh.model.Request
import lh.model.SqlParam
import lh.model.SqlSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** SQL snippet targets (FR-SQL-09): every target on one fixture, the injection fixtures, the dialect matrix and the safety rules. */
class SqlSnippetsTest {
    private val snippets = Snippets()
    private val sqlTargets = snippets.targets().filter { it.protocol == "sql" }.map { it.id }

    companion object {
        const val PASSWORD = "s3cr3t-pw"
        const val EMBEDDED = "embedded-pw"
        const val URL_PASSWORD = "hunter2"
        const val PG_URL = "jdbc:postgresql://db.example.com:5432/shop?sslmode=require"
        val PG_URL_WITH_CREDENTIALS = "jdbc:postgresql://app:$EMBEDDED@db.example.com:5432/shop?sslmode=require&password=$URL_PASSWORD&user=leaky"
        const val MY_URL = "jdbc:mysql://db.example.com:3306/shop?useSSL=false"
        const val MS_URL = "jdbc:sqlserver://db.example.com:1433;databaseName=shop;encrypt=true;trustServerCertificate=true"
        const val LITE_URL = "jdbc:sqlite:/data/shop.db"
        const val ORA_URL = "jdbc:oracle:thin:@//db.example.com:1521/ORCLPDB1"
        const val OTHER_URL = "jdbc:db2://db.example.com:50000/SAMPLE"

        /** Statement 1 changes data, statement 2 reads; `:status` is repeated, `::` and `:notaparam` and `%` are not parameters. */
        const val SQL = "update orders set status = :status, note = 'x :notaparam 100%' where id = :id::int;\n" +
            "select c.name, o.total::text as total from orders o join customers c on c.id = o.customer_id where o.status = :status and o.id = :id and o.prev = :status and o.note like '%paid%'"

        val options = SnippetOptions(variables = mapOf("shop.user" to "app-user", "shop.password" to PASSWORD), secretNames = setOf("shop.password"))

        fun request(
            url: String = PG_URL, sql: String = SQL, params: List<SqlParam> = listOf(SqlParam("status", "string", "paid"), SqlParam("id", "int", "42")),
            tx: String? = "rollback", name: String = "Orders", user: String = "{{shop.user}}", password: String = "{{shop.password}}", docs: String? = null,
            maxRows: Int? = null, timeout: Int? = null, readOnly: Boolean? = null, properties: List<KeyValue> = emptyList(),
        ) = Request(
            name = name, protocol = "sql", docs = docs,
            sql = SqlSpec(connection = url, user = user, password = password, sql = sql, params = params, transaction = tx, maxRows = maxRows, timeoutSeconds = timeout, readOnly = readOnly, properties = properties),
        )

        /** The URL a target is exercised with: the command-line clients only work for their own database. */
        fun urlFor(target: String) = when (target) {
            "sql-mysql" -> MY_URL; "sql-sqlcmd" -> MS_URL; "sql-sqlite3" -> LITE_URL; "sql-sqlplus" -> ORA_URL
            else -> PG_URL
        }

        val NASTY = "a\"b\\c \${x} #{y} \$z `tick` \"\"\" */\nend \u00e9"
        val NASTY_ONE_LINE = "a\"b\\c \${x} #{y} \$z `tick` \"\"\" */ end \u00e9"
    }

    private fun render(target: String, r: Request = request(urlFor(target)), o: SnippetOptions = options) = snippets.render(r, target, o)

    // ---- registration and offering ---------------------------------------------------------------------------------------

    @Test
    fun theRequestedTargetsAreRegisteredAndOnlyOfferedForSqlRequests(): Unit {
        val expected = setOf(
            "sql-java", "sql-kotlin", "sql-scala", "sql-python", "sql-python-sqlalchemy", "sql-javascript", "sql-typescript", "sql-csharp", "sql-go", "sql-php", "sql-ruby", "sql-rust",
            "sql-psql", "sql-mysql", "sql-sqlcmd", "sql-sqlite3", "sql-sqlplus",
        )
        assertEquals(expected, sqlTargets.toSet())
        val http = Request(name = "h", http = lh.model.HttpSpec(method = "GET", url = "https://a.example/x"))
        assertTrue(snippets.targetsFor(http).none { it.protocol == "sql" }, "an HTTP request is not offered SQL targets")
        assertTrue(snippets.targetsFor(request()).all { it.protocol == "sql" }, "an SQL request is not offered HTTP targets")
        assertFailsWith<GenerationException> { snippets.render(http, "sql-java") }
        assertFailsWith<GenerationException> { snippets.render(request(), "curl") }
    }

    @Test
    fun commandLineClientsAreOfferedOnlyForTheirOwnDatabase(): Unit {
        fun offered(url: String) = snippets.targetsFor(request(url), options).map { it.id }.toSet()
        val clients = setOf("sql-psql", "sql-mysql", "sql-sqlcmd", "sql-sqlite3", "sql-sqlplus")
        assertEquals(setOf("sql-psql"), offered(PG_URL) intersect clients)
        assertEquals(setOf("sql-mysql"), offered(MY_URL) intersect clients)
        assertEquals(setOf("sql-sqlcmd"), offered(MS_URL) intersect clients)
        assertEquals(setOf("sql-sqlite3"), offered(LITE_URL) intersect clients)
        assertEquals(setOf("sql-sqlplus"), offered(ORA_URL) intersect clients)
        assertEquals(emptySet(), offered(OTHER_URL) intersect clients)
        assertEquals(emptySet(), offered("jdbc:vendor://h/db") intersect clients)
        // a connection that is a variable nobody can see: everything is offered, the render decides
        assertEquals(clients, offered("{{shop.url}}") intersect clients)
        assertTrue(offered(OTHER_URL).containsAll(sqlTargets - clients))
        for (t in clients - "sql-psql") assertFailsWith<GenerationException>(t) { snippets.render(request(PG_URL), t, options) }
        assertTrue(assertFailsWith<GenerationException> { snippets.render(request(PG_URL), "sql-mysql", options) }.message.orEmpty().contains("MySQL"))
    }

    // ---- the fixture on every target ---------------------------------------------------------------------------------------

    @Test
    fun everyTargetMatchesItsGoldenFile(): Unit {
        for (t in sqlTargets) Golden.check("snippet/$t.txt", render(t))
    }

    @Test
    fun outputIsDeterministicAndUsesOnlyLineFeeds(): Unit {
        for (t in sqlTargets) {
            val a = render(t)
            assertEquals(a, render(t), t)
            assertFalse('\r' in a, "$t has a carriage return")
            assertTrue(a.endsWith("\n") && !a.endsWith("\n\n"), t)
            assertFalse(a.lines().any { it != it.trimEnd() }, "$t has trailing blanks")
        }
    }

    @Test
    fun noPasswordOrSecretIsInAnyTarget(): Unit {
        for (t in sqlTargets) for (inc in listOf(false, true)) {
            val r = request(if (t in setOf("sql-mysql", "sql-sqlcmd", "sql-sqlite3", "sql-sqlplus")) urlFor(t) else PG_URL_WITH_CREDENTIALS.takeIf { false } ?: urlFor(t))
            val out = render(t, r, options.copy(includeSecrets = inc))
            for (secret in listOf(PASSWORD, EMBEDDED, URL_PASSWORD, "app-user")) assertFalse(secret in out, "$t (includeSecrets=$inc) leaks $secret")
        }
    }

    @Test
    fun credentialsInTheUrlAreStrippedEverywhere(): Unit {
        val urls = mapOf(
            PG_URL_WITH_CREDENTIALS to sqlTargets.filter { it !in setOf("sql-mysql", "sql-sqlcmd", "sql-sqlite3", "sql-sqlplus") },
            "jdbc:mysql://app:$EMBEDDED@db.example.com:3306/shop?password=$URL_PASSWORD&user=leaky" to listOf("sql-mysql", "sql-java", "sql-python"),
            "jdbc:sqlserver://db.example.com:1433;databaseName=shop;user=leaky;password=$URL_PASSWORD;pwd=$EMBEDDED" to listOf("sql-sqlcmd", "sql-java", "sql-csharp"),
            "jdbc:oracle:thin:leaky/$EMBEDDED@//db.example.com:1521/ORCLPDB1" to listOf("sql-sqlplus", "sql-java", "sql-go"),
        )
        for ((url, targets) in urls) for (t in targets) {
            val out = render(t, request(url))
            for (secret in listOf(EMBEDDED, URL_PASSWORD, "leaky")) assertFalse(secret in out, "$t: $secret from $url")
            assertTrue("DB_PASSWORD" in out || "SHOP_PASSWORD" in out, t)
            assertTrue("were not copied" in out, "$t should say that credentials were left out")
        }
        // a JDBC target keeps the rest of the URL exactly
        assertTrue("\"jdbc:postgresql://db.example.com:5432/shop?sslmode=require\"" in render("sql-java", request(PG_URL_WITH_CREDENTIALS)))
    }

    @Test
    fun theEnvironmentVariablesAreNamedAfterTheRequestVariables(): Unit {
        for (t in sqlTargets - "sql-sqlite3") {
            val out = render(t)
            assertTrue("SHOP_USER" in out && "SHOP_PASSWORD" in out, "$t: SHOP_USER/SHOP_PASSWORD")
            assertFalse("DB_USER" in out, t)
        }
        for (t in sqlTargets - "sql-sqlite3") {
            val out = render(t, request(urlFor(t), user = "literal-user", password = "literal-password"))
            assertTrue("DB_USER" in out && "DB_PASSWORD" in out, "$t: default names")
            assertFalse("literal-password" in out || "literal-user" in out, t)
        }
        // the password of an SQLite file does not exist: nothing to read
        assertFalse("PASSWORD" in render("sql-python", request(LITE_URL)))
    }

    /** What statement 1's SQL looks like in the placeholder style a target uses with PostgreSQL. */
    private val styles = mapOf(
        "sql-java" to "qmark", "sql-kotlin" to "qmark", "sql-scala" to "qmark", "sql-python" to "pyformat", "sql-python-sqlalchemy" to "sqlalchemy",
        "sql-javascript" to "dollar", "sql-typescript" to "dollar", "sql-csharp" to "at", "sql-go" to "dollar", "sql-php" to "colon", "sql-ruby" to "dollar", "sql-rust" to "dollar",
        "sql-psql" to "dollar",
    )

    private fun expectedSql(style: String): Pair<String, String> {
        val (s, id) = when (style) {
            "qmark" -> "?" to "?"
            "dollar" -> "\$1" to "\$2"
            "pyformat" -> "%(status)s" to "%(id)s"
            "colon", "sqlalchemy" -> ":status" to ":id"
            "at" -> "@status" to "@id"
            else -> error(style)
        }
        val pct = if (style == "pyformat") "%%" else "%"
        val colon = if (style == "sqlalchemy") "\\:" else ":"
        val one = "update orders set status = $s, note = 'x ${colon}notaparam 100$pct' where id = $id::int"
        val two = "select c.name, o.total::text as total from orders o join customers c on c.id = o.customer_id where o.status = $s and o.id = $id and o.prev = $s and o.note like '$pct" + "paid$pct'"
        return one to two
    }

    @Test
    fun placeholdersAndLiteralsAreWrittenInTheStyleOfEachDriver(): Unit {
        for ((t, style) in styles) {
            val out = render(t)
            val (one, two) = expectedSql(style)
            if (t == "sql-psql") {
                // psql sends the text as it is: no string literal around it
                assertTrue(one in out && two in out, "$t:\n$out")
                continue
            }
            // Python and the others write the SQL as one escaped double-quoted literal (the SQLAlchemy colon escape is a backslash in the source too)
            val lit1 = "\"" + one.replace("\\", "\\\\") + "\""
            val lit2 = "\"" + two.replace("\\", "\\\\") + "\""
            assertTrue(lit1 in out, "$t: statement 1 literal missing\n$out")
            assertTrue(lit2 in out, "$t: statement 2 literal missing\n$out")
            assertTrue(out.indexOf(lit1) < out.indexOf(lit2), "$t: statements out of order")
        }
    }

    /** The values of the second statement in the order the driver binds them. */
    private fun boundValues(out: String): List<String> {
        val segment = out.substring(out.indexOf("statement 2"))
        return Regex("""(["']paid["']|\b42(?![0-9]))""").findAll(segment).map { it.value.trim('"', '\'') }.toList()
    }

    @Test
    fun parametersAreBoundInTheOrderOfTheirMarkers(): Unit {
        // `:status` appears three times: positional styles repeat the value in marker order, `$n` and named styles bind it once
        val repeated = listOf("paid", "42", "paid", "42", "paid").let { listOf("paid", "42", "paid") }
        for (t in listOf("sql-java", "sql-kotlin", "sql-scala")) assertEquals(listOf("paid", "42", "paid"), repeated.also { assertEquals(repeated, boundValues(render(t))) }, t)
        for (t in listOf("sql-javascript", "sql-typescript", "sql-go", "sql-ruby", "sql-rust")) assertEquals(listOf("paid", "42"), boundValues(render(t)), "$t binds a `\$n` parameter once")
        for (t in listOf("sql-python", "sql-python-sqlalchemy", "sql-csharp", "sql-php")) assertEquals(listOf("paid", "42"), boundValues(render(t)), "$t binds by name")
        // positional-only drivers repeat the value for every marker
        val sqlServerPython = render("sql-python", request(MS_URL))
        assertEquals(listOf("paid", "42", "paid"), boundValues(sqlServerPython))
        val mysqlRuby = render("sql-ruby", request(MY_URL))
        assertEquals(listOf("paid", "42", "paid"), boundValues(mysqlRuby))
        val sqliteGo = render("sql-go", request(LITE_URL))
        assertEquals(listOf("paid", "42", "paid"), boundValues(sqliteGo))
        val oracleGo = render("sql-go", request(ORA_URL))
        assertTrue(":1" in oracleGo && ":3" in oracleGo, "go-ora numbers every marker: $oracleGo")
        val pgrust = render("sql-rust", request(MY_URL))
        assertEquals(listOf("paid", "42", "paid"), boundValues(pgrust))
    }

    @Test
    fun theRequestsTransactionModeAndOptionsAreCarriedOver(): Unit {
        for (t in sqlTargets) {
            val url = urlFor(t)
            assertTrue(Regex("(?i)rollback").containsMatchIn(render(t, request(url, tx = "rollback"))), "$t rollback")
            val commit = render(t, request(url, tx = "commit"))
            assertTrue(Regex("(?i)commit").containsMatchIn(commit) && "dry run" !in commit, "$t commit")
            val auto = render(t, request(url, tx = null))
            assertFalse("dry run" in auto, "$t autocommit")
        }
        val java = render("sql-java", request(maxRows = 500, timeout = 20, readOnly = true))
        assertTrue("ps.setMaxRows(500)" in java && "ps.setQueryTimeout(20)" in java && "conn.setReadOnly(true)" in java, java)
        assertTrue("conn.commit()" in render("sql-java", request(tx = "commit")))
        assertTrue("conn.setAutoCommit(true)" in render("sql-java", request(tx = null)))
        assertTrue("fetchmany(500)" in render("sql-python", request(maxRows = 500)))
        assertTrue("setMaxRows" !in render("sql-java", request(maxRows = 0)))
        assertTrue("MAX_ROWS = 500" in render("sql-javascript", request(maxRows = 500)))
        assertTrue("psycopg" in render("sql-python", request()) && "autocommit=True" in render("sql-python", request(tx = null)))
        assertTrue("PRAGMA query_only = ON" in render("sql-sqlite3", request(LITE_URL, readOnly = true)))
    }

    @Test
    fun statementKindsDecideBetweenRowsAndAffectedRows(): Unit {
        val sql = "insert into t values (1);\nselect * from t;\ninsert into t values (2) returning id;\nwith x as (select 1) select * from x;\nwith y as (select 1) delete from t;\ncall proc()"
        val out = render("sql-java", request(sql = sql, params = emptyList()))
        // statements 2, 3 and 4 print rows; 1, 5 and 6 print counts or results
        assertEquals(3, Regex("executeQuery\\(\\)").findAll(out).count(), out)
        assertEquals(2, Regex("executeUpdate\\(\\)").findAll(out).count(), out)
        assertEquals(1, Regex("ps.execute\\(\\)").findAll(out).count(), out)
        val py = render("sql-python", request(sql = sql, params = emptyList()))
        assertEquals(3, Regex("print_rows\\(cur\\)\\n").findAll(py).count(), py)
    }

    // ---- injection --------------------------------------------------------------------------------------------------------

    /** The literal each language must produce for [NASTY] (the body between the quotes). */
    private val nastyBody = mapOf(
        "sql-java" to "a\\\"b\\\\c \${x} #{y} \$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-scala" to "a\\\"b\\\\c \${x} #{y} \$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-kotlin" to "a\\\"b\\\\c \\\${x} #{y} \\\$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-python" to "a\\\"b\\\\c \${x} #{y} \$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-python-sqlalchemy" to "a\\\"b\\\\c \${x} #{y} \$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-javascript" to "a\\\"b\\\\c \${x} #{y} \$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-typescript" to "a\\\"b\\\\c \${x} #{y} \$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-csharp" to "a\\\"b\\\\c \${x} #{y} \$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-go" to "a\\\"b\\\\c \${x} #{y} \$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-rust" to "a\\\"b\\\\c \${x} #{y} \$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-php" to "a\\\"b\\\\c \\\${x} #{y} \\\$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
        "sql-ruby" to "a\\\"b\\\\c \${x} \\#{y} \$z `tick` \\\"\\\"\\\" */\\nend \u00e9",
    )

    @Test
    fun aParameterValueStaysOneLiteralInEveryLanguage(): Unit {
        for ((t, body) in nastyBody) {
            val out = render(t, request(sql = "select :v", params = listOf(SqlParam("v", "string", NASTY))))
            assertTrue("\"" + body + "\"" in out, "$t:\n$out")
        }
        // the command-line clients: psql quotes with '', the others write the text as hex or as N'' pieces
        val psql = render("sql-psql", request(sql = "select :v", params = listOf(SqlParam("v", "string", NASTY))))
        assertTrue("\\bind 'a\"b\\\\c \${x} #{y} \$z `tick` \"\"\" */\\nend \u00e9' \\g" in psql, psql)
        val hex = NASTY.toByteArray().joinToString("") { "%02x".format(it) }
        assertTrue("X'$hex'" in render("sql-mysql", request(MY_URL, sql = "select :v", params = listOf(SqlParam("v", "string", NASTY)))))
        assertTrue("CAST(X'$hex' AS TEXT)" in render("sql-sqlite3", request(LITE_URL, sql = "select :v", params = listOf(SqlParam("v", "string", NASTY)))))
        val sqlcmd = render("sql-sqlcmd", request(MS_URL, sql = "select :v", params = listOf(SqlParam("v", "string", NASTY))))
        assertTrue("N'a\"b\\c \${x} #{y} \$z `tick` \"\"\" */' + NCHAR(10) + N'end \u00e9'" in sqlcmd, sqlcmd)
        val sqlplus = render("sql-sqlplus", request(ORA_URL, sql = "select :v from dual", params = listOf(SqlParam("v", "string", NASTY))))
        assertTrue("EXEC :v := 'a\"b\\c \${x} #{y} \$z `tick` \"\"\" */' || CHR(10) || 'end \u00e9';" in sqlplus, sqlplus)
        val quotes = render("sql-sqlcmd", request(MS_URL, sql = "select :v", params = listOf(SqlParam("v", "string", "it's"))))
        assertTrue("N'it''s'" in quotes, quotes)
    }

    @Test
    fun theSqlTextStaysOneLiteralInEveryLanguage(): Unit {
        val sql = "select '$NASTY_ONE_LINE' as v\nfrom dual"
        for ((t, body) in nastyBody) {
            val out = render(t, request(sql = sql, params = emptyList()))
            // the quote of the SQL literal is a plain apostrophe; everything else is the NASTY text escaped for the language
            val expected = "select '" + body.replace("\\nend", " end") + "' as v"
            assertTrue(expected in out, "$t:\n$out")
            assertTrue("from dual" in out, t)
        }
    }

    @Test
    fun theRequestNameAndDocsOnlyEverAppearInCommentsAndNeverBreakOut(): Unit {
        val name = "evil\n*/ Runtime.exec(\"x\"); //\r\n\u2028-- DROP TABLE x; # \${rm} \\"
        val docs = "line one */\nsecond \u2029 line {-"
        for (t in sqlTargets) {
            val out = render(t, request(urlFor(t), name = name, docs = docs))
            val commentPrefix = if (t in setOf("sql-python", "sql-python-sqlalchemy", "sql-ruby") || t.startsWith("sql-ps") || t in setOf("sql-mysql", "sql-sqlcmd", "sql-sqlite3", "sql-sqlplus")) "#" else "//"
            val lines = out.lines()
            val first = lines.first { "SQL request:" in it }
            assertTrue(first.startsWith(commentPrefix), "$t: <$first>")
            assertFalse("*/ Runtime" in out, t)
            assertFalse(lines.any { it.contains("Runtime.exec") && !it.trimStart().startsWith(commentPrefix) }, "$t: the name leaves its comment")
            assertFalse(lines.any { it.trimStart().startsWith("DROP") || it.trimStart().startsWith("--") && "DROP" in it && !it.trimStart().startsWith(commentPrefix) }, t)
            assertTrue(lines.filter { "line one" in it || "second" in it }.all { it.trimStart().startsWith(commentPrefix) }, "$t: docs outside a comment")
        }
    }

    // ---- dialects ------------------------------------------------------------------------------------------------------------

    private val matrix: Map<String, List<String>> = mapOf(
        // postgres, mysql, sqlserver, sqlite, oracle, other
        "sql-python" to listOf("psycopg.connect", "mysql.connector.connect", "pyodbc.connect", "sqlite3.connect", "oracledb.connect", "TODO: no known Python driver mapping for jdbc:db2:"),
        "sql-python-sqlalchemy" to listOf("postgresql+psycopg", "mysql+pymysql", "mssql+pyodbc", "URL.create(\"sqlite\"", "oracle+oracledb", "TODO: no known Python driver mapping for jdbc:db2:"),
        "sql-javascript" to listOf("require(\"pg\")", "require(\"mysql2/promise\")", "require(\"mssql\")", "require(\"better-sqlite3\")", "require(\"oracledb\")", "TODO: no known JavaScript driver mapping for jdbc:db2:"),
        "sql-typescript" to listOf("from \"pg\"", "from \"mysql2/promise\"", "from \"mssql\"", "from \"better-sqlite3\"", "from \"oracledb\"", "TODO: no known TypeScript driver mapping for jdbc:db2:"),
        "sql-csharp" to listOf("using Npgsql;", "using MySqlConnector;", "using Microsoft.Data.SqlClient;", "using Microsoft.Data.Sqlite;", "using Oracle.ManagedDataAccess.Client;", "TODO: no known C# driver mapping for jdbc:db2:"),
        "sql-go" to listOf("github.com/jackc/pgx/v5/stdlib", "github.com/go-sql-driver/mysql", "github.com/microsoft/go-mssqldb", "modernc.org/sqlite", "github.com/sijms/go-ora/v2", "TODO: no known Go driver mapping for jdbc:db2:"),
        "sql-php" to listOf("pgsql:host=", "mysql:host=", "sqlsrv:Server=", "sqlite:", "oci:dbname=", "TODO: no known PHP driver mapping for jdbc:db2:"),
        "sql-ruby" to listOf("require \"pg\"", "require \"mysql2\"", "require \"tiny_tds\"", "require \"sqlite3\"", "TODO: no known Ruby driver mapping for jdbc:oracle:", "TODO: no known Ruby driver mapping for jdbc:db2:"),
        "sql-rust" to listOf("PgConnectOptions::new()", "MySqlConnectOptions::new()", "TODO: no known Rust driver mapping for jdbc:sqlserver:", "SqliteConnectOptions::new()", "TODO: no known Rust driver mapping for jdbc:oracle:", "TODO: no known Rust driver mapping for jdbc:db2:"),
    )

    private val urls = listOf(PG_URL, MY_URL, MS_URL, LITE_URL, ORA_URL, OTHER_URL)

    @Test
    fun everyDialectGetsItsDriverOrAClearlyMarkedPlaceholder(): Unit {
        for ((t, markers) in matrix) for ((i, url) in urls.withIndex()) {
            val out = render(t, request(url))
            assertTrue(markers[i] in out, "$t on $url: expected <${markers[i]}>\n$out")
            val placeholder = "TODO:" in out
            assertEquals(markers[i].startsWith("TODO"), placeholder, "$t on $url")
            // the program around the placeholder is intact: the statements, the binding and the closing are still there
            assertTrue("update orders" in out && "select c.name" in out, "$t on $url keeps both statements")
        }
    }

    @Test
    fun jdbcTargetsKeepTheUrlAndNameTheirDriver(): Unit {
        val coordinates = listOf(
            PG_URL to "org.postgresql:postgresql:42.7.15", MY_URL to "com.mysql:mysql-connector-j:", MS_URL to "com.microsoft.sqlserver:mssql-jdbc:13.6.3.jre11",
            LITE_URL to "org.xerial:sqlite-jdbc:3.55.0.0", ORA_URL to "com.oracle.database.jdbc:ojdbc11:", OTHER_URL to "com.ibm.db2:jcc:",
            "jdbc:h2:mem:t" to "com.h2database:h2:2.5.252", "jdbc:vendor://h/db" to "the JDBC driver for jdbc:vendor:",
        )
        for (t in listOf("sql-java", "sql-kotlin", "sql-scala")) for ((url, coords) in coordinates) {
            val out = render(t, request(url))
            assertTrue("\"$url\"" in out, "$t keeps $url")
            assertTrue(coords in out, "$t: <$coords> for $url")
            assertFalse("Class.forName" in out.replace("No Class.forName is needed", ""), t)
        }
    }

    @Test
    fun theBundledDriverVersionsMatchTheVersionCatalog(): Unit {
        val root = generateSequence(java.nio.file.Path.of(System.getProperty("lh.codegen.goldenDir")).toAbsolutePath()) { it.parent }.first { java.nio.file.Files.isRegularFile(it.resolve("gradle/libs.versions.toml")) }
        val toml = java.nio.file.Files.readString(root.resolve("gradle/libs.versions.toml"))
        fun version(key: String) = Regex("(?m)^$key = \"([^\"]+)\"").find(toml)!!.groupValues[1]
        val out = coordinatesOfBundled()
        assertEquals("org.postgresql:postgresql:" + version("postgresql"), out["jdbc:postgresql://h/d"])
        assertEquals("org.xerial:sqlite-jdbc:" + version("sqlite-jdbc"), out["jdbc:sqlite::memory:"])
        assertEquals("com.h2database:h2:" + version("h2"), out["jdbc:h2:mem:t"])
        assertEquals("com.microsoft.sqlserver:mssql-jdbc:" + version("mssql-jdbc"), out["jdbc:sqlserver://h;databaseName=d"])
    }

    private fun coordinatesOfBundled() = listOf("jdbc:postgresql://h/d", "jdbc:sqlite::memory:", "jdbc:h2:mem:t", "jdbc:sqlserver://h;databaseName=d").associateWith {
        Regex("JDBC driver \\([^)]*\\): (\\S+)").find(render("sql-java", request(it)))!!.groupValues[1]
    }

    @Test
    fun codeLoadingDriverPropertiesAndUrlParametersAreOmittedAndListed(): Unit {
        val props = listOf(KeyValue("ApplicationName", "report"), KeyValue("socketFactory", "evil.Factory"), KeyValue("sslfactory", "x"), KeyValue("password", "p4ss"), KeyValue("user", "u"), KeyValue("token", "t0k"))
        val url = "jdbc:postgresql://db.example.com:5432/shop?sslmode=require&socketFactory=evil.Other&loggerFile=/tmp/x"
        for (t in listOf("sql-java", "sql-kotlin", "sql-scala")) {
            val out = render(t, request(url, properties = props))
            assertTrue("\"ApplicationName\"" in out && "\"report\"" in out, t)
            for (bad in listOf("evil.Factory", "evil.Other", "p4ss", "t0k", "/tmp/x")) assertFalse(bad in out, "$t leaks $bad")
            assertTrue("driver properties left out" in out && "socketFactory" in out && "omitted (they can load code): URL parameter" in out, "$t:\n$out")
            assertTrue("sslmode=require" in out)
        }
    }

    @Test
    fun allowCodeExecutionIsNeverCarriedOver(): Unit {
        val r = request().let { it.copy(sql = it.sql!!.copy(allowCodeExecution = true)) }
        for (t in listOf("sql-java", "sql-python")) {
            val out = render(t, r)
            assertTrue("allowCodeExecution is not carried over" in out, t)
            assertFalse(Regex("(?i)allow_?code").containsMatchIn(out.replace("allowCodeExecution is not carried over", "")), t)
        }
    }

    @Test
    fun tlsOptionsAreTranslatedAndTheRestIsListed(): Unit {
        val pg = "jdbc:postgresql://db.example.com/shop?sslmode=verify-full&ApplicationName=x&connectTimeout=5"
        val py = render("sql-python", request(pg))
        assertTrue("sslmode=\"verify-full\"" in py && "not translated: ApplicationName, connectTimeout" in py, py)
        assertTrue("sslmode=\"disable\"" in render("sql-python", request("jdbc:postgresql://h/d?sslmode=disable")))
        assertTrue("sslmode=\"verify-full\"" in render("sql-python", request("jdbc:postgresql://h/d?ssl=true")))
        assertTrue("\"Encrypt=yes;TrustServerCertificate=yes;\"" in render("sql-python", request(MS_URL)))
        assertTrue("encrypt: false" in render("sql-javascript", request("jdbc:sqlserver://h;databaseName=d;encrypt=false")))
        assertTrue("ssl_disabled=True" in render("sql-python", request(MY_URL)))
        assertTrue("ssl: false" in render("sql-javascript", request("jdbc:postgresql://h/d?sslmode=disable")))
        assertTrue("TLSConfig = \"false\"" in render("sql-go", request(MY_URL)))
        assertTrue("SslMode = SslMode.Require" in render("sql-csharp", request(PG_URL)))
        assertTrue("PgSslMode::Require" in render("sql-rust", request(PG_URL)))
        assertTrue("PGSSLMODE='require'" in render("sql-psql", request(PG_URL)))
        // the JDBC targets keep the URL as it is
        assertTrue("sslmode=verify-full&ApplicationName=x&connectTimeout=5" in render("sql-java", request(pg)))
    }

    // ---- connection from variables --------------------------------------------------------------------------------------------

    @Test
    fun aConnectionVariableThatIsResolvedIsUsedAndOneThatIsNotIsReadFromTheEnvironment(): Unit {
        val r = request("{{shop.url}}")
        val resolved = options.copy(variables = options.variables + ("shop.url" to PG_URL))
        assertTrue("\"$PG_URL\"" in render("sql-java", r, resolved) && "db.example.com" in render("sql-python", r, resolved))
        // "keep variables": the address is read from SHOP_URL (JDBC) or the program leaves a TODO (no way to tell the database)
        val java = render("sql-java", r, options)
        assertTrue("env(\"SHOP_URL\")" in java && "SHOP_URL: the JDBC URL" in java && "jdbc:postgresql" !in java.substringAfter("class Main"), java)
        val py = render("sql-python", r, options)
        assertTrue("TODO: the connection URL is not known here" in py, py)
        // the pieces of a partly known URL come from the environment
        val partly = request("jdbc:postgresql://{{db.host}}:5432/{{db.name}}?sslmode=require")
        val out = render("sql-python", partly, options)
        assertTrue("os.environ[\"DB_HOST\"]" in out && "port=5432" in out && "os.environ[\"DB_NAME\"]" in out, out)
        assertTrue("DB_HOST: " in out && "DB_NAME: " in out)
        val psql = render("sql-psql", request("{{shop.url}}"), options)
        assertTrue("PGHOST=\"\${SHOP_HOST:?" in psql && "set SHOP_HOST, SHOP_PORT and SHOP_DATABASE" in psql, psql)
    }

    @Test
    fun aSecretOrMissingParameterVariableIsReadFromTheEnvironment(): Unit {
        val sec = options.copy(variables = options.variables + ("api.token" to "tok-9999"), secretNames = options.secretNames + "api.token")
        val r = request(sql = "select * from t where token = :t and n = :n and flag = :f", params = listOf(SqlParam("t", "string", "{{api.token}}"), SqlParam("n", "int", "{{api.count}}"), SqlParam("f", "bool", "true")))
        val py = render("sql-python", r, sec)
        assertFalse("tok-9999" in py, py)
        assertTrue("\"t\": os.environ[\"API_TOKEN\"]" in py && "\"n\": int(os.environ[\"API_COUNT\"])" in py && "\"f\": True" in py, py)
        assertTrue("API_TOKEN: value of the parameter t" in py)
        assertTrue("env(\"API_TOKEN\")" in render("sql-java", r, sec) && "Integer.parseInt(env(\"API_COUNT\"))" in render("sql-java", r, sec))
        // the explicit opt in of HTTP snippets: a secret that is asked for is shown, the database password never is
        val shown = render("sql-python", r, sec.copy(includeSecrets = true))
        assertTrue("tok-9999" in shown && PASSWORD !in shown)
        // a client that cannot read the environment binds NULL and says so
        val cli = render("sql-sqlite3", request(LITE_URL, sql = "select :t", params = listOf(SqlParam("t", "string", "{{api.token}}"))), sec)
        assertFalse("tok-9999" in cli)
        assertTrue(".parameter set :t NULL" in cli && "cannot read it from the environment" in cli, cli)
        val psql = render("sql-psql", request(sql = "select :t", params = listOf(SqlParam("t", "string", "{{api.token}}"))), sec)
        assertTrue("-v lh_API_TOKEN=\"\${API_TOKEN:?" in psql && "\\bind :'lh_API_TOKEN' \\g" in psql, psql)
    }

    // ---- types, positional parameters, errors ----------------------------------------------------------------------------------

    @Test
    fun everyParameterTypeBecomesATypedLiteral(): Unit {
        val params = listOf(
            SqlParam("s", "string", "x"), SqlParam("i", "int", "7"), SqlParam("l", "long", "9007199254740993"), SqlParam("d", "decimal", "12.50"), SqlParam("f", "double", "1.5"),
            SqlParam("b", "bool", "yes"), SqlParam("dt", "date", "2024-05-17"), SqlParam("tm", "time", "13:45"), SqlParam("ts", "timestamp", "2024-05-17T13:45:00"),
            SqlParam("u", "uuid", "123e4567-e89b-12d3-a456-426614174000"), SqlParam("j", "json", "{\"a\": [1]}"), SqlParam("by", "bytes", "AAEC"), SqlParam("n", "null", ""),
        )
        val sql = "select " + params.joinToString(", ") { ":${it.name}" }
        val r = request(sql = sql, params = params)
        val java = render("sql-java", r)
        for (expected in listOf(
            "ps.setObject(1, \"x\")", "ps.setObject(2, 7)", "ps.setObject(3, 9007199254740993L)", "new java.math.BigDecimal(\"12.50\")", "ps.setObject(5, 1.5)", "ps.setObject(6, true)",
            "java.sql.Date.valueOf(\"2024-05-17\")", "java.sql.Time.valueOf(java.time.LocalTime.parse(\"13:45:00\"))", "java.sql.Timestamp.valueOf(java.time.LocalDateTime.parse(\"2024-05-17T13:45:00\"))",
            "java.util.UUID.fromString(\"123e4567-e89b-12d3-a456-426614174000\")", "ps.setObject(11, \"{\\\"a\\\": [1]}\", java.sql.Types.OTHER)", "java.util.Base64.getDecoder().decode(\"AAEC\")", "ps.setObject(13, null)",
        )) assertTrue(expected in java, "<$expected> in\n$java")
        val py = render("sql-python", r)
        for (expected in listOf("\"i\": 7", "\"l\": 9007199254740993", "decimal.Decimal(\"12.50\")", "\"b\": True", "datetime.date.fromisoformat(\"2024-05-17\")", "datetime.time.fromisoformat(\"13:45:00\")",
            "uuid.UUID(\"123e4567-e89b-12d3-a456-426614174000\")", "base64.b64decode(\"AAEC\")", "\"n\": None", "import base64", "import decimal", "import uuid", "import datetime")) assertTrue(expected in py, "<$expected> in\n$py")
        val go = render("sql-go", r)
        assertTrue("int64(9007199254740993)" in go && "mustParse(\"2006-01-02\", \"2024-05-17\")" in go && "mustDecode(\"AAEC\")" in go && "nil" in go, go)
        val rust = render("sql-rust", r)
        assertTrue("9007199254740993_i64" in rust && "\"12.50\".parse::<sqlx::types::BigDecimal>().unwrap()" in rust && "vec![0x00, 0x01, 0x02]" in rust && "None::<String>" in rust, rust)
        val cs = render("sql-csharp", r)
        assertTrue("9007199254740993L" in cs && "12.50m" in cs && "Guid.Parse(" in cs && "Convert.FromBase64String(\"AAEC\")" in cs, cs)
        val sqlcmd = render("sql-sqlcmd", request(MS_URL, sql = sql, params = params))
        assertTrue("DECLARE @v4 decimal(38, 10) = 12.50;" in sqlcmd && "DECLARE @v12 varbinary(max) = 0x000102;" in sqlcmd && "DECLARE @v6 bit = 1;" in sqlcmd, sqlcmd)
    }

    @Test
    fun invalidParameterValuesAndTypesAreReportedNotGuessed(): Unit {
        for ((type, value) in listOf("int" to "12x", "long" to "", "decimal" to "1,5", "double" to "NaN", "bool" to "maybe", "date" to "17.05.2024", "time" to "25:00", "uuid" to "nope", "bytes" to "***")) {
            val e = assertFailsWith<GenerationException>("$type=$value") { render("sql-java", request(sql = "select :v", params = listOf(SqlParam("v", type, value)))) }
            assertTrue("parameter 'v'" in e.message.orEmpty(), e.message)
        }
        assertTrue("unknown parameter type" in assertFailsWith<GenerationException> { render("sql-java", request(sql = "select :v", params = listOf(SqlParam("v", "money", "1")))) }.message.orEmpty())
        assertTrue("mixes named" in assertFailsWith<GenerationException> { render("sql-java", request(sql = "select :a, ?")) }.message.orEmpty())
        assertFailsWith<GenerationException> { render("sql-java", request(sql = "  -- nothing\n", params = emptyList())) }
    }

    @Test
    fun aMissingParameterBindsNullAndIsListed(): Unit {
        val out = render("sql-java", request(sql = "select :a, :b", params = listOf(SqlParam("a", "int", "1"))))
        assertTrue("ps.setObject(2, null)" in out && "no value for parameter b" in out, out)
        val disabled = render("sql-java", request(sql = "select :a", params = listOf(SqlParam("a", "int", "1", enabled = false))))
        assertTrue("ps.setObject(1, null)" in disabled)
    }

    @Test
    fun positionalMarkersWorkInEveryStyle(): Unit {
        val sql = "select * from t where a = ? and b = ?;\nselect 'what?' as q, ? as c"
        val params = listOf(SqlParam("1", "string", "x"), SqlParam("2", "int", "2"), SqlParam("3", "bool", "true"))
        for (t in sqlTargets) {
            val out = render(t, request(urlFor(t), sql = sql, params = params))
            assertTrue("'what?'" in out || "what?" in out, "$t keeps the ? inside the string literal")
        }
        val java = render("sql-java", request(sql = sql, params = params))
        assertTrue("\"select * from t where a = ? and b = ?\"" in java && "\"select 'what?' as q, ? as c\"" in java, java)
        assertTrue("ps.setObject(1, \"x\");" in java && "ps.setObject(2, 2);" in java && "ps.setObject(1, true);" in java, java)
        val py = render("sql-python", request(sql = sql, params = params))
        assertTrue("a = %(p1)s and b = %(p2)s" in py && "\"p1\": \"x\"" in py && "\"p3\": True" in py, py)
        val node = render("sql-javascript", request(sql = sql, params = params))
        assertTrue("a = \$1 and b = \$2" in node && "'what?' as q, \$1 as c" in node, node)
        val lite = render("sql-go", request(LITE_URL, sql = sql, params = params))
        assertTrue("a = ? and b = ?" in lite && "sql1, \"x\", 2)" in lite && "sql2, true)" in lite, lite)
        val ora = render("sql-go", request(ORA_URL, sql = sql, params = params))
        assertTrue("a = :1 and b = :2" in ora && "'what?' as q, :1 as c" in ora, ora)
        val mssql = render("sql-go", request(MS_URL, sql = sql, params = params))
        assertTrue("a = @p1 and b = @p2" in mssql, mssql)
    }

    @Test
    fun percentSignsAndColonsInTheSqlSurviveTheDriverStyles(): Unit {
        val sql = "select '100%' as p, 'a:b' as c, x::int as d, '%' || :v || '%' as e"
        val params = listOf(SqlParam("v", "string", "z"))
        val py = render("sql-python", request(sql = sql, params = params))
        assertTrue("'100%%' as p" in py && "'a:b'" in py && "x::int" in py && "'%%' || %(v)s || '%%'" in py, py)
        val alchemy = render("sql-python-sqlalchemy", request(sql = sql, params = params))
        assertTrue("'a\\\\:b'" in alchemy && "x::int" in alchemy && ":v" in alchemy, alchemy)
        // without parameters nothing is rewritten, so a % stays a single one
        assertTrue("\"select '100%'\"" in render("sql-python", request(sql = "select '100%'", params = emptyList())))
        // markers inside strings, comments and dollar quotes are left alone
        val dollar = "select \$\$ :x ? \$\$, ':y', \":z\", /* :c */ :real -- :d\n"
        val out = render("sql-java", request(sql = dollar, params = listOf(SqlParam("real", "int", "1"))))
        assertTrue("select \$\$ :x ? \$\$, ':y', \\\":z\\\", /* :c */ ? -- :d\"" in out, out)
    }

    @Test
    fun multiLineSqlIsWrittenAsJoinedEscapedLiterals(): Unit {
        val sql = "select a,\n       b\n  from t -- note \"q\"\n where x = :x"
        val java = render("sql-java", request(sql = sql, params = listOf(SqlParam("x", "int", "1"))))
        assertTrue("conn.prepareStatement(\"select a,\\n\"\n                + \"       b\\n\"\n                + \"  from t -- note \\\"q\\\"\\n\"\n                + \" where x = ?\")" in java, java)
        val py = render("sql-python", request(sql = sql, params = listOf(SqlParam("x", "int", "1"))))
        assertTrue("SQL_1 = (\n    \"select a,\\n\"\n    \"       b\\n\"" in py && "where x = %(x)s\"\n)" in py, py)
        val rust = render("sql-rust", request(sql = sql, params = listOf(SqlParam("x", "int", "1"))))
        assertTrue("concat!(\n    \"select a,\\n\",\n    \"       b\\n\"," in rust, rust)
    }

    @Test
    fun clientsThatReadCommandsRefuseStatementsThatLookLikeOne(): Unit {
        assertTrue("could read as one of its own commands" in assertFailsWith<GenerationException> { render("sql-sqlite3", request(LITE_URL, sql = "select 1;\n.shell id", params = emptyList())) }.message.orEmpty())
        assertFailsWith<GenerationException> { render("sql-sqlplus", request(ORA_URL, sql = "host rm -rf x", params = emptyList())) }
        assertTrue("meta-command" in assertFailsWith<GenerationException> { render("sql-psql", request(PG_URL, sql = "select 1 \\! id", params = emptyList())) }.message.orEmpty())
        // backslashes in strings and comments are fine for psql
        assertTrue("E'\\n'" in render("sql-psql", request(PG_URL, sql = "select E'\\n' -- a \\ b", params = emptyList())))
        // the sqlcmd script never has a line that starts with the SQL: GO and :commands inside it stay inside N'' pieces
        val sqlcmd = render("sql-sqlcmd", request(MS_URL, sql = "select 'a\nGO\n:!! id\n' as x", params = emptyList()))
        assertEquals(3, sqlcmd.lines().count { it.trim().equals("GO", true) }, "only the script's own batch separators")
        assertTrue(sqlcmd.lines().none { it.trimStart().startsWith(":") }, sqlcmd)
        assertTrue("N'GO'" in sqlcmd && "N':!! id'" in sqlcmd, sqlcmd)
    }

    @Test
    fun theHeredocTagNeverCollidesWithTheContent(): Unit {
        val out = render("sql-sqlite3", request(LITE_URL, sql = "select 'a\nLH_SQL\nb' as x", params = emptyList()))
        assertTrue("<<'LH_SQL_1'" in out && out.trimEnd().endsWith("LH_SQL_1"), out)
    }

    @Test
    fun unknownUserTemplatesStillWork(): Unit {
        // a user generator directory overrides a snippet template: the context stays the same
        val dir = java.nio.file.Files.createTempDirectory("lh-sql-user")
        try {
            val t = dir.resolve("snippet/sql-java"); java.nio.file.Files.createDirectories(t)
            java.nio.file.Files.writeString(t.resolve("snippet.mustache"), "MY {{#statements}}{{{sqlLiteral}}} {{/statements}}\n")
            val out = Snippets(dir).render(request(), "sql-java", options)
            assertTrue(out.startsWith("MY \"update orders set status = ?"), out)
        } finally { Tools.deleteTree(dir) }
    }
}
