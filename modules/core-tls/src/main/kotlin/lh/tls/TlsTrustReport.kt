package lh.tls

import lh.model.TlsPolicy
import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Which trust sources a policy uses and how many trust anchors each contributes (`lh doctor`, Preferences > Security). */
class TlsTrustReport(val policy: TlsPolicy, val sources: List<Source>) {
    class Source(val name: String, val anchors: Int, val error: String? = null)

    fun lines(): List<String> = buildList {
        if (!policy.verify) add("certificate verification is DISABLED (trust everything)")
        for (s in sources) add(if (s.error != null) "${s.name}: not available (${s.error})" else "${s.name}: ${s.anchors} trusted certificate(s)")
    }

    companion object {
        fun current(policy: TlsPolicy = TlsPolicy.DEFAULT, systemStores: SystemStoreProbe = SystemStores): TlsTrustReport {
            val out = mutableListOf<Source>()
            out += try {
                val f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).also { it.init(null as KeyStore?) }
                Source("Java trust store", f.trustManagers.filterIsInstance<X509TrustManager>().sumOf { it.acceptedIssuers.size })
            } catch (t: Throwable) { Source("Java trust store", 0, t.message ?: t.javaClass.simpleName) }
            if (policy.useSystemStore) {
                val stores = runCatching { systemStores.load() }.getOrDefault(emptyList())
                if (stores.isEmpty()) out += Source("operating system store", 0, "none found on this platform")
                for (s in stores) out += Source("operating system store ${s.name}", s.anchors, s.error)
            } else out += Source("operating system store", 0, "switched off")
            for (p in policy.trustedCerts) {
                out += try { Source("trusted certificate $p", CertFiles.loadEntry(java.nio.file.Path.of(p)).size) }
                catch (e: Exception) { Source("trusted certificate $p", 0, e.message ?: e.javaClass.simpleName) }
            }
            return TlsTrustReport(policy, out)
        }
    }
}
