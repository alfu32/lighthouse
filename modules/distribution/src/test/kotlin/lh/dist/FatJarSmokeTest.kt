package lh.dist

import com.sun.net.httpserver.HttpServer
import lh.model.Assertion
import lh.model.HttpSpec
import lh.model.Request
import lh.model.Scripts
import lh.model.SqlParam
import lh.model.SqlSpec
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Runs the produced jars with the REAL `java -jar` (our own jar through the JDK launcher; nothing else is spawned) in a
 * throw-away native cache dir, the way a user would, and checks what only holds when packaging is right: the injected
 * version, native extraction from the jar, a script run through QuickJS, merged ServiceLoader registrations.
 */
class FatJarSmokeTest {
    private val jars get() = TestJars.jars.also { assertTrue(it.isNotEmpty(), "no jars given: run through Gradle (:distribution:smokeTestFatJar)") }

    /** The native-dependent steps need the host platform's library inside the jar; in CI (real zip given) its absence is a failure. */
    private fun requireHostNative(jar: Path): Boolean {
        val has = TestJars.hasHostNative(jar)
        if (!has) {
            assertTrue(!TestJars.requireNatives, "${jar.fileName} has no native for ${TestJars.host} although natives were required")
            println("SKIP native steps for ${jar.fileName}: no libqjs for ${TestJars.host} (build without -Plh.quickjs.zip/jar)")
        }
        return has
    }

    @Test fun versionIsTheInjectedOneForCliAndDesktop() {
        for (jar in jars) {
            val cache = tempDir("lh-smoke-cache")
            val r = runJar(jar, cache, "version")
            assertEquals(0, r.code, r.text)
            assertEquals("lh ${TestJars.version}", r.output.trim(), "lh version of ${jar.fileName}")
            val sc = runJar(jar, cache, SelfCheck.FLAG)
            assertEquals("${TestJars.version}", Regex("(?m)^app.version=(.*)$").find(sc.output)?.groupValues?.get(1), "desktop version via Package.getImplementationVersion in the shaded jar\n${sc.text}")
        }
    }

    @Test fun serviceLoaderRegistrationsAreMergedAtRuntime() {
        for (jar in jars) {
            val sc = runJar(jar, tempDir("lh-smoke-cache"), SelfCheck.FLAG)
            assertEquals(0, sc.code, sc.text)
            val kv = sc.output.lines().filter { '=' in it }.associate { it.substringBefore('=') to it.substringAfter('=') }
            assertEquals(setOf("ai", "graphql", "grpc", "http", "mcp", "mqtt", "net", "session", "soap", "socketio", "sql", "sse", "websocket"), kv.getValue("engines").split(',').toSet(), sc.text)
            assertTrue("io.grpc.okhttp.OkHttpChannelProvider" in kv.getValue("service.io.grpc.ManagedChannelProvider"), sc.text)
            assertTrue("io.grpc.internal.DnsNameResolverProvider" in kv.getValue("service.io.grpc.NameResolverProvider"), sc.text)
            assertTrue(kv.getValue("service.io.grpc.LoadBalancerProvider").split(',').size >= 3, sc.text)
            assertTrue(kv.getValue("jar").endsWith(jar.fileName.toString()), "must run from the jar under test: ${kv["jar"]}")
        }
    }

    @Test fun doctorLoadsTheNativeFromTheExtractedHashCache() {
        for (jar in jars) {
            if (!requireHostNative(jar)) continue
            val cache = tempDir("lh-smoke-cache")
            val cold = runJar(jar, cache, "doctor")
            assertEquals(0, cold.code, cold.text)
            assertTrue("Result: all checks passed" in cold.output, cold.text)
            val loadedFrom = Regex("library lib(?:qjs)\\.\\w+: loaded from (.+?) \\(sha256").find(cold.output)?.groupValues?.get(1) ?: error("no 'loaded from' line:\n${cold.text}")
            val lib = Path.of(loadedFrom)
            assertTrue(lib.startsWith(cache), "native must be extracted into the -Dlh.native.dir cache $cache, was $lib")
            assertEquals(64, lib.parent.fileName.toString().length, "content-addressed dir named by sha256: $lib")
            assertTrue(Files.isRegularFile(lib))
            assertTrue("bundled natives" in cold.output, "doctor must list the natives the jar carries\n${cold.text}")
            val warm = runJar(jar, cache, "doctor")
            assertEquals(0, warm.code, warm.text)
            assertTrue(loadedFrom in warm.output, "warm run must reuse the same extracted file\n${warm.text}")
            println("TIMING ${jar.fileName} doctor cold=${cold.millis}ms warm=${warm.millis}ms")
        }
    }

