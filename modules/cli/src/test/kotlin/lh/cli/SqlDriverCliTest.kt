@file:OptIn(InternalDriverTestApi::class)

package lh.cli

import com.sun.net.httpserver.HttpServer
import lh.sql.CatalogEntry
import lh.sql.DriverArtifact
import lh.sql.DriverCatalog
import lh.sql.DriverDownloads
import lh.sql.InternalDriverTestApi
import okhttp3.OkHttpClient
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `lh sql driver ...` against a fake repository on 127.0.0.1 (no network) and a private config folder. */
class SqlDriverCliTest {
    @TempDir lateinit var tmp: Path
    private val requests = CopyOnWriteArrayList<String>()
    private lateinit var server: HttpServer
    private lateinit var jarBytes: ByteArray
    private lateinit var entry: CatalogEntry
    private var oldHome: String? = null
    private val oldCatalog = SqlService.catalogOverride
    private val oldDownloads = SqlService.downloads

    private fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @BeforeTest fun setUp() {
        oldHome = System.getProperty("lh.home"); System.setProperty("lh.home", tmp.resolve("home").toString())
        // The H2 jar stands in for "the MySQL driver": a real, loadable driver served by the fake repository.
        jarBytes = Files.readAllBytes(Path.of(Class.forName("org.h2.Driver").protectionDomain.codeSource.location.toURI()))
        val art = DriverArtifact("org.example", "fake-mysql", "1.0", "fake-mysql-1.0.jar", jarBytes.size.toLong(), sha(jarBytes))
        entry = CatalogEntry("mysql", "Fake MySQL", art, "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0", listOf("org.h2.Driver"))
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex -> requests += ex.requestURI.path; ex.sendResponseHeaders(200, jarBytes.size.toLong()); ex.responseBody.use { it.write(jarBytes) }; ex.close() }
            start()
        }
        val base = "http://127.0.0.1:${server.address.port}/"
        SqlService.catalogOverride = listOf(entry)
        SqlService.downloads = { dir, _ -> if (dir != null) DriverDownloads.inDirectoryForTests(dir, OkHttpClient(), base) else DriverDownloads.forTests(DriverCatalog.defaultHome(emptyMap()), OkHttpClient(), base) }
    }

    @AfterTest fun tearDown() {
        server.stop(0); SqlService.catalogOverride = oldCatalog; SqlService.downloads = oldDownloads
        if (oldHome == null) System.clearProperty("lh.home") else System.setProperty("lh.home", oldHome!!)
        lh.sql.SqlDrivers.clearUserJars()
    }

    private val drivers get() = tmp.resolve("home/drivers")

    @Test fun `install without --yes on a non-terminal is refused and downloads nothing`() {
        val r = captureCli("sql", "driver", "install", "mysql")
        assertEquals(3, r.code, r.all)
        assertContains(r.err, "refusing to download without confirmation"); assertContains(r.err, "--yes")
        assertContains(r.out, "Fake MySQL 1.0"); assertContains(r.out, sha(jarBytes)); assertContains(r.out, "Apache-2.0")
        assertContains(r.out, "runs inside Lighthouse with your privileges")
        assertTrue(requests.isEmpty()); assertFalse(Files.exists(drivers))
    }

    @Test fun `install list and remove with --yes`() {
        assertContains(captureCli("sql", "driver", "list").out.lines().first { it.startsWith("mysql") }, "not installed")
        val r = captureCli("sql", "driver", "install", "mysql", "--yes")
        assertEquals(0, r.code, r.all)
        assertContains(r.out, "installed: "); assertContains(r.out, "driver loaded: org.h2.Driver")
        assertTrue(Files.isRegularFile(drivers.resolve("fake-mysql-1.0.jar")))
        assertEquals(1, requests.size)
        assertContains(captureCli("sql", "driver", "list").out.lines().first { it.startsWith("mysql") }, "installed")
        assertContains(captureCli("sql", "driver", "list").out, "bundled")
        val again = captureCli("sql", "driver", "install", "mysql", "--yes")
        assertContains(again.out, "already installed"); assertEquals(1, requests.size, "no second download")
        val rm = captureCli("sql", "driver", "remove", "mysql")
        assertEquals(0, rm.code, rm.all); assertContains(rm.out, "removed: ")
        assertFalse(Files.exists(drivers.resolve("fake-mysql-1.0.jar")))
        assertContains(captureCli("sql", "driver", "remove", "mysql").out, "is not installed")
    }

    @Test fun `install accepts aliases and --dir and refuses unknown or bundled databases`() {
        val dir = tmp.resolve("elsewhere")
        val r = captureCli("sql", "driver", "install", "MySQL", "--yes", "--dir", dir.toString())
        assertEquals(0, r.code, r.all); assertTrue(Files.isRegularFile(dir.resolve("fake-mysql-1.0.jar"))); assertContains(r.out, "--driver")
        assertFalse(Files.exists(drivers))
        assertEquals(3, captureCli("sql", "driver", "install", "nonsense", "--yes").code)
        val bundled = captureCli("sql", "driver", "install", "postgres", "--yes")
        assertEquals(3, bundled.code); assertContains(bundled.err, "bundled")
    }

    @Test fun `a checksum mismatch fails the command and installs nothing`() {
        SqlService.catalogOverride = listOf(entry.copy(main = entry.main!!.copy(sha256 = "0".repeat(64))))
        val r = captureCli("sql", "driver", "install", "mysql", "--yes")
        assertEquals(3, r.code, r.all); assertContains(r.err, "checksum mismatch"); assertContains(r.err, "nothing was installed")
        assertEquals(emptyList(), if (Files.exists(drivers)) Files.list(drivers).use { it.toList() } else emptyList<Path>())
    }

    @Test fun `installed catalog drivers are picked up automatically and a stray jar in the folder is not`() {
        Files.createDirectories(drivers)
        Files.write(drivers.resolve("stray.jar"), jarBytes)                   // a valid driver, but not a catalog file
        Files.write(drivers.resolve("fake-mysql-1.0.jar"), ByteArray(jarBytes.size))   // catalog name and size, other content
        val db = tmp.resolve("t.db").toString().replace('\\', '/')
        var r = captureCli("sql", "test", "jdbc:h2:mem:auto1")
        assertEquals(0, r.code, r.all); assertContains(r.out, "(bundled)")
        Files.write(drivers.resolve("fake-mysql-1.0.jar"), jarBytes)
        r = captureCli("sql", "test", "jdbc:h2:mem:auto2")
        assertEquals(0, r.code, r.all); assertContains(r.out, "added: fake-mysql-1.0.jar")
        assertEquals(listOf(drivers.resolve("fake-mysql-1.0.jar")), SqlService.installedDrivers(emptyMap()))
        assertFalse(db.isEmpty())
    }

    @Test fun `sql url accepts dialect aliases`() {
        assertEquals("jdbc:postgresql://h:5432/d\n", captureCli("sql", "url", "postgres", "--host", "h", "--db", "d").out.replace("\r\n", "\n"))
        assertEquals("jdbc:sqlserver://h:1433;databaseName=d\n", captureCli("sql", "url", "mssql", "--host", "h", "--db", "d").out.replace("\r\n", "\n"))
        assertEquals(0, captureCli("sql", "url", "ora", "--host", "h", "--db", "svc").code)
    }

    @Test fun `sql test names the command line flag when a code feature is refused`() {
        val r = captureCli("sql", "test", "jdbc:h2:mem:x;INIT=create table t(a int)")
        assertEquals(1, r.code, r.all)
        assertContains(r.err, "--allow-sql-code"); assertFalse("allowCodeExecution" in r.err, r.err)
        captureCli("sql", "test", "jdbc:h2:mem:x2;INIT=create table t(a int)", "--allow-sql-code").let { assertEquals(0, it.code, it.all) }
    }
}
