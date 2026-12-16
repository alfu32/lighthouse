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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `--parallel-requests N` and `--bail` with `--parallel`. */
class ParallelRequestsCliTest {
    @TempDir lateinit var tmp: Path

    private inline fun <T> serve(crossinline handler: (String) -> Int, body: (String) -> T): T {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/") { ex ->
                val status = handler(ex.requestURI.path)
                val b = "{}".toByteArray()
                ex.sendResponseHeaders(status, b.size.toLong()); ex.responseBody.use { it.write(b) }; ex.close()
            }
            start()
        }
        try { return body("http://127.0.0.1:${server.address.port}") } finally { server.stop(0); (server.executor as java.util.concurrent.ExecutorService).shutdownNow() }
    }

    private fun collection(base: String, build: (CollectionRepository, Path) -> Unit): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "pr"); repo.saveConfig(root, CollectionConfig(name = "pr", baseUrl = base))
        build(repo, root)
        return root
    }

    private fun ok(name: String, path: String, status: Int = 200) = Request(name = name, http = HttpSpec("GET", path), assertions = listOf(Assertion("status", op = "eq", value = status.toString())))

    @Test fun requestsOfOneFolderRunConcurrently(): Unit {
        val inside = CountDownLatch(3); val overlapped = AtomicInteger()
        serve({ path -> if (path.startsWith("/f/")) { inside.countDown(); if (inside.await(20, TimeUnit.SECONDS)) overlapped.incrementAndGet() }; 200 }) { base ->
            val col = collection(base) { repo, root -> repo.createFolder(root, "f", FolderMeta(name = "f")); (1..3).forEach { repo.createRequest(root, "f", ok("r$it", "/f/$it")) } }
            val r = captureCli("run", col.toString(), "--parallel-requests", "3")
            assertEquals(0, r.code, r.all)
            assertEquals(3, overlapped.get(), "the three requests of one folder did not overlap")
        }
    }

    @Test fun refusedWhenAScriptUsesSetNextRequestOrWritesVariables(): Unit {
        for ((i, script) in listOf("lh.setNextRequest('x')", "lh.variables.set('a', '1')", "pm.environment.set('a', '1')", "bru.setVar('a', '1')").withIndex()) {
            val hits = CopyOnWriteArrayList<String>()
            serve({ hits += it; 200 }) { base ->
                val col = tmp.resolve("c$i").also { dir ->
                    val repo = CollectionRepository(); repo.create(dir, "pr"); repo.saveConfig(dir, CollectionConfig(name = "pr", baseUrl = base))
                    repo.createRequest(dir, "", ok("one", "/1").copy(scripts = Scripts(post = script))); repo.createRequest(dir, "", ok("two", "/2"))
                }
                val r = captureCli("run", col.toString(), "--parallel-requests", "2", "--trust")
                assertEquals(ExitCodes.CONFIG, r.code, r.all)
                assertTrue("--parallel-requests refused" in r.err && "request 'one.req.yaml'".substringBefore('.') in r.err, r.err)
                assertEquals(emptyList(), hits.toList(), "nothing may run once the flag is refused")
            }
        }
    }

    @Test fun cannotCombineWithParallelAndRejectsZero(): Unit {
        serve({ 200 }) { base ->
            val col = collection(base) { repo, root -> repo.createRequest(root, "", ok("one", "/1")) }
            assertEquals(ExitCodes.CONFIG, captureCli("run", col.toString(), "--parallel-requests", "2", "--parallel", "2").code)
            assertEquals(ExitCodes.CONFIG, captureCli("run", col.toString(), "--parallel-requests", "0").code)
        }
    }

    @Test fun bailStopsTheOtherFolders(): Unit {
        // Two workers, three folders. `a` fails at once. Which of `b`/`c` the second worker takes is not fixed, so the
        // server holds the first request of either one until a/1 has been answered and the bail has had time to spread.
        // With --bail: no folder sends its second request, and the folder that had not started never starts.
        val seen = CopyOnWriteArrayList<String>()
        val aAnswered = CountDownLatch(1)
        serve({ path ->
            seen += path
            if (path == "/b/1" || path == "/c/1") { aAnswered.await(10, TimeUnit.SECONDS); Thread.sleep(1500) }
            if (path == "/a/1") { aAnswered.countDown(); 500 } else 200
        }) { base ->
            val col = collection(base) { repo, root ->
                for (f in listOf("a", "b", "c")) { repo.createFolder(root, f, FolderMeta(name = f)); repo.createRequest(root, f, ok("first", "/$f/1", 200)); repo.createRequest(root, f, ok("second", "/$f/2")) }
            }
            val r = captureCli("run", col.toString(), "--parallel", "2", "--bail")
            assertEquals(1, r.code, r.all)
            assertTrue("/a/1" in seen, seen.toString())
            assertTrue(seen.none { it.endsWith("/2") }, "no second request may be sent after the bail: $seen")
            assertTrue(seen.count { it == "/b/1" || it == "/c/1" } <= 1, "the folder that had not started must not start: $seen")
        }
    }
}