    @Test fun runsACollectionWithAQuickJsScriptAgainstALocalServer() {
        for (jar in jars) {
            if (!requireHostNative(jar)) continue
            val tmp = tempDir("lh-smoke-run")
            val seen = Collections.synchronizedList(mutableListOf<String>())
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { ex ->
                    seen += ex.requestURI.path
                    val b = """{"ok":true,"path":"${ex.requestURI.path}"}""".toByteArray()
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }; ex.close()
                }
                start()
            }
            try {
                val root = tmp.resolve("col")
                val repo = CollectionRepository()
                repo.create(root, "smoke")
                repo.saveConfig(root, CollectionConfig(name = "smoke", baseUrl = "http://127.0.0.1:${server.address.port}"))
                repo.createRequest(root, "", Request(
                    name = "01 ping", http = HttpSpec("GET", "/ping"),
                    assertions = listOf(Assertion("status", op = "eq", value = "200"), Assertion("jsonpath", path = "$.ok", op = "eq", value = "true")),
                    scripts = Scripts(tests = "lh.test('script ran in quickjs', () => lh.expect(lh.response.code).to.equal(200)); console.log('hello from the fat jar')"),
                ))
                val reports = tmp.resolve("reports")
                val r = runJar(jar, tempDir("lh-smoke-cache"), "run", root.toString(), "--trust", "-r", "console", "-r", "json", "-o", reports.toString())
                assertEquals(0, r.code, r.text)
                assertTrue("script ran in quickjs" in r.output && "hello from the fat jar" in r.output, r.text)
                assertEquals(listOf("/ping"), seen.toList(), "the request must have reached the server exactly once")
                assertTrue(Files.readString(reports.resolve("lh-report.json")).contains("01 ping"))
            } finally { server.stop(0); tmp.toFile().deleteRecursively() }
        }
    }

    /** SQL requests against the bundled SQLite (in-process native library) and H2 drivers, found through the merged java.sql.Driver registrations. */
    @Test fun runsSqlRequestsAgainstSqliteAndH2FromTheJar() {
        for (jar in jars) {
            val tmp = tempDir("lh-smoke-sql")
            try {
                val root = tmp.resolve("col")
                val repo = CollectionRepository()
                repo.create(root, "sqlsmoke")
                val db = root.resolve("smoke.db").toString().replace('\\', '/')
                repo.saveConfig(root, CollectionConfig(name = "sqlsmoke"))
                repo.createRequest(root, "", Request(name = "01 sqlite", protocol = "sql", sql = SqlSpec(connection = "jdbc:sqlite:$db", sql = "create table t(a integer); insert into t values (1), (2); select count(*) as n from t"),
                    assertions = listOf(Assertion("row-count", op = "eq", value = "1"))))
                repo.createRequest(root, "", Request(name = "02 h2", protocol = "sql", sql = SqlSpec(connection = "jdbc:h2:mem:smoke", sql = "select :x as x", params = listOf(SqlParam("x", "int", "5"))),
                    assertions = listOf(Assertion("row-count", op = "eq", value = "1"))))
                val r = runJar(jar, tempDir("lh-smoke-cache"), "run", root.toString())
                assertEquals(0, r.code, r.text)
                assertTrue("01 sqlite" in r.output && "02 h2" in r.output, r.text)
                if (TestJars.hasHostNative(jar)) assertTrue("sql: bundled JDBC drivers" in runJar(jar, tempDir("lh-smoke-cache"), "doctor").output)
            } finally { tmp.toFile().deleteRecursively() }
        }
    }

    @Test fun noArgumentsOnAHeadlessMachinePrintsTheCliHelp() {
        for (jar in jars) {
            val r = runJar(jar, tempDir("lh-smoke-cache"))   // runJar sets -Djava.awt.headless=true
            assertTrue("run" in r.output && "doctor" in r.output && "import" in r.output, "expected the CLI help listing its commands\n${r.text}")
            val gui = runJar(jar, tempDir("lh-smoke-cache"), "gui")
            assertEquals(2, gui.code, gui.text)
            assertTrue("headless" in gui.output, gui.text)
        }
    }

    @Test fun aPlatformJarOnAnotherPlatformExplainsWhereToGetTheUniversalJar() {
        for (jar in jars) {
            if (!jar.fileName.toString().contains(TestJars.host.toString())) continue   // only per-platform jars
            val other = if (TestJars.host.os == "linux") "macos-aarch64" else "linux-x86_64"
            val r = runJar(jar, tempDir("lh-smoke-cache"), "doctor", extraJvm = listOf("-Dlh.native.platform=$other"))
            assertTrue(r.code != 0, r.text)
            assertTrue("not bundled for $other" in r.output && "universal lighthouse-<version>-all.jar" in r.output && "bundles natives for: ${TestJars.host}" in r.output, r.text)
        }
    }
}
