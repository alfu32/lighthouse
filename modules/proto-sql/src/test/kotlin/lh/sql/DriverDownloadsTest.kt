@file:OptIn(InternalDriverTestApi::class)

package lh.sql

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A fake Maven repository on 127.0.0.1: no real network is touched. */
class FakeRepo : AutoCloseable {
    val requests = CopyOnWriteArrayList<String>()
    /** path (without leading slash) -> handler */
    val routes = HashMap<String, (com.sun.net.httpserver.HttpExchange) -> Unit>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { ex ->
            requests += ex.requestURI.path
            val h = routes[ex.requestURI.path.removePrefix("/")]
            try { if (h == null) { ex.sendResponseHeaders(404, -1) } else h(ex) } catch (_: Exception) {}
            ex.close()
        }
        start()
    }
    val base get() = "http://127.0.0.1:${server.address.port}/"
    fun serve(a: DriverArtifact, bytes: ByteArray) { routes[a.repositoryPath] = { ex -> ex.sendResponseHeaders(200, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) } } }
    override fun close() = server.stop(0)
}

fun jarBytes(vararg entries: Pair<String, String>): ByteArray {
    val b = ByteArrayOutputStream()
    JarOutputStream(b).use { j -> for ((n, c) in entries) { j.putNextEntry(JarEntry(n)); j.write(c.toByteArray()); j.closeEntry() } }
    return b.toByteArray()
}

