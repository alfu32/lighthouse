package lh.storage

import lh.model.GrpcSpec
import lh.model.HttpOptions
import lh.model.HttpSpec
import lh.model.NetSpec
import lh.model.NetTls
import lh.model.Request
import lh.model.TlsConfig
import lh.model.TlsPolicy
import lh.tls.CertUtil
import lh.tls.TlsLayer
import lh.tls.TlsLayers
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-TLS-01/02/05: `tls` sections of collection, folder and request; layer order; the trusted-certificate lists. */
class TlsStorageTest {
    @TempDir lateinit var tmp: Path
    private val repo = CollectionRepository()
    private fun cert(cn: String) = HeldCertificate.Builder().commonName(cn).addSubjectAlternativeName("127.0.0.1").build()
    private fun abs(root: Path, rel: String) = root.resolve(rel).toAbsolutePath().normalize().toString()

    private fun collection(): Path {
        val root = tmp.resolve("col")
        repo.create(root, "c")
        repo.createFolder(root, "a", FolderMeta())
        repo.createFolder(root, "a/b", FolderMeta())
        repo.createRequest(root, "a/b", Request(name = "r", http = HttpSpec("GET", "https://x.test/")))
        repo.createRequest(root, "", Request(name = "top", http = HttpSpec("GET", "https://x.test/")))
        return root
    }
    private fun path(root: Path, name: String) = repo.load(root).requests().first { it.request.name == name }.path

    @Test fun `tls sections round trip and stay out of files that do not use them`() {
        val root = collection()
        assertFalse(Files.readString(root.resolve(Layout.COLLECTION_FILE)).contains("tls"))
        repo.saveConfig(root, repo.load(root).config.copy(tls = TlsConfig(verify = false, trustedCerts = listOf("certs/ca.pem"))))
        repo.saveFolderMeta(root, "a", repo.loadFolderMeta(root, "a").copy(tls = TlsConfig(useSystemStore = false)))
        val text = Files.readString(root.resolve(Layout.COLLECTION_FILE))
        assertTrue(text.contains("tls:") && text.contains("verify: false") && text.contains("certs/ca.pem"), text)
        val loaded = repo.load(root)
        assertEquals(TlsConfig(verify = false, trustedCerts = listOf("certs/ca.pem")), loaded.config.tls)
        assertEquals(TlsConfig(useSystemStore = false), repo.loadFolderMeta(root, "a").tls)
        assertNull(repo.loadFolderMeta(root, "a/b").tls)
        val req = Request(name = "t", http = HttpSpec("GET", "https://x.test/", options = HttpOptions(tls = TlsConfig(verify = true, trustedCerts = listOf("certs/x.pem")))))
        val saved = repo.createRequest(root, "", req)
        assertEquals(req.http!!.options.tls, repo.loadRequest(root, saved.path).http!!.options.tls)
    }

    @Test fun `layers resolve request over folder over collection over app and certificates accumulate`() {
        val root = collection()
        repo.saveConfig(root, repo.load(root).config.copy(tls = TlsConfig(verify = false, trustedCerts = listOf("certs/col.pem"))))
        repo.saveFolderMeta(root, "a", repo.loadFolderMeta(root, "a").copy(tls = TlsConfig(verify = true, trustedCerts = listOf("certs/a.pem"))))
        repo.saveFolderMeta(root, "a/b", repo.loadFolderMeta(root, "a/b").copy(tls = TlsConfig(useSystemStore = false, trustedCerts = listOf("certs/b.pem"))))
        val app = TlsLayer(TlsConfig(useSystemStore = true, trustedCerts = listOf("certs/app.pem")), tmp.resolve("home"), "app settings")
        val col = repo.load(root)

        val top = TlsInheritance.explain(col, path(root, "top"), app = app)
        assertEquals(TlsPolicy(verify = false, useSystemStore = true, trustedCerts = listOf(abs(tmp.resolve("home"), "certs/app.pem"), abs(root, "certs/col.pem"))), top.policy)
        assertEquals("collection", top.verifyOrigin); assertEquals("app settings", top.systemStoreOrigin)

        val inner = TlsInheritance.explain(col, path(root, "r"), app = app)
        assertTrue(inner.policy.verify); assertEquals("folder a", inner.verifyOrigin)
        assertFalse(inner.policy.useSystemStore); assertEquals("folder a/b", inner.systemStoreOrigin)
        assertEquals(listOf("certs/app.pem" to tmp.resolve("home"), "certs/col.pem" to root, "certs/a.pem" to root, "certs/b.pem" to root).map { abs(it.second, it.first) }, inner.policy.trustedCerts)

        // the request itself is the innermost stored layer; command line overrides come after it
        val own = Request(name = "r", http = HttpSpec("GET", "https://x.test/", options = HttpOptions(verifyTls = false)))
        assertFalse(TlsInheritance.policy(col, path(root, "r"), own, app = app).verify)
        val both = own.copy(http = own.http!!.copy(options = HttpOptions(verifyTls = false, tls = TlsConfig(verify = true))))
        assertTrue(TlsInheritance.policy(col, path(root, "r"), both, app = app).verify, "tls.verify beats the verifyTls shorthand")
        assertTrue(TlsInheritance.policy(col, path(root, "r"), own, extra = listOf(TlsLayer(TlsConfig(verify = true), null, "command line")), app = app).verify)
        assertEquals(TlsPolicy.DEFAULT, TlsLayers.resolve(TlsInheritance.layers(null, null, emptyList(), null, app = null)))
    }

