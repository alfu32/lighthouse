package lh.cli

import com.sun.net.httpserver.HttpServer
import lh.model.Assertion
import lh.model.HttpSpec
import lh.model.Request
import lh.model.Scripts
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CliTest {
    @TempDir lateinit var tmp: Path

    private class Captured(val code: Int, val out: String, val err: String)

    /** Runs the real CLI entry (arg parsing + exit-code mapping) capturing stdout/stderr. */
    private fun cli(vararg args: String): Captured {
        val o = ByteArrayOutputStream(); val e = ByteArrayOutputStream()
        val so = System.out; val se = System.err
        System.setOut(PrintStream(o, true)); System.setErr(PrintStream(e, true))
        try {
            val code = runCli(arrayOf(*args))
            return Captured(code, o.toString(), e.toString())
        } finally { System.setOut(so); System.setErr(se) }
    }

    private fun server(): HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            val b = """{"ok":true,"path":"${ex.requestURI.path}"}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }; ex.close()
        }
        start()
    }

    private fun collection(base: String, failing: Boolean = false, scripted: Boolean = false): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "e2e")
        repo.saveConfig(root, CollectionConfig(name = "e2e", baseUrl = base))
        repo.createRequest(root, "", Request(name = "01 ping", http = HttpSpec("GET", "/ping"),
            assertions = listOf(Assertion("status", op = "eq", value = if (failing) "500" else "200"), Assertion("jsonpath", path = "$.ok", op = "eq", value = "true")),
            scripts = if (scripted) Scripts(tests = "lh.test('script ran', () => lh.expect(lh.response.code).to.equal(200)); console.log('hello from script')") else Scripts()))
        return root
    }

    @Test fun e2eRunProducesJsonAndJUnitReportsAndExitsZero() {
        val srv = server()
        try {
            val root = collection("http://127.0.0.1:${srv.address.port}")
            val outDir = tmp.resolve("reports")
            val r = cli("run", root.toString(), "-r", "console", "-r", "json", "-r", "junit", "-o", outDir.toString())
            assertEquals(0, r.code, r.err + r.out)
            assertTrue("01 ping" in r.out, r.out)
            val json = Files.readString(outDir.resolve("lh-report.json"))
            assertTrue("\"01 ping\"" in json && "\"passed\"" in json || "01 ping" in json, json)
            val junit = Files.readString(outDir.resolve("lh-report.xml"))
            assertTrue(junit.contains("<testsuite") && junit.contains("01 ping"), junit)
            assertFalse(junit.contains("<failure"), junit)
        } finally { srv.stop(0) }
    }

    @Test fun failingAssertionExitsOne() {
        val srv = server()
        try {
            val r = cli("run", collection("http://127.0.0.1:${srv.address.port}", failing = true).toString())
            assertEquals(1, r.code, r.out + r.err)
            assertTrue("✗" in r.out, r.out)
        } finally { srv.stop(0) }
    }

    @Test fun scriptsRunOnlyWithTrust() {
        val srv = server()
        try {
            val root = collection("http://127.0.0.1:${srv.address.port}", scripted = true)
            val untrusted = cli("run", root.toString())
            assertEquals(0, untrusted.code, untrusted.out + untrusted.err)
            assertTrue("not trusted" in untrusted.out, untrusted.out)
            assertFalse("script ran" in untrusted.out)
            val trusted = cli("run", root.toString(), "--trust")
            assumeTrue("scripting unavailable" !in trusted.err, "QuickJS natives not available here")
            assertEquals(0, trusted.code, trusted.out + trusted.err)
            assertTrue("script ran" in trusted.out && "hello from script" in trusted.out, trusted.out)
        } finally { srv.stop(0) }
    }

    @Test fun configErrorsExitThree() {
        val notCollection = Files.createDirectories(tmp.resolve("empty"))
        assertEquals(3, cli("run", notCollection.toString()).code)
        val srv = server()
        try {
            val root = collection("http://127.0.0.1:${srv.address.port}")
            val r = cli("run", root.toString(), "--env", "nope")
            assertEquals(3, r.code); assertTrue("unknown environment" in r.err, r.err)
            assertEquals(3, cli("run", root.toString(), "--request", "does-not-exist").code)
        } finally { srv.stop(0) }
    }

    @Test fun anUnreadableRequestFileIsNotSilentlySkippedAndExitsThree() {
        val srv = server()
        try {
            val root = collection("http://127.0.0.1:${srv.address.port}")
            assertEquals(0, cli("run", root.toString()).code, "baseline: the valid collection passes")
            // A typo in one request file: the valid request still runs, but the run can no longer look green.
            Files.writeString(root.resolve("02 typo.req.yaml"), "format: 1\nname: Typo\nprotocol: net\nnet:\n  host: h\n  port: \"{{p}}\"\n")
            val r = cli("run", root.toString())
            assertEquals(3, r.code, r.err)
            assertTrue("error: 02 typo.req.yaml: invalid request file" in r.err, r.err)
            assertTrue("1 file(s) in the collection could not be read" in r.err, r.err)
            assertTrue("01 ping" in r.out, "the readable request still ran: ${r.out}")
            // A broken folder file would silently drop that folder's inherited auth and headers: same rule.
            Files.delete(root.resolve("02 typo.req.yaml"))
            Files.createDirectories(root.resolve("sub")); Files.writeString(root.resolve("sub/_folder.yaml"), "format: 1\nname: [unclosed\n")
            assertEquals(3, cli("run", root.toString()).code)
        } finally { srv.stop(0) }
    }

    @Test fun usageErrorsExitTwo() {
        assertEquals(2, cli("run").code)
        assertEquals(2, cli("run", tmp.toString(), "--reporter", "bogus").code)
        assertEquals(2, cli("frobnicate").code)
    }

    @Test fun versionPrints() {
        val r = cli("version")
        assertEquals(0, r.code); assertTrue(r.out.startsWith("lh "), r.out)
    }

    @Test fun importCreatesCollectionFromCurlFile() {
        val f = tmp.resolve("req.sh"); Files.writeString(f, "curl -X POST https://api.example.com/items -H 'Content-Type: application/json' -d '{\"a\":1}'\n")
        val target = tmp.resolve("imported")
        val r = cli("import", f.toString(), "-o", target.toString())
        assertEquals(0, r.code, r.err + r.out)
        assertTrue(CollectionRepository().isCollection(target))
        assertEquals(1, CollectionRepository().load(target).requests().count())
    }

    /** FR-RUN-06: the runner and CLI never reference AWT/Swing (no display needed, GUI classes never loaded). */
    @Test fun noAwtOrSwingReferencesInLighthouseClasses() {
        val markers = listOf("/twa/avaj".reversed(), "/gniws/xavaj".reversed()).map { it.toByteArray() }
        val offenders = mutableListOf<String>()
        fun scan(name: String, bytes: ByteArray) {
            if (name.startsWith("lh/") && name.endsWith(".class") && markers.any { m -> indexOf(bytes, m) >= 0 }) offenders += name
        }
        System.getProperty("java.class.path").split(java.io.File.pathSeparator).forEach { entry ->
            val p = Path.of(entry)
            if (Files.isDirectory(p)) Files.walk(p).use { s -> s.filter { it.toString().endsWith(".class") }.forEach { scan(p.relativize(it).toString().replace('\\', '/'), Files.readAllBytes(it)) } }
            else if (entry.endsWith(".jar") && Files.isRegularFile(p)) java.util.zip.ZipFile(p.toFile()).use { z -> z.entries().asSequence().filter { it.name.startsWith("lh/") && it.name.endsWith(".class") }.forEach { scan(it.name, z.getInputStream(it).readBytes()) } }
        }
        assertTrue(offenders.isEmpty(), "AWT/Swing referenced from: $offenders")
    }

    private fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..hay.size - needle.size) { for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer; return i }
        return -1
    }
}
