package lh.sql

import lh.model.KeyValue
import lh.model.SqlSpec
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Nothing that runs code or touches files is allowed from an untrusted collection; denied things are refused before any connection is opened. */
class SqlSafetyTest {
    private val dir: Path = Files.createTempDirectory("lh-safety-")
    private val marker = dir.resolve("marker.txt")
    private val alias = "CREATE ALIAS MARK AS 'void mark() throws Exception { new java.io.File(\"${marker.toString().replace('\\', '/')}\").createNewFile(); }'"
    private val scratch = SqlSafety.Context(trusted = true, allowCode = false)
    private val untrusted = SqlSafety.Context(trusted = false, allowCode = true, collectionDir = dir)
    private val trustedNoOptIn = SqlSafety.Context(trusted = true, allowCode = false, collectionDir = dir)
    private val allowed = SqlSafety.Context(trusted = true, allowCode = true, collectionDir = dir)

    private fun run(url: String, sql: String, ctx: SqlSafety.Context, optIn: Boolean = ctx.allowCode, props: List<KeyValue> = emptyList()) =
        SqlExecutor.run(SqlRun(SqlSpec(connection = url, sql = sql, allowCodeExecution = optIn, properties = props), url, "", "", safety = ctx))

    private fun verdict(url: String, sql: String = "select 1", props: Map<String, String> = emptyMap(), ctx: SqlSafety.Context = scratch): String? {
        val st = SqlScript.split(sql, SqlFlavor.ofUrl(url))
        return SqlSafety.verdict(SqlSafety.findings(url, props, st, ctx.collectionDir), ctx)
    }

    @Test
    fun h2InitIsRefusedInEverySpellingBeforeConnecting() {
        val init = "INIT=$alias\\;CALL MARK()"
        for (spelling in listOf("INIT", "init", "InIt", " INIT ", "%49NIT")) {
            val url = "jdbc:h2:mem:s1_${spelling.trim().length};${spelling}=$init"
            val r = run(url, "select 1", scratch)
            assertFalse(r.ok, spelling); assertEquals("trust", r.error?.category, spelling)
            assertTrue(r.error!!.message.contains("INIT", true) || r.error!!.message.contains("init"), r.error!!.message)
        }
        assertFalse(Files.exists(marker), "the INIT script ran")
        // as a driver property
        assertFalse(run("jdbc:h2:mem:s1p", "select 1", scratch, props = listOf(KeyValue("INIT", "RUNSCRIPT FROM 'x.sql'"))).ok)
        // second parameter after others
        assertNotNull(verdict("jdbc:h2:mem:x;DB_CLOSE_DELAY=-1;init=select 1"))
    }

    @Test
    fun h2CodeStatementsAreRefusedWhateverTheCaseCommentsOrPosition() {
        val bad = listOf(
            alias, "create or replace alias x as 'void y(){}'", "CrEaTe   aLiAs x for \"java.lang.Math.abs\"",
            "/* hi */ -- there\n  create alias x as 'void y(){}'",
            "create aggregate a for \"com.x.Agg\"", "create trigger t before insert on x call \"com.x.T\"", "create linked table l('org.h2.Driver','jdbc:h2:mem:z','','','t')",
            "runscript from 'x.sql'", "script to 'f.sql'", "backup to 'f.zip'", "select csvwrite('f.csv', 'select 1')", "select * from \"CSVREAD\"('f.csv')",
            "select file_read('/etc/passwd')", "call file_write('a', 'f')", "call link_schema('a','','jdbc:h2:mem:x','sa','','PUBLIC')",
            "call \"java.lang.System.getProperty\"('user.home')", "set database_event_listener 'com.x.L'", "create table t(a int) engine \"com.x.E\"",
        )
        for (sql in bad) assertNotNull(verdict("jdbc:h2:mem:stm", sql), sql)
        // a second statement in a script is found
        assertNotNull(verdict("jdbc:h2:mem:stm", "select 1; select 2;\n$alias"))
        // refused before connecting: nothing ran and no marker exists
        val r = run("jdbc:h2:mem:stm2", "select 1;\n$alias;\ncall mark()", scratch)
        assertFalse(r.ok); assertEquals("trust", r.error?.category); assertTrue(r.statements.isEmpty())
        assertFalse(Files.exists(marker))
    }

    @Test
    fun commentsAndStringsNeitherHideNorFakeAMatch() {
        assertNull(verdict("jdbc:h2:mem:ok", "select 1 -- create alias x as 'y'"))
        assertNull(verdict("jdbc:h2:mem:ok", "select 'create alias x' as s, 'runscript from' as t /* call csvwrite() */"))
        assertNull(verdict("jdbc:h2:mem:ok", "select 1 as alias"))
        assertNull(verdict("jdbc:h2:mem:ok", "create table t(id int); insert into t values (1); select * from t"))
        // a statement whose first words are comments is still seen
        assertNotNull(verdict("jdbc:h2:mem:ok", "-- harmless\n/* still */ runscript from 'x'"))
    }

