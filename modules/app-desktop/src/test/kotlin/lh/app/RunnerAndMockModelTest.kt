package lh.app

import kotlinx.coroutines.runBlocking
import lh.app.vm.AppController
import lh.app.vm.MockModel
import lh.app.vm.RunScope
import lh.app.vm.RunnerModel
import lh.app.vm.RunnerStatus
import lh.mock.MockManager
import lh.model.Assertion
import lh.model.HttpSpec
import lh.model.Request
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private fun AppController.collectionWith(vararg requests: Request, folderFor: Map<String, String> = emptyMap()): Path {
    val root = tempDir("run-")
    workspace.createCollection(root, "Suite")
    for (r in requests) {
        val folder = folderFor[r.name]?.let { workspace.createFolder(root, "", it) } ?: ""
        val item = workspace.createRequest(root, folder, r.name, "GET", r.http!!.url)
        workspace.saveRequest(root, item.path, r.copy(name = item.request.name))
    }
    return root
}

private fun req(name: String, url: String = "http://x/$name", vararg assertions: Assertion) = Request(name = name, http = HttpSpec("GET", url), assertions = assertions.toList())

class RunnerModelTest {

    @Test
    fun runsTheWholeCollectionAndFillsTheResultsTable() {
        val c = newController(tempDir())
        val root = c.collectionWith(req("one", assertions = arrayOf(Assertion("status", op = "eq", value = "200"))), req("two"), req("three", assertions = arrayOf(Assertion("status", op = "eq", value = "500"))))
        val m = RunnerModel(c)
        m.useCollection(root)
        runBlocking { m.start().join() }
        val finished = assertIs<RunnerStatus.Finished>(m.status.value, m.status.value.toString())
        assertEquals(3, m.rows.value.size)
        assertEquals(mapOf("one" to true, "two" to true, "three" to false), m.rows.value.associate { it.name to it.passed })
        assertFalse(finished.report.passed)
        assertTrue(m.hasFailures)
        assertTrue(m.console.value.any { it.contains("✗ three") }, m.console.value.toString())
        // per-request details: response body is kept for the details pane
        assertNotNull(m.rows.value.first().response)
        val failed = m.rows.value.first { it.name == "three" }
        assertTrue(m.details(failed).contains("✗"), m.details(failed))
        c.close()
    }

    @Test
    fun rerunFailedRunsOnlyTheFailingRequests() {
        val c = newController(tempDir())
        val root = c.collectionWith(req("ok"), req("bad", assertions = arrayOf(Assertion("status", op = "eq", value = "404"))))
        val m = RunnerModel(c)
        m.useCollection(root)
        runBlocking { m.start().join() }
        assertEquals(2, m.rows.value.size)
        runBlocking { m.rerunFailed().join() }
        assertEquals(listOf("bad"), m.rows.value.map { it.name })
        c.close()
    }

    @Test
    fun scopesSelectedRequestsAndFolders() {
        val c = newController(tempDir())
        val root = c.collectionWith(req("a"), req("b"), req("c"), folderFor = mapOf("c" to "sub"))
        val m = RunnerModel(c)
        m.useCollection(root)
        val all = m.requests()
        assertEquals(3, all.size)
        m.update { it.copy(scope = RunScope.SELECTED, selected = setOf(all.first { r -> r.name == "b" }.path)) }
        runBlocking { m.start().join() }
        assertEquals(listOf("b"), m.rows.value.map { it.name })
        m.update { it.copy(scope = RunScope.FOLDER, folder = "sub") }
        runBlocking { m.start().join() }
        assertEquals(listOf("c"), m.rows.value.map { it.name })
        // nothing ticked -> a clear message, not a crash
        m.update { it.copy(scope = RunScope.SELECTED, selected = emptySet()) }
        runBlocking { m.start().join() }
        assertIs<RunnerStatus.Failed>(m.status.value)
        c.close()
    }

    @Test
    fun dataFilesDriveIterationsAndVariables() {
        val engine = FakeEngine()
        val c = newController(tempDir(), engine)
        val root = c.collectionWith(req("item", url = "http://x/items/{{id}}"))
        val csv = Files.writeString(tempDir().resolve("ids.csv"), "id\n7\n8\n9\n")
        val m = RunnerModel(c)
        m.useCollection(root)
        m.update { it.copy(dataFile = csv) }
        runBlocking { m.start().join() }
        assertEquals(3, m.rows.value.size)
        assertEquals(listOf(1, 2, 3), m.rows.value.map { it.iteration })
        assertEquals(listOf("http://x/items/7", "http://x/items/8", "http://x/items/9"), engine.sent.map { it.request.http!!.url })
        // bad data file is reported, not thrown
        m.update { it.copy(dataFile = tempDir().resolve("missing.csv")) }
        runBlocking { m.start().join() }
        assertIs<RunnerStatus.Failed>(m.status.value)
        c.close()
    }

