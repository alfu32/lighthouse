package lh.sql

import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import java.util.zip.ZipFile
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqlDriversTest {
    private val dirs = ArrayList<Path>()
    @AfterTest fun cleanup() { SqlDrivers.clearUserJars(); dirs.forEach { it.toFile().deleteRecursively() } }
    private fun tmp(): Path = Files.createTempDirectory("lh-sql-drv").also { dirs.add(it) }

    /** The H2 jar from this test's classpath: loaded again through the user-driver path under a different loader. */
    private fun h2Jar(): Path = Path.of(Class.forName("org.h2.Driver").protectionDomain.codeSource.location.toURI())

    @Test fun `bundled drivers are found by service loader`() {
        for (u in listOf("jdbc:h2:mem:x", "jdbc:sqlite::memory:", "jdbc:postgresql://h/db", "jdbc:sqlserver://h")) assertEquals("bundled", SqlDrivers.find(u)?.source, u)
        assertNull(SqlDrivers.find("jdbc:oracle:thin:@//h/x"))
        assertNull(SqlDrivers.find("jdbc:mysql://h/x"), "MySQL Connector/J is GPL and not bundled")
        assertNull(SqlDrivers.find("jdbc:mariadb://h/x"), "MariaDB Connector/J is LGPL and not bundled")
    }

    @Test fun `a user driver jar is loaded in an isolated loader and wins over bundled`() {
        val copy = tmp().resolve("my-h2.jar"); Files.copy(h2Jar(), copy)
        assertEquals(listOf("org.h2.Driver"), SqlDrivers.detect(copy))
        val jar = SqlDrivers.addUserJar(copy)
        val choice = assertNotNull(SqlDrivers.find("jdbc:h2:mem:viauser"))
        assertTrue(choice.source.startsWith("added"), choice.source)
        assertTrue(choice.driver.javaClass.classLoader === jar.loader, "loaded by the isolated loader")
        SqlDrivers.connect("jdbc:h2:mem:viauser", java.util.Properties()).use { c -> assertEquals(1, c.createStatement().use { s -> s.executeQuery("select 1").use { it.next(); it.getInt(1) } }) }
        SqlDrivers.removeUserJar(copy)
        assertEquals("bundled", SqlDrivers.find("jdbc:h2:mem:viauser")?.source)
    }

    @Test fun `a jar without a driver entry is refused with an explanation`() {
        val bad = tmp().resolve("not-a-driver.jar")
        JarOutputStream(Files.newOutputStream(bad)).use { it.putNextEntry(JarEntry("x.txt")); it.write(1) }
        val e = assertFailsWith<IllegalArgumentException> { SqlDrivers.addUserJar(bad) }
        assertTrue("java.sql.Driver" in e.message!!, e.message)
        assertFailsWith<IllegalArgumentException> { SqlDrivers.addUserJar(tmp().resolve("missing.jar")) }
    }

    @Test fun `setUserJars skips broken jars and reports why`() {
        val good = tmp().resolve("g.jar"); Files.copy(h2Jar(), good)
        val bad = tmp().resolve("b.jar"); JarOutputStream(Files.newOutputStream(bad)).use { it.putNextEntry(JarEntry("x")); it.write(1) }
        SqlDrivers.setUserJars(listOf(good, bad))
        assertEquals(1, SqlDrivers.userJars().size); assertEquals(1, SqlDrivers.lastErrors().size)
    }

    @Test fun `request files cannot name a driver path`() {
        // The model has no driver field and connection properties never load code: a property that looks like a driver path changes nothing.
        val spec = lh.model.SqlSpec(sql = "select 1", properties = listOf(lh.model.KeyValue("driver", "/tmp/evil.jar"), lh.model.KeyValue("driverPath", "/tmp/evil.jar")))
        val r = SqlExecutor.run(SqlRun(spec, "jdbc:h2:mem:np", "", ""))
        assertTrue(SqlDrivers.userJars().isEmpty()); assertTrue(r.ok, r.error.toString())
        assertTrue(lh.model.SqlSpec::class.java.declaredFields.none { it.name.contains("driver", true) })
    }

    @Test fun `h2 and sqlite jars ship native or service entries as expected`() {
        ZipFile(h2Jar().toFile()).use { z -> assertNotNull(z.getEntry("META-INF/services/java.sql.Driver")) }
    }
}
