package lh.tls

import lh.model.TlsConfig
import lh.model.TlsPolicy
import java.nio.file.Path

/** One configuration layer: its settings, the directory relative certificate paths resolve against, and a label for "from ..." displays. */
data class TlsLayer(val config: TlsConfig?, val baseDir: Path? = null, val origin: String = "")

/** The resolved policy plus where each part came from (origin labels of the layers; "default" when no layer set it). */
data class TlsExplained(
    val policy: TlsPolicy,
    val verifyOrigin: String,
    val systemStoreOrigin: String,
    /** Absolute certificate path to the origin of the layer that listed it. */
    val certs: List<Pair<String, String>>,
)

/**
 * Layer resolution (FR-TLS-02): layers are given OUTER to INNER (app config, collection, folders, request, then command line overrides).
 * `verify` and `useSystemStore` take the innermost non-null value; `trustedCerts` accumulate.
 */
object TlsLayers {
    const val DEFAULT_ORIGIN = "default"

    fun resolve(layers: List<TlsLayer>): TlsPolicy = explain(layers).policy

    fun explain(layers: List<TlsLayer>): TlsExplained {
        var verify = true; var verifyOrigin = DEFAULT_ORIGIN
        var store = true; var storeOrigin = DEFAULT_ORIGIN
        val certs = LinkedHashMap<String, String>()
        for (l in layers) {
            val c = l.config ?: continue
            c.verify?.let { verify = it; verifyOrigin = l.origin }
            c.useSystemStore?.let { store = it; storeOrigin = l.origin }
            for (p in c.trustedCerts) if (p.isNotBlank()) certs.putIfAbsent(absolute(p, l.baseDir), l.origin)
        }
        return TlsExplained(TlsPolicy(verify, store, certs.keys.toList()), verifyOrigin, storeOrigin, certs.toList())
    }

    /** Absolute, normalized form of a listed path; `~/` expands to the user's home directory. */
    fun absolute(path: String, baseDir: Path?): String {
        val expanded = if (path.startsWith("~/") || path == "~") System.getProperty("user.home") + path.substring(1) else path
        val p = Path.of(expanded)
        val abs = if (p.isAbsolute || baseDir == null) p.toAbsolutePath() else baseDir.toAbsolutePath().resolve(p)
        return abs.normalize().toString()
    }
}
