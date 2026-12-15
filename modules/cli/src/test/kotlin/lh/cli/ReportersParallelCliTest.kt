package lh.cli

import com.sun.net.httpserver.HttpServer
import lh.model.Assertion
import lh.model.HttpSpec
import lh.model.Request
import lh.model.Scripts
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import lh.storage.FolderMeta
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `--reporter tap,github` and `--parallel N`. */
class ReportersParallelCliTest {
    @TempDir lateinit var tmp: Path

    private fun collection(base: String, folders: List<String>, failing: String? = null, scripted: Boolean = false): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "par")
        repo.saveConfig(root, CollectionConfig(name = "par", baseUrl = base))
        for (f in folders) {
            repo.createFolder(root, f, FolderMeta(name = f))
            repo.createRequest(root, f, Request(name = "first", http = HttpSpec("GET", "/$f/1"),
                assertions = listOf(Assertion("status", op = "eq", value = if (f == failing) "500" else "200")),
                scripts = if (scripted) Scripts(post = "lh.variables.set('who', '$f')") else Scripts()))
            repo.createRequest(root, f, Request(name = "second", http = HttpSpec("GET", if (scripted) "/$f/2?who={{who}}" else "/$f/2"), assertions = listOf(Assertion("status", op = "eq", value = "200"))))
        }
        repo.createRequest(root, "", Request(name = "root", http = HttpSpec("GET", "/root"), assertions = listOf(Assertion("status", op = "eq", value = "200"))))
        return root
    }

    @Test fun tapAndGithubReportersWriteFilesAndAcceptCommaLists() {
        RecordingServer().use { srv ->
            val col = collection(srv.base, listOf("a", "b"), failing = "b")
            val out = tmp.resolve("rep")
            val r = captureCli("run", col.toString(), "--reporter", "tap,github", "--reporter", "json", "--out", out.toString())
            assertEquals(1, r.code, r.all)
            val tap = out.resolve("lh-report.tap").readText()
            assertTrue(tap.startsWith("TAP version 13\n1..5\n"), tap)
            assertEquals(1, tap.lines().count { it.startsWith("not ok") }, tap)
            assertTrue(tap.lines().any { it.startsWith("not ok") && "b / first" in it }, tap)
            val gh = out.resolve("lh-report.txt").readText()
            assertEquals(2, gh.lines().count { it.startsWith("::error") }, gh)
            assertTrue("::error title=b / first%3A" in gh, gh)
            assertTrue(out.resolve("lh-report.json").toFile().isFile)
        }
    }

    @Test fun unknownReporterIsAUsageError() {
        val r = captureCli("run", tmp.toString(), "--reporter", "tap,xunit")
        assertEquals(ExitCodes.RUNTIME_OR_USAGE, r.code, r.all)
        assertTrue("unknown reporter 'xunit'" in r.err, r.err)
    }

    @Test fun parallelRunKeepsPlanOrderInTheReport() {
        RecordingServer().use { srv ->
            val folders = listOf("a", "b", "c", "d", "e")
            val col = collection(srv.base, folders)
            val seqOut = tmp.resolve("seq"); val parOut = tmp.resolve("par")
            assertEquals(0, captureCli("run", col.toString(), "--reporter", "tap", "--out", seqOut.toString()).code)
            val p = captureCli("run", col.toString(), "--reporter", "tap", "--out", parOut.toString(), "--parallel", "4")
            assertEquals(0, p.code, p.all)
            assertEquals(seqOut.resolve("lh-report.tap").readText(), parOut.resolve("lh-report.tap").readText(), "report order must not depend on timing")
            assertEquals(22, srv.seen.size)
        }
    }

    @Test fun parallelFoldersReallyOverlapAndHaveIsolatedVariables() {
        // every "/x/1" request waits until all three folders are inside the server: only possible when they run concurrently
        val inside = CountDownLatch(3)
        val overlapped = AtomicInteger()
        val queries = java.util.concurrent.ConcurrentHashMap<String, String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/") { ex ->
                val path = ex.requestURI.path
                if (path.endsWith("/1")) { inside.countDown(); if (inside.await(20, TimeUnit.SECONDS)) overlapped.incrementAndGet() }
                if (path.endsWith("/2")) queries[path] = ex.requestURI.rawQuery.orEmpty()
                val b = "{}".toByteArray()
                ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }; ex.close()
            }
            start()
        }
        try {
            val col = collection("http://127.0.0.1:${server.address.port}", listOf("a", "b", "c"), scripted = true)
            val r = captureCli("run", col.toString(), "--parallel", "3", "--trust")
            assertEquals(0, r.code, r.all)
            assertEquals(3, overlapped.get(), "the three folders did not run concurrently")
            // a variable set by a script in one folder is seen by that folder only
            assertEquals(mapOf("/a/2" to "who=a", "/b/2" to "who=b", "/c/2" to "who=c"), queries.toSortedMap())
        } finally { server.stop(0); (server.executor as java.util.concurrent.ExecutorService).shutdownNow() }
    }

    @Test fun parallelFailureStillExitsOneAndBadValueIsRejected() {
        RecordingServer().use { srv ->
            val col = collection(srv.base, listOf("a", "b", "c"), failing = "c")
            val r = captureCli("run", col.toString(), "--parallel", "3")
            assertEquals(1, r.code, r.all)
            val bad = captureCli("run", col.toString(), "--parallel", "0")
            assertEquals(ExitCodes.CONFIG, bad.code, bad.all)
            assertFalse(bad.err.isBlank())
        }
    }
}