    @Test fun `per protocol fields map into the same policy`() {
        val grpc = Request(name = "g", protocol = "grpc", grpc = GrpcSpec(target = "h:1", tls = true, insecureSkipVerify = true, caCertFile = "ca/grpc.pem"))
        assertEquals(TlsConfig(verify = false, trustedCerts = listOf("ca/grpc.pem")), TlsInheritance.requestLayer(grpc))
        val net = Request(name = "n", protocol = "net", net = NetSpec(transport = "tls", host = "h", port = 1, tls = NetTls(verify = false, caCertPem = listOf("ca/net.pem"))))
        assertEquals(TlsConfig(verify = false, trustedCerts = listOf("ca/net.pem")), TlsInheritance.requestLayer(net))
        assertNull(TlsInheritance.requestLayer(Request(name = "p", http = HttpSpec("GET", "https://x.test/"))))
        assertNull(TlsInheritance.requestLayer(Request(name = "n", protocol = "net", net = NetSpec(transport = "tls", host = "h", port = 1))))
    }

    @Test fun `trusting a certificate in a collection or folder writes a public PEM and a relative entry`() {
        val root = collection()
        val store = TlsTrustStore(repo)
        val c = cert("dev.internal")
        val added = store.add(c.certificatePem(), TlsTarget.Collection(root))
        assertFalse(added.alreadyPresent)
        assertTrue(added.listedAs.startsWith("certs/dev.internal-") && !Path.of(added.listedAs).isAbsolute, added.listedAs)
        assertTrue(added.file.startsWith(root.resolve("certs")))
        assertFalse(Files.readString(added.file).contains("PRIVATE KEY"))
        assertEquals(listOf(added.listedAs), repo.load(root).config.tls!!.trustedCerts)
        assertTrue(store.add(c.certificatePem(), TlsTarget.Collection(root)).alreadyPresent)
        assertEquals(1, repo.load(root).config.tls!!.trustedCerts.size)
        assertEquals(CertUtil.sha256(c.certificate), store.list(TlsTarget.Collection(root)).single().info!!.sha256)
        // the stored entry is what the policy of every request of the collection trusts
        assertEquals(listOf(added.file.toAbsolutePath().normalize().toString()), TlsInheritance.policy(repo.load(root), path(root, "r"), app = null).trustedCerts)

        val f = cert("folder.internal")
        val inFolder = store.add(f.certificatePem(), TlsTarget.Folder(root, "a"))
        assertEquals(listOf(inFolder.listedAs), repo.loadFolderMeta(root, "a").tls!!.trustedCerts)
        assertEquals(1, TlsInheritance.policy(repo.load(root), path(root, "top"), app = null).trustedCerts.size)
        assertEquals(2, TlsInheritance.policy(repo.load(root), path(root, "r"), app = null).trustedCerts.size)

        // the same certificate listed at two levels: removing one keeps the file for the other
        store.add(c.certificatePem(), TlsTarget.Folder(root, "a/b"))
        assertEquals(1, store.remove(CertUtil.sha256(c.certificate), TlsTarget.Folder(root, "a/b")))
        assertTrue(Files.exists(added.file))
        assertEquals(1, store.remove(CertUtil.sha256(c.certificate), TlsTarget.Collection(root)))
        assertFalse(Files.exists(added.file))
        assertNull(repo.load(root).config.tls, "an emptied tls section disappears")
        assertEquals(0, store.remove(CertUtil.sha256(c.certificate), TlsTarget.Collection(root)))
        assertEquals(1, store.remove(CertUtil.sha256(f.certificate).take(16), TlsTarget.Folder(root, "a")))
    }

    @Test fun `existing files are referenced by path and settings are saved per target`() {
        val root = collection()
        val store = TlsTrustStore(repo)
        val inside = Files.createDirectories(root.resolve("ca")).resolve("corp.pem").also { Files.writeString(it, cert("corp").certificatePem()) }
        val outside = tmp.resolve("elsewhere.pem").also { Files.writeString(it, cert("else").certificatePem()) }
        assertEquals("ca/corp.pem", store.addPath(inside, TlsTarget.Collection(root)))
        assertEquals(outside.toAbsolutePath().normalize().toString(), store.addPath(outside, TlsTarget.Collection(root)))
        assertEquals("ca/corp.pem", store.addPath(inside, TlsTarget.Collection(root)))
        assertEquals(2, store.config(TlsTarget.Collection(root)).trustedCerts.size)
        assertTrue(store.removeEntry("ca/corp.pem", TlsTarget.Collection(root)))
        assertTrue(Files.exists(inside), "referenced files are never deleted")
        store.saveConfig(TlsTarget.Folder(root, "a"), TlsConfig(verify = false))
        assertEquals(TlsConfig(verify = false), store.config(TlsTarget.Folder(root, "a")))
        assertEquals("c", repo.load(root).config.name)
    }

    @Test fun `app target uses the user configuration file`() {
        val file = tmp.resolve("home/tls.yaml")
        val before = System.getProperty("lh.tls.config")
        System.setProperty("lh.tls.config", file.toString())
        try {
            val store = TlsTrustStore(repo)
            val c = cert("app.internal")
            val added = store.add(c.certificatePem(), TlsTarget.App)
            assertTrue(added.file.startsWith(tmp.resolve("home/certs")))
            assertEquals(CertUtil.sha256(c.certificate), store.list(TlsTarget.App).single().info!!.sha256)
            store.saveConfig(TlsTarget.App, store.config(TlsTarget.App).copy(useSystemStore = false))
            assertEquals(false, lh.tls.TlsUserConfig.load().useSystemStore)
            assertEquals(1, lh.tls.TlsUserConfig.layer().config!!.trustedCerts.size)
            assertEquals(1, store.remove(CertUtil.sha256(c.certificate), TlsTarget.App))
            assertTrue(store.list(TlsTarget.App).isEmpty())
        } finally {
            if (before == null) System.clearProperty("lh.tls.config") else System.setProperty("lh.tls.config", before)
        }
    }
}
