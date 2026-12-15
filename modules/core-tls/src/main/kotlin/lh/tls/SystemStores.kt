package lh.tls

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicReference

/** One operating-system certificate source. [keyStore] is null when it could not be loaded ([error] says why). */
class StoreSource(val name: String, val keyStore: KeyStore?, val anchors: Int, val error: String? = null)

/** Supplies the OS stores; replaceable in tests. */
fun interface SystemStoreProbe { fun load(): List<StoreSource> }

/**
 * The operating system's trusted roots, consulted IN ADDITION to the JVM's own `cacerts`, so that CAs installed in the OS (corporate roots,
 * development CAs) work without configuring the JVM: Windows "Windows-ROOT", macOS "KeychainStore", Linux the distribution CA bundle.
 * Loaded once and cached; failures are recorded per source (see `lh doctor`) and never fatal.
 */
object SystemStores : SystemStoreProbe {
    private val cache = AtomicReference<List<StoreSource>?>()

    override fun load(): List<StoreSource> = cache.get() ?: detect().also { cache.compareAndSet(null, it) }

    fun reset() { cache.set(null) }

    fun detect(os: String = System.getProperty("os.name").orEmpty(), env: Map<String, String> = System.getenv()): List<StoreSource> {
        val o = os.lowercase()
        return when {
            o.contains("win") -> listOf("Windows-ROOT", "Windows-ROOT-LOCALMACHINE").map(::keyStoreSource)
            o.contains("mac") || o.contains("darwin") -> listOf("KeychainStore", "KeychainStore-ROOT").map(::keyStoreSource)
            else -> linuxBundles(env)
        }
    }

    private fun keyStoreSource(type: String): StoreSource = try {
        val ks = KeyStore.getInstance(type).also { it.load(null, null) }
        StoreSource(type, ks, ks.aliases().toList().size)
    } catch (t: Throwable) {
        StoreSource(type, null, 0, t.message ?: t.javaClass.simpleName)
    }

    private fun linuxBundles(env: Map<String, String>): List<StoreSource> {
        val candidates = listOfNotNull(env["SSL_CERT_FILE"]) + listOf(
            "/etc/ssl/certs/ca-certificates.crt", "/etc/pki/tls/certs/ca-bundle.crt", "/etc/ssl/cert.pem", "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem",
        )
        val file = candidates.map(Path::of).firstOrNull { Files.isRegularFile(it) } ?: return emptyList()
        return listOf(bundleSource(file))
    }

    /** A PEM bundle as a source (also used for tests and custom locations). */
    fun bundleSource(file: Path): StoreSource = try {
        val certs = CertUtil.parsePem(String(Files.readAllBytes(file), Charsets.ISO_8859_1))
        StoreSource(file.toString(), inMemory(certs), certs.size)
    } catch (t: Throwable) {
        StoreSource(file.toString(), null, 0, t.message ?: t.javaClass.simpleName)
    }

    internal fun inMemory(certs: List<X509Certificate>): KeyStore {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).also { it.load(null, null) }
        certs.forEachIndexed { i, c -> ks.setCertificateEntry("lh-$i", c) }
        return ks
    }
}