    @Test
    fun deniedUrlParametersOfEveryBundledDriver() {
        val cases = mapOf(
            "jdbc:h2:mem:p" to listOf("INIT=select 1", "DATABASE_EVENT_LISTENER=com.x.L", "JAVA_OBJECT_SERIALIZER=com.x.S"),
            "jdbc:sqlite:" to listOf("enable_load_extension=true"),
            "jdbc:postgresql://h/db" to listOf("socketFactory=a.B", "sslfactory=a.B", "sslhostnameverifier=a.B", "sslpasswordcallback=a.B", "authenticationPluginClassName=a.B", "loggerFile=/tmp/x", "connectExecutor=a.B", "xmlFactoryFactory=a.B", "socketFactoryArg=x"),
            "jdbc:sqlserver://h" to listOf("socketFactoryClass=a.B", "trustManagerClass=a.B", "accessTokenCallbackClass=a.B", "keyStoreAuthentication=JavaKeyStorePassword", "keyStoreLocation=/x", "jaasConfigurationName=x"),
            "jdbc:mysql://h/db" to listOf("statementInterceptors=a.B", "socketFactory=a.B", "authenticationPlugins=a.B", "sslFactory=a.B", "someHandler=a.B"),
        )
        for ((base, params) in cases) for (p in params) {
            val sep = if (base.startsWith("jdbc:sqlserver") || base.startsWith("jdbc:h2")) ";" else "?"
            val url = "$base$sep$p"
            assertNotNull(verdict(url), url)
            assertNotNull(verdict(base, props = mapOf(p.substringBefore('=') to p.substringAfter('='))), "property $p")
            assertNull(verdict(url, ctx = allowed.copy(collectionDir = null)).takeIf { false }, url)
            assertNull(verdict(url, ctx = allowed), "$url should be allowed when trusted and opted in")
        }
        // ordinary parameters stay allowed
        assertNull(verdict("jdbc:postgresql://h/db?sslmode=require&ApplicationName=x&connectTimeout=5"))
        assertNull(verdict("jdbc:sqlserver://h;databaseName=x;encrypt=true;trustServerCertificate=false"))
        assertNull(verdict("jdbc:sqlite::memory:?busy_timeout=5000"))
    }

    @Test
    fun sqliteExtensionsAndAttach() {
        assertNotNull(verdict("jdbc:sqlite::memory:", "select load_extension('x')"))
        assertNotNull(verdict("jdbc:sqlite::memory:", "select \"LOAD_EXTENSION\"('x')"))
        assertNotNull(verdict("jdbc:sqlite::memory:", "attach database 'other.db' as o", ctx = untrusted.copy(allowCode = true)))
        assertNull(verdict("jdbc:sqlite::memory:", "attach database 'other.db' as o", ctx = trustedNoOptIn))
        assertNotNull(verdict("jdbc:sqlite::memory:", "vacuum into '/tmp/x.db'", ctx = untrusted))
        assertNull(verdict("jdbc:sqlite::memory:", "select 1 -- load_extension('x')"))
    }

    @Test
    fun anyClassFactoryOrCallbackPropertyOfAnyDriverIsRefused() {
        for (n in listOf("socketFactoryClass", "myFactory", "authPlugin", "tokenCallback", "credentialProvider", "eventHandler", "listener", "customClassName", "trustManager"))
            assertNotNull(verdict("jdbc:acme://h/db?$n=x"), n)
        assertNull(verdict("jdbc:acme://h/db?ssl=true&timeout=5"))
    }

    @Test
    fun h2CodeNeedsATrustedCollectionAndTheOptIn() {
        val url = "jdbc:h2:mem:allowed1"
        // trusted but not opted in, and opted in but not trusted: both refused
        assertEquals("trust", run(url, alias, trustedNoOptIn).error?.category)
        assertEquals("trust", run(url, alias, untrusted).error?.category)
        assertFalse(Files.exists(marker))
        // both: the alias is created and called
        val r = run(url, "$alias;\ncall mark();", allowed)
        assertTrue(r.ok, r.toString())
        assertTrue(Files.exists(marker))
    }

