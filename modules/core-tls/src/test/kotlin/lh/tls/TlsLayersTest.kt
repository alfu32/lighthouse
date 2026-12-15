package lh.tls

import lh.model.TlsConfig
import lh.model.TlsPolicy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class TlsLayersTest {
    @TempDir lateinit var dir: Path

    @Test
    fun `no layers is the default policy`() {
        assertEquals(TlsPolicy.DEFAULT, TlsLayers.resolve(emptyList()))
        assertEquals(TlsPolicy.DEFAULT, TlsLayers.resolve(listOf(TlsLayer(null), TlsLayer(TlsConfig()))))
        assertTrue(TlsPolicy.DEFAULT.verify && TlsPolicy.DEFAULT.useSystemStore)
    }

    @Test
    fun `inner layers win and certificates accumulate`() {
        val app = TlsLayer(TlsConfig(verify = false, useSystemStore = false, trustedCerts = listOf("certs/app.pem")), dir.resolve("home"), "app settings")
        val col = TlsLayer(TlsConfig(verify = true, trustedCerts = listOf("certs/col.pem")), dir.resolve("col"), "collection")
        val folder = TlsLayer(TlsConfig(trustedCerts = listOf("certs/col.pem", "certs/f.pem")), dir.resolve("col"), "folder a")
        val req = TlsLayer(TlsConfig(useSystemStore = true), dir.resolve("col"), "request")
        val x = TlsLayers.explain(listOf(app, col, folder, req))
        assertTrue(x.policy.verify); assertEquals("collection", x.verifyOrigin)
        assertTrue(x.policy.useSystemStore); assertEquals("request", x.systemStoreOrigin)
        assertEquals(
            listOf(dir.resolve("home/certs/app.pem"), dir.resolve("col/certs/col.pem"), dir.resolve("col/certs/f.pem")).map { it.toAbsolutePath().normalize().toString() },
            x.policy.trustedCerts,
        )
        assertEquals(listOf("app settings", "collection", "folder a"), x.certs.map { it.second })
        val onlyApp = TlsLayers.explain(listOf(app))
        assertFalse(onlyApp.policy.verify); assertEquals("app settings", onlyApp.verifyOrigin)
        assertEquals(TlsLayers.DEFAULT_ORIGIN, TlsLayers.explain(listOf(folder)).verifyOrigin)
    }

    @Test
    fun `user configuration round trip and certificate list`() {
        val file = dir.resolve("home/tls.yaml")
        assertEquals(TlsConfig(), TlsUserConfig.load(file))
        TlsUserConfig.save(TlsConfig(verify = false, useSystemStore = false), file)
        assertEquals(TlsConfig(verify = false, useSystemStore = false), TlsUserConfig.load(file))
        TlsUserConfig.save(TlsConfig(), file)
        assertEquals(TlsConfig(), TlsUserConfig.load(file))

        val cert = TestCerts.selfSigned("dev.internal")
        val added = TlsUserConfig.addCertificate(cert.certificatePem(), file)
        assertFalse(added.alreadyPresent)
        assertTrue(added.listedAs.startsWith("certs/dev.internal-") && added.listedAs.endsWith(".pem"), added.listedAs)
        assertTrue(Files.isRegularFile(added.file))
        assertFalse(Files.readString(added.file).contains("PRIVATE KEY"))
        assertTrue(TlsUserConfig.addCertificate(cert.certificatePem(), file).alreadyPresent)
        assertEquals(listOf(added.listedAs), TlsUserConfig.load(file).trustedCerts)
        assertEquals(CertUtil.sha256(cert.certificate), TlsUserConfig.certificates(file).single().info!!.sha256)
        // the layer resolves the relative entry against the configuration's folder
        assertEquals(listOf(added.file.toAbsolutePath().normalize().toString()), TlsLayers.resolve(listOf(TlsUserConfig.layer(file))).trustedCerts)

        val other = TestCerts.selfSigned("other.internal")
        TlsUserConfig.addCertificate(other.certificatePem(), file)
        assertEquals(0, TlsUserConfig.removeCertificate("00:11:22:33", file))
        assertEquals(1, TlsUserConfig.removeCertificate(CertUtil.sha256(cert.certificate), file))
        assertFalse(Files.exists(added.file))
        assertEquals(CertUtil.sha256(other.certificate), TlsUserConfig.certificates(file).single().info!!.sha256)
        assertEquals(1, TlsUserConfig.removeCertificate(CertUtil.sha256(other.certificate).take(11), file), "a fingerprint prefix is enough")
        assertTrue(Files.readString(file).startsWith("#"))
        Files.list(file.parent).use { s -> assertTrue(s.noneMatch { it.fileName.toString().endsWith(".tmp") }) }
    }

    @Test
    fun `unreadable entries are listed with their error and a malformed file is reported by name`() {
        val file = dir.resolve("tls.yaml")
        TlsUserConfig.save(TlsConfig(trustedCerts = listOf("certs/gone.pem")), file)
        val entry = TlsUserConfig.certificates(file).single()
        assertEquals("certs/gone.pem", entry.listedAs)
        assertTrue(entry.info == null && entry.error != null)
        Files.writeString(file, "verify: [not, a, boolean\n")
        val e = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) { TlsUserConfig.load(file) }
        assertTrue(e.message!!.contains("tls.yaml"))
        Files.writeString(file, "verify: false\nsomethingNew: 1\n")
        assertEquals(TlsConfig(verify = false), TlsUserConfig.load(file), "unknown keys are tolerated")
    }
}