    @Test
    fun exportsHtmlJUnitAndJsonReports() {
        val c = newController(tempDir())
        val root = c.collectionWith(req("only", assertions = arrayOf(Assertion("status", op = "eq", value = "200"))))
        val m = RunnerModel(c)
        m.useCollection(root)
        val out = tempDir()
        runCatching { m.export("html", out.resolve("r.html")) }.let { assertTrue(it.isFailure, "no run yet") }
        runBlocking { m.start().join() }
        val html = m.export("html", out.resolve("r.html")); assertTrue(Files.readString(html).contains("only"))
        val junit = m.export("junit", out.resolve("r.xml")); assertTrue(Files.readString(junit).contains("<testsuite"))
        val json = m.export("json", out.resolve("r.json")); assertTrue(Files.readString(json).contains("\"only\""))
        c.close()
    }

    @Test
    fun cancelStopsARunInFlight() {
        val slow = object : lh.exec.ProtocolEngine {
            override val id = "http"
            override val capabilities = emptySet<lh.exec.Capability>()
            override fun execute(request: lh.exec.ResolvedRequest) = kotlinx.coroutines.flow.flow<lh.exec.ExecEvent> { kotlinx.coroutines.delay(60_000) }
        }
        val c = newController(tempDir(), slow)
        val root = c.collectionWith(req("slow"))
        val m = RunnerModel(c)
        m.useCollection(root)
        val job = m.start()
        Thread.sleep(300)
        assertTrue(m.running)
        m.cancel()
        runBlocking { job.join() }
        assertIs<RunnerStatus.Cancelled>(m.status.value)
        c.close()
    }
}

class MockModelTest {

    private fun mockYaml(name: String, port: Int = 0) = "name: $name\nhost: 127.0.0.1\nport: $port\nroutes:\n  - match: { path: /hello }\n    response: { body: hi }\n"

    @Test
    fun listsMockFilesStartsThemServesRequestsAndLogsThem() {
        val c = newController(tempDir())
        val root = tempDir("mock-")
        Files.createDirectories(root.resolve("mocks"))
        Files.writeString(root.resolve("mocks/api.mock.yaml"), mockYaml("api"))
        Files.createDirectories(root.resolve("node_modules/x"))
        Files.writeString(root.resolve("node_modules/x/ignored.mock.yaml"), mockYaml("ignored"))
        val m = MockModel(c) { MockManager(watchFiles = false) }
        m.scan(root)
        assertEquals(listOf("mocks/api.mock.yaml"), m.rows.value.map { it.relative })
        assertFalse(m.rows.value.single().running)

        assertTrue(m.start("mocks/api.mock.yaml"), m.message.value.orEmpty())
        val row = m.rows.value.single()
        assertTrue(row.running)
        val url = assertNotNull(row.url)
        val resp = java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("$url/hello")).build(), java.net.http.HttpResponse.BodyHandlers.ofString())
        assertEquals("hi", resp.body())
        java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create("$url/nope")).build(), java.net.http.HttpResponse.BodyHandlers.ofString())
        val deadline = System.currentTimeMillis() + 5000
        while (m.log.value.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(50)
        assertEquals(listOf("/hello", "/nope"), m.log.value.map { it.path })
        assertEquals(listOf(true, false), m.log.value.map { it.matched })
        m.refresh()
        assertEquals(2L, m.rows.value.single().status!!.requestsServed)

        assertTrue(m.stop("mocks/api.mock.yaml"))
        assertFalse(m.rows.value.single().running)
        m.clearLog()
        assertTrue(m.log.value.isEmpty())
        m.close(); c.close()
    }

    @Test
    fun invalidMockFileReportsAnErrorInsteadOfCrashing() {
        val c = newController(tempDir())
        val root = tempDir("mock-")
        Files.writeString(root.resolve("bad.mock.yaml"), "name: bad\nroutes: [oops")
        val m = MockModel(c) { MockManager(watchFiles = false) }
        m.scan(root)
        assertFalse(m.start("bad.mock.yaml"))
        assertTrue(m.message.value!!.isNotBlank())
        m.close(); c.close()
    }
}
