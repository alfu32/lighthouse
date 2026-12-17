@file:OptIn(InternalDriverTestApi::class)

package lh.sql

import lh.net.*
import lh.nettest.FakeHttpProxy
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** JDBC driver downloads use the app-wide proxy settings, including proxy login (FR-PROXY-05). The URL and checksum logic is untouched. */
class DriverProxyTest {
    @AfterTest fun reset() { ProxyContext.install(ProxyResolver(ProxySettings.SYSTEM, env = { null })); SqlDrivers.clearUserJars() }

    @Test fun `a driver is downloaded through an authenticated HTTP proxy`() {
        val good = jarBytes("fake/FakeDriver.class" to "x", "META-INF/MANIFEST.MF" to "Manifest-Version: 1.0\n")
        val e = fakeEntry(good)
        val home = Files.createTempDirectory("lh-drv-proxy")
        FakeRepo().use { repo ->
            repo.serve(e.main!!, good)
            val repoPort = repo.base.substringAfter("127.0.0.1:").substringBefore('/').toInt()
            FakeHttpProxy(InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), repoPort), "dl" to "pw").use { proxy ->
                ProxyContext.install(ProxyResolver(ProxySettings(ProxyMode.MANUAL, ProxyKind.HTTP, "127.0.0.1", proxy.port, "dl", "pw"), env = { null }, os = { emptyList() }))
                val res = DriverDownloads.forTests(home, DriverHttp.client(), "http://127.0.0.1:$repoPort/").install(e) {}
                assertTrue(res is InstallResult.Installed, res.toString())
                assertEquals(sha256Hex(good), sha256Hex(Files.readAllBytes(res.main)))
                assertEquals("127.0.0.1:$repoPort", proxy.targets.first())
                assertTrue(proxy.authHeaders.last()!!.startsWith("Basic "))
            }
        }
        home.toFile().deleteRecursively()
    }
}