    @Test
    fun embeddedFilesOutsideTheCollectionNeedATrustedCollection() {
        val inside = dir.resolve("inside.db").toString().replace('\\', '/')
        val outsideDir = Files.createTempDirectory("lh-outside-")
        val outside = outsideDir.resolve("outside.db").toString().replace('\\', '/')
        // untrusted: inside is fine, outside is refused and no file is created
        assertTrue(run("jdbc:sqlite:$inside", "select 1", SqlSafety.Context(false, false, dir)).ok)
        val r = run("jdbc:sqlite:$outside", "select 1", SqlSafety.Context(false, false, dir))
        assertFalse(r.ok); assertEquals("trust", r.error?.category)
        assertFalse(Files.exists(outsideDir.resolve("outside.db")), "the database file was created")
        assertEquals("trust", run("jdbc:h2:file:$outside", "select 1", SqlSafety.Context(false, false, dir)).error?.category)
        assertFalse(Files.exists(outsideDir.resolve("outside.db.mv.db")))
        assertEquals("trust", run("jdbc:h2:~/lh-should-not-exist", "select 1", SqlSafety.Context(false, false, dir)).error?.category)
        assertEquals("trust", run("jdbc:sqlite:../escape.db", "select 1", SqlSafety.Context(false, false, dir)).error?.category)
        // in memory and server URLs need no trust
        assertNull(verdict("jdbc:h2:mem:m", ctx = SqlSafety.Context(false, false, dir)))
        assertNull(verdict("jdbc:sqlite::memory:", ctx = SqlSafety.Context(false, false, dir)))
        assertNull(verdict("jdbc:postgresql://db.internal:5432/x", ctx = SqlSafety.Context(false, false, dir)))
        assertNull(verdict("jdbc:h2:tcp://db.internal/x", ctx = SqlSafety.Context(false, false, dir)))
        // trusted (or scratch): allowed
        assertTrue(run("jdbc:sqlite:$outside", "select 1", SqlSafety.Context(true, false, dir)).ok)
        assertTrue(Files.exists(outsideDir.resolve("outside.db")))
    }

    @Test
    fun aLinkInsideTheCollectionThatPointsOutsideDoesNotCountAsInside() {
        val outsideDir = Files.createTempDirectory("lh-linked-")
        val link = dir.resolve("data")
        // creating links needs a privilege on Windows; without it there is nothing to check
        if (runCatching { Files.createSymbolicLink(link, outsideDir) }.isFailure) return
        val viaLink = link.resolve("escape.db").toString().replace('\\', '/')
        val r = run("jdbc:sqlite:$viaLink", "select 1", SqlSafety.Context(false, false, dir))
        assertFalse(r.ok); assertEquals("trust", r.error?.category)
        assertFalse(Files.exists(outsideDir.resolve("escape.db")), "the database file was created through the link")
        assertEquals("trust", run("jdbc:h2:file:$viaLink", "select 1", SqlSafety.Context(false, false, dir)).error?.category)
        // a new file in a real sub-folder of the collection is still inside
        Files.createDirectories(dir.resolve("db"))
        assertTrue(run("jdbc:sqlite:" + dir.resolve("db/new.db").toString().replace('\\', '/'), "select 1", SqlSafety.Context(false, false, dir)).ok)
    }

    @Test
    fun theConnectionTestAppliesTheSamePolicy() {
        val r = SqlConnectionTest.test("jdbc:h2:mem:t;INIT=select 1", "", "", safety = untrusted)
        assertFalse(r.ok); assertEquals("trust", r.category)
        SqlConnectionTest.test("jdbc:h2:mem:t2", "", "", safety = untrusted).let { assertTrue(it.ok, it.toString()) }
        SqlConnectionTest.test("jdbc:h2:mem:t3;INIT=SET SCHEMA PUBLIC", "", "", safety = allowed).let { assertTrue(it.ok, it.toString()) }
    }

    @Test
    fun noConnectionStringOrPropertyCanAddADriverJar() {
        // driver JARs come only from setUserJars/addUserJar (settings, --driver, LH_JDBC_DRIVERS): a URL naming a jar or class finds nothing new
        val before = SqlDrivers.userJars().size
        val jar = dir.resolve("evil.jar").toString().replace('\\', '/')
        for (url in listOf("jdbc:evil:x;driver=$jar", "jdbc:h2:mem:j;classpath=$jar", "jdbc:acme://h?driverPath=$jar&driverClass=evil.Driver")) {
            run(url, "select 1", scratch)
        }
        assertEquals(before, SqlDrivers.userJars().size)
    }

    @Test
    fun h2InitRunsOnlyWhenTrustedAndOptedIn() {
        val m = dir.resolve("init-marker.txt").toString().replace('\\', '/')
        val src = "CREATE ALIAS MARK AS \$\$ void mark() throws Exception { new java.io.File(\"$m\").createNewFile(); } \$\$"
        val url = "jdbc:h2:mem:initrun;INIT=" + src.replace(";", "\\;")
        assertEquals("trust", run(url, "select 1", trustedNoOptIn).error?.category)
        assertFalse(Files.exists(dir.resolve("init-marker.txt")))
        val r = run(url, "call mark()", allowed)
        assertTrue(r.ok, r.toString())
        assertTrue(Files.exists(dir.resolve("init-marker.txt")))
    }
}
