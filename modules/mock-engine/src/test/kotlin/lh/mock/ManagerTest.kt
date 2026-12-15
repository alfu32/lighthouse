package lh.mock

import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.test.Test
import kotlinx.coroutines.launch
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ManagerTest {
    private fun def(name: String, body: String = "v1", port: Int = 0) =
        yaml("name: $name\nport: $port\nroutes:\n  - match: { path: /a }\n    response: { body: $body }\n")

    private fun eventually(timeoutMs: Long = 8000, what: String = "condition", cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) { if (runCatching(cond).getOrDefault(false)) return; Thread.sleep(25) }
        throw AssertionError("timed out waiting for $what")
    }

    @Test fun startsSeveralMocksIndependentlyAndReportsStatus() {
        MockManager(watchFiles = false).use { m ->
            val a = m.start(def("a", "A")); val b = m.start(def("b", "B"))
            assertNotNull(a.baseUrl); assertTrue(a.port != b.port)
            assertEquals("A", Client(a.baseUrl!!).get("/a").body()); assertEquals("B", Client(b.baseUrl!!).get("/a").body())
            assertEquals(listOf("a", "b"), m.statuses().map { it.name })
            assertEquals(1L, m.status("a").requestsServed)
            assertEquals(MockState.RUNNING, m.status("a").state)
            assertEquals("127.0.0.1", a.host)
        }
    }

    @Test fun stopFreesThePortAndClosesConnections() {
        MockManager(watchFiles = false).use { m ->
            val st = m.start(def("s"))
            val c = Client(st.baseUrl!!); assertEquals(200, c.get("/a").statusCode())
            val stopped = m.stop("s")
            assertEquals(MockState.STOPPED, stopped.state); assertNull(stopped.baseUrl)
            assertTrue(runCatching { c.get("/a") }.isFailure)
            ServerSocket(st.port).close()                      // port is bindable again
            m.start(def("s", port = st.port))                  // and the mock can restart on it
            assertEquals(200, Client(m.status("s").baseUrl!!).get("/a").statusCode())
        }
    }

    @Test fun cannotStartTwoMocksWithTheSameName() {
        MockManager(watchFiles = false).use { m ->
            m.start(def("dup"))
            assertContains(assertFailsWith<MockStartException> { m.start(def("dup")) }.message!!, "already running")
        }
    }

    @Test fun portConflictWithAnotherProcessGivesActionableDiagnostics() {
        ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { taken ->
            MockManager(watchFiles = false).use { m ->
                val e = assertFailsWith<MockStartException> { m.start(def("c", port = taken.localPort)) }
                assertContains(e.message!!, "already in use"); assertContains(e.message!!, "${taken.localPort}")
                assertContains(e.message!!, "port: 0")
                val suggestion = assertNotNull(e.suggestedPort)
                assertTrue(suggestion != taken.localPort)
                ServerSocket(suggestion).close()               // suggestion is really free
                val st = m.status("c")
                assertEquals(MockState.FAILED, st.state); assertContains(st.lastError!!, "already in use")
                // fixing the port and starting again under the same name works
                assertEquals(MockState.RUNNING, m.start(def("c", port = 0)).state)
            }
        }
    }

    @Test fun portConflictBetweenManagedMocksNamesTheOtherMock() {
        MockManager(watchFiles = false).use { m ->
            val a = m.start(def("first"))
            val e = assertFailsWith<MockStartException> { m.start(def("second", port = a.port)) }
            assertContains(e.message!!, "already used by running mock 'first'")
        }
    }

    @Test fun invalidDefinitionsAreRejectedWithAllProblems() {
        MockManager(watchFiles = false).use { m ->
            val bad = MockDef(name = "bad", port = 99999, routes = listOf(RouteDef()))
            val msg = assertFailsWith<MockStartException> { m.start(bad) }.message!!
            assertContains(msg, "out of range"); assertContains(msg, "needs one of")
        }
    }

    @Test fun startFromFileAndReloadOnDemandKeepsPortAndState() {
        val dir = Files.createTempDirectory("lhmgr")
        try {
            val f = dir.resolve("api.mock.yaml")
            Files.writeString(f, "name: api\nstate: { k: v }\nroutes:\n  - match: { path: /a }\n    response: { body: one }\n")
            MockManager(watchFiles = false).use { m ->
                val st = m.start(f); val c = Client(st.baseUrl!!)
                assertEquals("one", c.get("/a").body())
                Files.writeString(f, "name: api\nroutes:\n  - match: { path: /a }\n    response: { body: two }\n  - match: { path: /b }\n    response: { body: bee }\n")
                val after = m.reload("api")
                assertEquals(st.port, after.port); assertEquals(2, after.routes); assertNull(after.lastError)
                assertEquals("two", c.get("/a").body()); assertEquals("bee", c.get("/b").body())
                assertEquals("v", m.runtime("api").stateSnapshot()["k"]?.let(JsonPathLite::asString))   // state survived
                assertEquals(3L, m.status("api").requestsServed)                                       // log survived
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun brokenReloadKeepsServingThePreviousRoutes() {
        val dir = Files.createTempDirectory("lhmgr")
        try {
            val f = dir.resolve("m.mock.yaml")
            Files.writeString(f, "name: m\nroutes:\n  - match: { path: /a }\n    response: { body: good }\n")
            MockManager(watchFiles = false).use { m ->
                val c = Client(m.start(f).baseUrl!!)
                Files.writeString(f, "name: m\nroutes:\n  - match: { path: \"/a/{\" }\n    response: { body: x }\n")
                val st = m.reload("m")
                assertContains(st.lastError!!, "Reload failed, keeping previous routes"); assertContains(st.lastError!!, "bad path pattern")
                assertEquals("good", c.get("/a").body())
                Files.writeString(f, "name: m\nroutes:\n  - match: { path: /a }\n    response: { body: fixed }\n")
                assertNull(m.reload("m").lastError); assertEquals("fixed", c.get("/a").body())
                Files.writeString(f, "name: renamed\nroutes: []\n")
                assertContains(m.reload("m").lastError!!, "cannot change on reload")
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun fileWatcherHotReloadsAfterDebounce() {
        val dir = Files.createTempDirectory("lhwatch")
        try {
            val f = dir.resolve("w.mock.yaml")
            Files.writeString(f, "name: w\nroutes:\n  - match: { path: /a }\n    response: { body: before }\n")
            MockManager(watchFiles = true, reloadDebounceMs = 100).use { m ->
                val c = Client(m.start(f).baseUrl!!)
                assertEquals("before", c.get("/a").body())
                // editors write via temp+rename or in-place; do both across the test
                val tmp = dir.resolve("w.tmp"); Files.writeString(tmp, "name: w\nroutes:\n  - match: { path: /a }\n    response: { body: after }\n")
                Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                eventually(what = "hot reload (rename)") { c.get("/a").body() == "after" }
                Files.writeString(f, "name: w\nroutes:\n  - match: { path: /a }\n    response: { body: inplace }\n")
                eventually(what = "hot reload (in place)") { c.get("/a").body() == "inplace" }
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun portChangeOnReloadRebinds() {
        val dir = Files.createTempDirectory("lhmgr")
        try {
            val free = ServerSocket(0).use { it.localPort }
            val f = dir.resolve("p.mock.yaml")
            Files.writeString(f, "name: p\nroutes:\n  - match: { path: /a }\n    response: { body: x }\n")
            MockManager(watchFiles = false).use { m ->
                val old = m.start(f)
                Files.writeString(f, "name: p\nport: $free\nroutes:\n  - match: { path: /a }\n    response: { body: y }\n")
                val st = m.reload("p")
                assertEquals(free, st.port); assertEquals("y", Client(st.baseUrl!!).get("/a").body())
                assertTrue(runCatching { Client(old.baseUrl!!).get("/a") }.isFailure)
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun eventsAreEmitted() {
        MockManager(watchFiles = false).use { m ->
            val seen = java.util.concurrent.CopyOnWriteArrayList<ManagerEvent>()
            val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch { m.events.collect { seen += it } }
            m.start(def("ev")); m.stop("ev")
            eventually(what = "events") { seen.size >= 2 }
            assertTrue(seen[0] is ManagerEvent.Started && seen[1] is ManagerEvent.Stopped)
            job.cancel()
        }
    }

    @Test fun bindsLoopbackOnlyByDefault() {
        MockManager(watchFiles = false).use { m ->
            val st = m.start(def("lo"))
            assertEquals("127.0.0.1", st.host)
            val nonLoopback = java.net.NetworkInterface.getNetworkInterfaces().asSequence().flatMap { it.inetAddresses.asSequence() }
                .firstOrNull { !it.isLoopbackAddress && it is java.net.Inet4Address }
            if (nonLoopback != null) assertTrue(runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress(nonLoopback, st.port), 500) } }.isFailure)
        }
    }

    @Test fun removeRequiresStopped() {
        MockManager(watchFiles = false).use { m ->
            m.start(def("r"))
            assertFailsWith<IllegalArgumentException> { m.remove("r") }
            m.stop("r"); m.remove("r")
            assertFailsWith<NoSuchElementException> { m.status("r") }
        }
    }
}