fun sha256Hex(bytes: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

fun fakeEntry(bytes: ByteArray, driverClass: String = "fake.FakeDriver", file: String = "fake-driver-1.0.jar", sha: String = sha256Hex(bytes), size: Long = bytes.size.toLong(), companions: List<DriverArtifact> = emptyList()) =
    CatalogEntry("fakedb", "Fake DB", DriverArtifact("org.example", "fake-driver", "1.0", file, size, sha), "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0", listOf(driverClass), companions)

class DriverDownloadsTest {
    private val dirs = ArrayList<Path>()
    private val repos = ArrayList<FakeRepo>()
    @AfterTest fun cleanup() { SqlDrivers.clearUserJars(); repos.forEach { it.close() }; dirs.forEach { it.toFile().deleteRecursively() } }
    private fun home(): Path = Files.createTempDirectory("lh-drv-home").also { dirs.add(it) }
    private fun repo() = FakeRepo().also { repos.add(it) }
    private fun downloads(home: Path, r: FakeRepo) = DriverDownloads.forTests(home, OkHttpClient(), r.base)
    private val good = jarBytes("fake/FakeDriver.class" to "not really a class", "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n")
    private fun leftovers(home: Path): List<String> = Files.list(home.resolve("drivers")).use { s -> s.map { it.fileName.toString() }.toList() }

    @Test fun `install downloads verifies and moves the jar into the drivers folder`() {
        val h = home(); val r = repo(); val e = fakeEntry(good)
        r.serve(e.main!!, good)
        val progress = CopyOnWriteArrayList<DriverProgress>()
        val res = downloads(h, r).install(e) { progress += it }
        assertTrue(res is InstallResult.Installed, res.toString())
        assertEquals(h.resolve("drivers").resolve("fake-driver-1.0.jar"), res.main)
        assertEquals(sha256Hex(good), sha256Hex(Files.readAllBytes(res.main)))
        assertEquals(listOf("fake-driver-1.0.jar"), leftovers(h), "no temp files stay behind")
        assertTrue(progress.isNotEmpty() && progress.last().done == good.size.toLong(), progress.toString())
        assertEquals(listOf("/org/example/fake-driver/1.0/fake-driver-1.0.jar"), r.requests.toList())
    }

    @Test fun `a hash mismatch deletes the download and installs nothing`() {
        val h = home(); val r = repo(); val tampered = good.copyOf().also { it[it.size - 3] = (it[it.size - 3] + 1).toByte() }
        val e = fakeEntry(good); r.serve(e.main!!, tampered)
        val ex = assertFailsWith<DriverDownloadException> { downloads(h, r).install(e) }
        assertEquals(DriverFailure.CHECKSUM, ex.failure)
        assertContains(ex.message!!, "checksum mismatch: expected ${e.main!!.sha256}, got ${sha256Hex(tampered)}"); assertContains(ex.message!!, "nothing was installed")
        assertEquals(emptyList(), leftovers(h))
    }

    @Test fun `a download larger than expected is aborted`() {
        val h = home(); val r = repo(); val e = fakeEntry(good)
        r.routes[e.main!!.repositoryPath] = { ex -> ex.sendResponseHeaders(200, 0); ex.responseBody.use { o -> repeat(100) { o.write(ByteArray(1024)) } } }   // chunked: no Content-Length
        val ex = assertFailsWith<DriverDownloadException> { downloads(h, r).install(e) }
        assertEquals(DriverFailure.SIZE, ex.failure); assertContains(ex.message!!, "larger than")
        assertEquals(emptyList(), leftovers(h))
    }

    @Test fun `a truncated download installs nothing`() {
        val h = home(); val r = repo(); val e = fakeEntry(good)
        r.routes[e.main!!.repositoryPath] = { ex -> ex.sendResponseHeaders(200, 0); ex.responseBody.use { it.write(good, 0, good.size / 2) } }   // chunked and short
        val ex = assertFailsWith<DriverDownloadException> { downloads(h, r).install(e) }
        assertEquals(DriverFailure.SIZE, ex.failure, ex.message); assertContains(ex.message!!, "ended early")
        assertEquals(emptyList(), leftovers(h))
        // A connection that dies in the middle of a fixed-length body.
        r.routes[e.main!!.repositoryPath] = { ex -> ex.sendResponseHeaders(200, good.size.toLong()); ex.responseBody.write(good, 0, 10); ex.responseBody.flush(); ex.close() }
        assertFailsWith<DriverDownloadException> { downloads(h, r).install(e) }
        assertEquals(emptyList(), leftovers(h))
    }

    @Test fun `a content length that differs from the catalog is refused before reading`() {
        val h = home(); val r = repo(); val e = fakeEntry(good, size = good.size.toLong() + 5)
        r.serve(e.main!!.copy(sizeBytes = good.size.toLong()), good)
        val ex = assertFailsWith<DriverDownloadException> { downloads(h, r).install(e) }
        assertEquals(DriverFailure.SIZE, ex.failure)
        assertEquals(emptyList(), leftovers(h))
    }

    @Test fun `a redirect to http is refused`() {
        val h = home(); val r = repo(); val e = fakeEntry(good)
        r.serve(e.main!!.copy(fileName = "elsewhere.jar", group = "org.other"), good)
        r.routes[e.main!!.repositoryPath] = { ex -> ex.responseHeaders.add("Location", r.base + "org/other/fake-driver/1.0/elsewhere.jar"); ex.sendResponseHeaders(302, -1) }
        val ex = assertFailsWith<DriverDownloadException> { downloads(h, r).install(e) }
        assertEquals(DriverFailure.REFUSED, ex.failure); assertContains(ex.message!!, "not HTTPS")
        assertEquals(listOf("/" + e.main!!.repositoryPath), r.requests.toList(), "the redirect target was never requested")
        assertEquals(emptyList(), leftovers(h))
    }

    @Test fun `only https is accepted as the repository except a loopback address in tests`() {
        val h = home()
        assertFailsWith<IllegalArgumentException> { DriverDownloads.forTests(h, OkHttpClient(), "http://repo.example.com/maven2/") }
        assertFailsWith<IllegalArgumentException> { DriverDownloads.forTests(h, OkHttpClient(), "http://localhost:8080/") }
        DriverDownloads.forTests(h, OkHttpClient(), "http://127.0.0.1:8080/")
        DriverDownloads.forTests(h, OkHttpClient(), "https://mirror.example.com/maven2/")
        assertEquals("https://repo1.maven.org/maven2/", DriverCatalog.BASE_URL)
    }

    @Test fun `cancelling leaves no file`() {
        val h = home(); val r = repo(); val big = ByteArray(600_000) { (it % 251).toByte() }; val e = fakeEntry(big)
        r.serve(e.main!!, big)
        val ctl = DownloadControl()
        val ex = assertFailsWith<DriverDownloadException> { downloads(h, r).install(e, ctl) { ctl.cancel() } }
        assertEquals(DriverFailure.CANCELLED, ex.failure)
        assertEquals(emptyList(), leftovers(h))
    }

    @Test fun `installing again is a no-op and a corrupt file is replaced`() {
        val h = home(); val r = repo(); val e = fakeEntry(good); r.serve(e.main!!, good)
        val d = downloads(h, r)
        assertTrue(d.install(e) is InstallResult.Installed)
        assertTrue(d.isInstalled(e))
        assertTrue(d.install(e) is InstallResult.AlreadyInstalled)
        assertEquals(1, r.requests.size, "the second install made no request")
        Files.write(d.mainFile(e)!!, ByteArray(good.size))   // same size, wrong content
        assertTrue(d.install(e) is InstallResult.Installed)
        assertEquals(2, r.requests.size)
        assertEquals(e.main!!.sha256, DriverCatalog.sha256Of(d.mainFile(e)!!))
    }

    @Test fun `uninstall removes the files and a loaded driver is closed first`() {
        val h2 = Path.of(Class.forName("org.h2.Driver").protectionDomain.codeSource.location.toURI())
        val bytes = Files.readAllBytes(h2)
        val h = home(); val r = repo(); val e = fakeEntry(bytes, driverClass = "org.h2.Driver", file = "h2-copy.jar"); r.serve(e.main!!, bytes)
        val d = downloads(h, r)
        d.install(e)
        val jar = d.load(e)
        assertEquals(listOf("org.h2.Driver"), jar.classNames)
        assertEquals("added (h2-copy.jar)", SqlDrivers.userJars().first().let { "added (${it.path.fileName})" })
        assertEquals(listOf(d.mainFile(e)), d.uninstall(e))
        assertFalse(Files.exists(d.mainFile(e)!!)); assertTrue(SqlDrivers.userJars().isEmpty())
        assertEquals(emptyList(), d.uninstall(e), "removing twice is harmless")
    }

    @Test fun `a jar without the expected driver class is refused`() {
        val h = home(); val r = repo(); val wrong = jarBytes("other/Thing.class" to "x"); val e = fakeEntry(wrong)
        r.serve(e.main!!, wrong)
        val ex = assertFailsWith<DriverDownloadException> { downloads(h, r).install(e) }
        assertEquals(DriverFailure.INVALID_JAR, ex.failure); assertContains(ex.message!!, "fake.FakeDriver")
        assertEquals(emptyList(), leftovers(h))
        val notJar = "<html>not a jar</html>".toByteArray(); val e2 = fakeEntry(notJar)
        r.serve(e2.main!!, notJar)
        assertEquals(DriverFailure.INVALID_JAR, assertFailsWith<DriverDownloadException> { downloads(h, r).install(e2) }.failure)
        assertEquals(emptyList(), leftovers(h))
    }

    @Test fun `companion jars are installed with the driver and nothing is installed when one fails`() {
        val h = home(); val r = repo()
        val comp = jarBytes("shared/Util.class" to "x")
        val compArt = DriverArtifact("org.example", "fake-shared", "1.0", "fake-shared-1.0.jar", comp.size.toLong(), sha256Hex(comp))
        val e = fakeEntry(good, companions = listOf(compArt)); r.serve(e.main!!, good)
        val bad = comp.copyOf().also { it[it.size - 4] = (it[it.size - 4] + 1).toByte() }
        r.serve(compArt, bad)
        assertEquals(DriverFailure.CHECKSUM, assertFailsWith<DriverDownloadException> { downloads(h, r).install(e) }.failure)
        assertEquals(emptyList(), leftovers(h), "the main jar is not installed when its companion fails")
        r.serve(compArt, comp)
        val res = downloads(h, r).install(e)
        assertEquals(listOf("fake-driver-1.0.jar", "fake-shared-1.0.jar"), (res as InstallResult.Installed).files.map { it.fileName.toString() })
        assertEquals(setOf("fake-driver-1.0.jar", "fake-shared-1.0.jar"), leftovers(h).toSet())
    }

    @Test fun `a manual-only entry cannot be downloaded`() {
        val e = DriverCatalog.forDialect("bigquery")!!
        assertFalse(e.downloadable); assertNull(e.main)
        val ex = assertFailsWith<DriverDownloadException> { DriverDownloads(home()).install(e) }
        assertEquals(DriverFailure.REFUSED, ex.failure); assertContains(ex.message!!, e.manualUrl!!)
    }

    @Test fun `scan of the drivers folder ignores files whose hash does not match`() {
        val h = home(); val dir = DriverCatalog.driversDir(h); Files.createDirectories(dir)
        val e = fakeEntry(good)
        Files.write(dir.resolve("fake-driver-1.0.jar"), ByteArray(good.size))   // right name and size, wrong content
        Files.write(dir.resolve("stray.jar"), good)
        assertEquals(emptyList(), DriverCatalog.scanInstalled(dir, listOf(e)))
        Files.write(dir.resolve("fake-driver-1.0.jar"), good)
        assertEquals(listOf(dir.resolve("fake-driver-1.0.jar")), DriverCatalog.scanInstalled(dir, listOf(e)))
        val real = DriverCatalog.entries.first { it.downloadable }.main!!.fileName
        Files.write(dir.resolve(real), good)
        assertEquals(listOf(dir.resolve("fake-driver-1.0.jar")), DriverCatalog.scanInstalled(dir, DriverCatalog.entries + e), "a file with a catalog name but other content is not loaded")
    }

    @Test fun `no download is made by sending a request without a driver`() {
        val r = repo()
        val res = SqlExecutor.run(SqlRun(lh.model.SqlSpec(sql = "select 1"), "jdbc:mysql://127.0.0.1:1/x", "", ""), SqlControl())
        assertEquals("driver", res.error!!.category)
        assertTrue(res.error!!.message.endsWith("or download it from the connection helper."), res.error!!.message)
        assertContains(res.error!!.message, "lh sql driver install mysql")
        assertTrue(r.requests.isEmpty())
        // The connection test and the schema read never download either.
        val t = SqlConnectionTest.test("jdbc:mysql://127.0.0.1:1/x", "", "")
        assertFalse(t.ok); assertContains(t.error.orEmpty(), "no driver"); assertTrue(r.requests.isEmpty())
    }

    @Test fun `the downloader takes catalog entries only so request data cannot choose the address`() {
        val strings = DriverDownloads::class.java.declaredMethods.filter { java.lang.reflect.Modifier.isPublic(it.modifiers) }
            .flatMap { m -> m.parameterTypes.filter { it == String::class.java }.map { m.name } }
        assertEquals(emptyList(), strings, "a public method takes a String")
        assertEquals(emptyList(), DriverDownloads::class.java.constructors.filterNot { it.isSynthetic }.flatMap { c -> c.parameterTypes.filter { it == String::class.java } })
        assertEquals(listOf(DriverArtifact::class.java), DriverCatalog::class.java.declaredMethods.single { it.name == "urlOf" && it.parameterCount == 2 }.parameterTypes.take(1))
        val e = DriverCatalog.forDialect("mysql")!!
        assertEquals("https://repo1.maven.org/maven2/com/mysql/mysql-connector-j/26.10.0/mysql-connector-j-26.10.0.jar", DriverCatalog.urlOf(e.main!!))
        assertEquals(e.main!!.repositoryPath, DriverCatalog.urlOf(e.main!!).removePrefix(DriverCatalog.BASE_URL))
    }

    @Test fun `catalog integrity`() {
        val ids = DriverCatalog.builtIn.map { it.dialect }
        assertEquals(ids.size, ids.toSet().size, "one entry per dialect")
        for (e in DriverCatalog.builtIn) {
            val d = SqlDialects.byId(e.dialect) ?: error("no dialect ${e.dialect}")
            assertFalse(d.bundled, "${e.dialect} is bundled")
            assertTrue(e.licenceName.isNotBlank() && e.licenceUrl.startsWith("http"), "${e.dialect} licence")
            assertTrue(e.driverClasses.isNotEmpty())
            if (!e.downloadable) { assertTrue(e.manualUrl!!.startsWith("https://"), "${e.dialect} manual url"); continue }
            assertNull(e.manualUrl)
            for (a in e.files) {
                val u = DriverCatalog.urlOf(a)
                assertTrue(u.startsWith("https://repo1.maven.org/maven2/"), u)
                assertEquals(e.main!!.version == a.version || a in e.companions, true)
                assertTrue(Regex("[0-9a-f]{64}").matches(a.sha256), "${a.fileName} hash")
                assertTrue(a.sizeBytes > 0, "${a.fileName} size")
                assertTrue(a.fileName.endsWith(".jar") && '/' !in a.fileName && '\\' !in a.fileName && ".." !in a.fileName, a.fileName)
                assertTrue(Regex("[0-9][0-9A-Za-z._-]*").matches(a.version) && !Regex("(?i)alpha|beta|rc|snapshot|preview|milestone|-m\\d").containsMatchIn(a.version), "${a.fileName} version ${a.version} must be a stable release")
                assertEquals(a.group.replace('.', '/') + "/${a.artifact}/${a.version}/${a.fileName}", a.repositoryPath)
            }
        }
        assertEquals(setOf("postgresql", "cockroachdb", "sqlite", "h2", "sqlserver", "other"), SqlDialects.all.filter { it.bundled || it.driverClass.isEmpty() }.map { it.id }.toSet())
        val notInCatalog = SqlDialects.all.filter { !it.bundled && it.driverClass.isNotEmpty() && it.id !in ids }
        assertEquals(emptyList(), notInCatalog.map { it.id }, "every non-bundled dialect has a catalog entry")
    }

    @Test fun `dialect aliases resolve to the canonical dialect`() {
        for ((alias, id) in mapOf("postgres" to "postgresql", "PG" to "postgresql", "mssql" to "sqlserver", "ms-sql" to "sqlserver", "sqlserver" to "sqlserver", "maria" to "mariadb", "sqlite3" to "sqlite", "ora" to "oracle", " mysql " to "mysql"))
            assertEquals(id, SqlDialects.byId(alias)?.id, alias)
        assertNull(SqlDialects.byId("nonsense"))
        for (a in SqlDialects.aliases.values) assertTrue(SqlDialects.all.any { it.id == a }, a)
        assertEquals("jdbc:postgresql://h:5432/d", SqlDialects.build(JdbcParts("postgres", "host", "h", "5432", "d")))
    }
}
