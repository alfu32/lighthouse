@file:OptIn(InternalDriverTestApi::class)

package lh.app.proto.sql

import com.sun.net.httpserver.HttpServer
import lh.app.newController
import lh.app.tempDir
import lh.app.vm.DriverDl
import lh.app.vm.DriverDownloadModel
import lh.app.vm.DriverDownloadsProvider
import lh.app.vm.DriverRegistry
import lh.app.vm.ResponseState
import lh.app.vm.SettingsDriverRegistry
import lh.app.vm.StatusLine
import lh.model.Request
import lh.model.SqlSpec
import lh.sql.CatalogEntry
import lh.sql.DriverArtifact
import lh.sql.DriverDownloads
import lh.sql.InternalDriverTestApi
import lh.sql.SqlDrivers
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The helper's download state machine and the status line, without a window; the "repository" is a server on 127.0.0.1. */
class DriverDownloadVmTest {
    private val requests = CopyOnWriteArrayList<String>()
    private val release = CountDownLatch(1)
    @Volatile private var mode = "ok"
    private val bytes = Files.readAllBytes(Path.of(Class.forName("org.h2.Driver").protectionDomain.codeSource.location.toURI()))
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            requests += ex.requestURI.path
            try {
                when (mode) {
                    "404" -> ex.sendResponseHeaders(404, -1)
                    "stall" -> { ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.write(bytes, 0, 70_000); ex.responseBody.flush(); release.await(20, TimeUnit.SECONDS) }
                    "tampered" -> { ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.write(bytes.copyOf().also { it[100] = (it[100] + 1).toByte() }) }
                    else -> { ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.write(bytes) }
                }
            } catch (_: Exception) {}
            ex.close()
        }
        start()
    }
    private val base get() = "http://127.0.0.1:${server.address.port}/"
    private val dirs = ArrayList<Path>()
    private val entry = CatalogEntry("mysql", "Fake MySQL", DriverArtifact("org.example", "fake", "1.0", "fake-1.0.jar", bytes.size.toLong(), java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }),
        "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0", listOf("org.h2.Driver"))

    private class Reg : DriverRegistry {
        val registered = CopyOnWriteArrayList<Path>(); val removed = CopyOnWriteArrayList<Path>()
        override fun register(jar: Path) { registered.add(jar) }
        override fun unregister(jar: Path) { removed.add(jar) }
    }

    @AfterTest fun cleanup() { release.countDown(); server.stop(0); SqlDrivers.clearUserJars(); DriverDownloadsProvider.factory = { error("reset") }; dirs.forEach { it.toFile().deleteRecursively() } }
    private fun home() = tempDir("lh-drv-vm").also { dirs.add(it) }
    private fun downloads(h: Path) = DriverDownloads.forTests(h, OkHttpClient(), base)
    private fun await(what: String, cond: () -> Boolean) { val end = System.nanoTime() + 20_000_000_000L; while (!cond()) { check(System.nanoTime() < end) { "timed out waiting for $what" }; Thread.sleep(10) } }

    @Test
    fun missingConfirmDownloadingAdded() {
        val h = home(); val reg = Reg(); val m = DriverDownloadModel(downloads(h), reg)
        assertEquals(DriverDl.Idle, m.state.value)
        assertTrue(m.open(entry))
        val c = assertIs<DriverDl.Confirming>(m.state.value)
        assertEquals(listOf(base + "org/example/fake/1.0/fake-1.0.jar"), c.urls)
        Thread.sleep(150); assertTrue(requests.isEmpty(), "opening the confirmation must not touch the network")
        m.confirm()
        await("added") { m.state.value is DriverDl.Added }
        val a = m.state.value as DriverDl.Added
        assertEquals(listOf(a.jar), reg.registered); assertTrue(Files.isRegularFile(a.jar)); assertFalse(a.alreadyInstalled)
        assertEquals(1, requests.size)
        // asking again for an installed driver is a no-op download
        m.dismiss(); m.open(entry); m.confirm(); await("already") { (m.state.value as? DriverDl.Added)?.alreadyInstalled == true }
        assertEquals(1, requests.size)
    }

    @Test
    fun cancelWhileConfirmingStartsNothing() {
        val m = DriverDownloadModel(downloads(home()), Reg())
        m.open(entry); m.cancel()
        assertEquals(DriverDl.Idle, m.state.value)
        Thread.sleep(100); assertTrue(requests.isEmpty())
    }

    @Test
    fun cancelWhileDownloadingLeavesNothing() {
        val h = home(); val reg = Reg(); val m = DriverDownloadModel(downloads(h), reg)
        mode = "stall"
        m.open(entry); m.confirm()
        await("progress") { (m.state.value as? DriverDl.Downloading)?.done?.let { it > 0 } == true }
        m.cancel()
        await("idle after cancel") { m.state.value == DriverDl.Idle }
        release.countDown()
        assertTrue(reg.registered.isEmpty())
        val dir = h.resolve("drivers")
        assertEquals(emptyList(), if (Files.exists(dir)) Files.list(dir).use { it.toList() } else emptyList<Path>())
    }

    @Test
    fun errorsAreShownInPlainWordsAndTryAgainWorks() {
        val h = home(); val reg = Reg(); val m = DriverDownloadModel(downloads(h), reg)
        mode = "404"; m.open(entry); m.confirm()
        await("failed") { m.state.value is DriverDl.Failed }
        assertContains((m.state.value as DriverDl.Failed).message, "HTTP 404"); assertContains((m.state.value as DriverDl.Failed).message, "nothing was installed")
        mode = "tampered"; m.confirm()
        await("failed again") { (m.state.value as? DriverDl.Failed)?.message?.contains("checksum mismatch") == true }
        assertTrue(reg.registered.isEmpty())
        mode = "ok"; m.confirm()
        await("added") { m.state.value is DriverDl.Added }
        assertEquals(1, reg.registered.size)
    }

    @Test
    fun theDownloadIsRegisteredInTheSettingsLoadedAndRemovable() {
        val h = home(); val c = newController(h)
        val reg = SettingsDriverRegistry(c); val m = DriverDownloadModel(downloads(h), reg)
        m.open(entry); m.confirm(); await("added") { m.state.value is DriverDl.Added }
        val jar = (m.state.value as DriverDl.Added).jar
        assertEquals(listOf(jar.toString()), c.settings.value.driverJars)
        assertEquals("added (fake-1.0.jar)", SqlDrivers.userJars().first().let { "added (${it.path.fileName})" })
        assertEquals(null, m.remove(entry))
        assertEquals(emptyList(), c.settings.value.driverJars); assertTrue(SqlDrivers.userJars().isEmpty()); assertFalse(Files.exists(jar))
    }

    @Test
    fun sendingASqlRequestWithoutADriverNeverDownloads() {
        DriverDownloadsProvider.factory = { error("the downloader was asked for during a send") }
        val c = newController(home())
        val tab = c.newRequest(null, Request(name = "q", protocol = "sql", sql = SqlSpec(connection = "jdbc:mysql://127.0.0.1:1/x", sql = "select 1")))
        c.send(tab)
        await("response") { tab.response.value is ResponseState.Done || tab.response.value is ResponseState.Failed }
        val text = when (val r = tab.response.value) { is ResponseState.Done -> String(r.view.bodyBytes) + r.view.raw; is ResponseState.Failed -> r.message; else -> "" }
        assertContains(text, "no driver for jdbc:mysql:"); assertContains(text, "or download it from the connection helper.")
        assertTrue(requests.isEmpty())
    }

    @Test
    fun theStatusBarShowsRowsAndTimeForSqlAndTheHttpLineForOthers() {
        val c = newController(home())
        val tab = c.newRequest(null, Request(name = "q", protocol = "sql", sql = SqlSpec(connection = "jdbc:h2:mem:st${System.nanoTime()};DB_CLOSE_DELAY=-1", sql = "create table t(a int); insert into t values (1),(2),(3); select * from t")))
        c.send(tab); await("done") { tab.response.value is ResponseState.Done }
        val ok = StatusLine.of(tab.response.value)
        assertTrue(Regex("OK · 3 rows · .+").matches(ok), ok)
        assertFalse("200" in ok)
        tab.setResponse(ResponseState.Idle)
        tab.update { it.copy(sql = it.sql!!.copy(sql = "select * from nope")) }
        c.send(tab); await("failed statement") { tab.response.value is ResponseState.Done }
        assertEquals("SQL error", StatusLine.of(tab.response.value))
    }
}
