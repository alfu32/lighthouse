@file:OptIn(InternalDriverTestApi::class)

package lh.app.proto.sql

import com.sun.net.httpserver.HttpServer
import lh.app.RobotInput
import lh.app.newController
import lh.app.tempDir
import lh.app.vm.DriverDownloadsProvider
import lh.sql.CatalogEntry
import lh.sql.DriverArtifact
import lh.sql.DriverCatalog
import lh.sql.DriverDownloads
import lh.sql.InternalDriverTestApi
import lh.sql.SqlDrivers
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.Component
import java.awt.Container
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.swing.AbstractButton
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JList
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Opt-in Swing test (`xvfb-run ./gradlew :app-desktop:guiTest`), real pointer input: MySQL selected in the connection helper -> "Download driver…" -> the confirmation
 * shows what is fetched -> Download -> the status reads "added (downloaded)" -> Test connection works without a restart -> Preferences lists the driver and Remove deletes it.
 * The repository is a server on 127.0.0.1 serving a small generated driver JAR; the catalog entry is swapped for one that matches it (nothing leaves the machine).
 */
class DriverDownloadGuiTest {
    private fun gui() = assumeTrue(System.getProperty("lh.gui.test") == "true" && !GraphicsEnvironment.isHeadless(), "needs a display and -Dlh.gui.test=true")
    private fun edt(block: () -> Unit) { if (SwingUtilities.isEventDispatchThread()) block() else SwingUtilities.invokeAndWait(block) }
    private fun <T> edtGet(block: () -> T): T { var r: Any? = null; edt { r = block() }; @Suppress("UNCHECKED_CAST") return r as T }
    private fun all(c: Component): Sequence<Component> = sequenceOf(c) + ((c as? Container)?.components?.asSequence()?.flatMap { all(it) } ?: emptySequence())
    private fun allWindows(): Sequence<Component> = java.awt.Window.getWindows().asSequence().filter { it.isShowing }.flatMap { all(it) }
    private inline fun <reified T : Component> named(name: String): T = edtGet { allWindows().filterIsInstance<T>().first { it.name == name } }
    private fun center(c: Component): Point = edtGet { val o = c.locationOnScreen; Point(o.x + c.width / 2, o.y + c.height / 2) }
    private fun await(what: String, timeoutMs: Long = 20_000, cond: () -> Boolean) {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) { var ok = false; SwingUtilities.invokeAndWait { ok = runCatching(cond).getOrDefault(false) }; if (ok) return; Thread.sleep(25) }
        error("timed out waiting for: $what")
    }

    /** A real (tiny) JDBC driver for `jdbc:mysql:` URLs, compiled here and packed into a JAR: the stand-in for Connector/J. */
    private fun fakeDriverJar(): ByteArray {
        val src = Files.createTempDirectory("lh-fakedrv-src"); val out = Files.createTempDirectory("lh-fakedrv-out")
        try {
            val f = src.resolve("fake/FakeMysqlDriver.java"); Files.createDirectories(f.parent)
            Files.writeString(f, """
                package fake;
                import java.lang.reflect.Proxy;
                import java.sql.*;
                import java.util.Properties;
                public class FakeMysqlDriver implements Driver {
                    public boolean acceptsURL(String u) { return u != null && u.startsWith("jdbc:mysql:"); }
                    public Connection connect(String u, Properties p) {
                        if (!acceptsURL(u)) return null;
                        ClassLoader l = getClass().getClassLoader();
                        DatabaseMetaData md = (DatabaseMetaData) Proxy.newProxyInstance(l, new Class<?>[]{DatabaseMetaData.class}, (pr, m, a) -> switch (m.getName()) {
                            case "getDatabaseProductName" -> "FakeSQL"; case "getDatabaseProductVersion" -> "9.9"; case "getDriverName" -> "Fake MySQL driver"; case "getDriverVersion" -> "1.0"; default -> null; });
                        return (Connection) Proxy.newProxyInstance(l, new Class<?>[]{Connection.class}, (pr, m, a) -> switch (m.getName()) { case "getMetaData" -> md; default -> null; });
                    }
                    public DriverPropertyInfo[] getPropertyInfo(String u, Properties p) { return new DriverPropertyInfo[0]; }
                    public int getMajorVersion() { return 1; } public int getMinorVersion() { return 0; } public boolean jdbcCompliant() { return false; }
                    public java.util.logging.Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
                }
            """.trimIndent())
            val compiler = javax.tools.ToolProvider.getSystemJavaCompiler() ?: error("no system Java compiler")
            val rc = compiler.run(null, null, null, "-d", out.toString(), f.toString()); check(rc == 0) { "compile failed" }
            val b = java.io.ByteArrayOutputStream()
            JarOutputStream(b).use { j ->
                j.putNextEntry(JarEntry("fake/FakeMysqlDriver.class")); j.write(Files.readAllBytes(out.resolve("fake/FakeMysqlDriver.class"))); j.closeEntry()
                j.putNextEntry(JarEntry("META-INF/services/java.sql.Driver")); j.write("fake.FakeMysqlDriver\n".toByteArray()); j.closeEntry()
            }
            return b.toByteArray()
        } finally { src.toFile().deleteRecursively(); out.toFile().deleteRecursively() }
    }

    @Test
    fun downloadFromTheHelperThenTestThenRemoveInPreferences() {
        gui()
        val jar = fakeDriverJar()
        val requests = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex -> requests.add(ex.requestURI.path); ex.sendResponseHeaders(200, jar.size.toLong()); ex.responseBody.use { it.write(jar) }; ex.close() }
            start()
        }
        val home = tempDir(); val oldHome = System.getProperty("lh.home"); System.setProperty("lh.home", home.toString())
        val art = DriverArtifact("org.example", "fake-mysql", "9.9.9", "fake-mysql-9.9.9.jar", jar.size.toLong(), java.security.MessageDigest.getInstance("SHA-256").digest(jar).joinToString("") { "%02x".format(it) })
        val entry = CatalogEntry("mysql", "Fake MySQL Connector", art, "Apache-2.0", "https://www.apache.org/licenses/LICENSE-2.0", listOf("fake.FakeMysqlDriver"))
        DriverCatalog.replaceForTests(listOf(entry))
        val base = "http://127.0.0.1:${server.address.port}/"
        DriverDownloadsProvider.factory = { DriverDownloads.forTests(home, OkHttpClient(), base) }
        val c = newController(home)
        val input = RobotInput()
        var dlg: JdbcUrlDialog? = null; var prefs: JFrame? = null
        try {
            SqlDrivers.clearUserJars()
            edt { dlg = JdbcUrlDialog(null, c, null).also { it.isVisible = true } }
            val d = dlg!!
            edt { d.dbBox.selectedItem = "MySQL" }
            await("download button is offered for the missing driver") { d.downloadDriver.isVisible && d.driverStatus.text.endsWith("missing") }
            assertTrue(requests.isEmpty())

            input.click(center(d.downloadDriver))
            await("confirmation dialog") { allWindows().any { it.name == "driver-download-dialog" } }
            val title = named<JLabel>("driver-title").text
            assertEquals("Fake MySQL Connector 9.9.9", title)
            assertContains(named<JLabel>("driver-size").text, "${jar.size} bytes")
            assertEquals("Apache-2.0  ", named<JLabel>("driver-licence").text)
            assertContains(named<AbstractButton>("driver-licence-link").text, "https://www.apache.org/licenses/LICENSE-2.0")
            assertEquals(base + "org/example/fake-mysql/9.9.9/fake-mysql-9.9.9.jar", named<JTextArea>("driver-source-url").text)
            assertEquals(art.sha256, named<JTextArea>("driver-sha256").text)
            assertContains(named<JLabel>("driver-warning").text, "The driver is code from its publisher and runs inside Lighthouse with your privileges.")
            Thread.sleep(200); assertTrue(requests.isEmpty(), "nothing is fetched before Download is clicked: $requests")

            input.click(center(named<AbstractButton>("driver-confirm-download")))
            await("status flips to added (downloaded)") { d.driverStatus.text.endsWith("added (downloaded)") }
            await("dialog closed") { allWindows().none { it.name == "driver-download-dialog" } }
            assertEquals(listOf("/org/example/fake-mysql/9.9.9/fake-mysql-9.9.9.jar"), requests.toList())
            assertFalse(d.downloadDriver.isVisible)
            assertTrue(Files.isRegularFile(home.resolve("drivers/fake-mysql-9.9.9.jar")))
            assertEquals(listOf(home.resolve("drivers/fake-mysql-9.9.9.jar").toString()), c.settings.value.driverJars)

            // Test connection works without a restart.
            edt { d.urlField.text = "jdbc:mysql://db.example.com:3306/shop" }
            input.click(center(d.testButton))
            await("connected through the downloaded driver") { d.testResult.text.startsWith("Connected: FakeSQL 9.9") }
            assertContains(d.testResult.text, "Fake MySQL driver 1.0")
            edt { d.dispose() }

            // Preferences > Database drivers.
            lateinit var panel: DriversPrefsPanel
            edt { panel = DriversPrefsPanel(c); prefs = JFrame("prefs").apply { contentPane.add(panel); setSize(900, 400); isVisible = true } }
            await("the list shows the downloaded driver") { panel.list.model.size == 1 && (panel.list.model.getElementAt(0) as String).contains("(downloaded)") }
            input.click(center(named<AbstractButton>("pref-driver-download")))
            await("catalog menu") { allWindows().any { it.name == "pref-driver-dl-mysql" } }
            val item = named<AbstractButton>("pref-driver-dl-mysql")
            assertFalse(item.isEnabled, "an installed driver cannot be downloaded again"); assertContains(item.text, "installed")
            input.key(java.awt.event.KeyEvent.VK_ESCAPE)
            await("menu closed") { allWindows().none { it.name == "pref-driver-dl-mysql" } }
            edt { panel.list.selectedIndex = 0 }
            input.click(center(named<AbstractButton>("pref-driver-remove")))
            await("list empty") { panel.list.model.size == 0 }
            assertFalse(Files.exists(home.resolve("drivers/fake-mysql-9.9.9.jar")), "the downloaded file is deleted")
            assertEquals(emptyList(), c.settings.value.driverJars)
            assertEquals("missing", SqlDrivers.statusFor(lh.sql.SqlDialects.byId("mysql")!!))
            assertEquals(1, requests.size)
        } finally {
            edt { dlg?.dispose(); prefs?.dispose() }
            DriverCatalog.replaceForTests(null); DriverDownloadsProvider.factory = { error("reset") }
            SqlDrivers.clearUserJars(); server.stop(0)
            if (oldHome == null) System.clearProperty("lh.home") else System.setProperty("lh.home", oldHome)
        }
    }
}
