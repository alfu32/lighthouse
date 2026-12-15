package lh.model

import kotlinx.serialization.Serializable

/**
 * TLS settings of ONE layer (user/app config, collection, folder, request). Every field is optional: `null` / empty means
 * "inherit". Layers resolve request > folder > collection > app config; [verify] and [useSystemStore] take the first non-null
 * value, [trustedCerts] accumulates outer to inner. See `lh.tls.TlsLayers` (module core-tls) and FR-TLS.
 *
 * The user-facing model has exactly two options ("Certificate handling"):
 *  * trust everything: `verify = false`;
 *  * use the certificate store + my trusted certificates: `verify = true` (or inherited), with [useSystemStore] choosing whether the
 *    operating system store is consulted in addition to the JVM's own, and [trustedCerts] listing the extra certificates.
 */
@Serializable
data class TlsConfig(
    /** false = accept every certificate regardless of chain, expiry or host name ("trust everything"; test servers only). null = inherit. */
    val verify: Boolean? = null,
    /** Also trust the operating system certificate store (Windows "Trusted Root", macOS Keychain, Linux CA bundle). null = inherit; default true. */
    val useSystemStore: Boolean? = null,
    /**
     * Trusted certificates: PEM/DER certificate files (leaf OR CA), PKCS#12/JKS stores, or directories of them. Relative paths resolve
     * against the layer's base directory (the collection root for collection/folder/request layers, the config directory for the app config).
     * A listed certificate equal to the server's leaf is accepted outright (even if expired or issued for another host name); a listed CA
     * is a trust anchor and normal chain, expiry and host name checks apply.
     */
    val trustedCerts: List<String> = emptyList(),
) {
    fun isEmpty(): Boolean = verify == null && useSystemStore == null && trustedCerts.isEmpty()
}

/** The effective, fully resolved policy every engine applies. Paths in [trustedCerts] are absolute. */
data class TlsPolicy(
    val verify: Boolean = true,
    val useSystemStore: Boolean = true,
    val trustedCerts: List<String> = emptyList(),
) {
    companion object {
        val DEFAULT = TlsPolicy()

        /** Log line (level `warn`) emitted for every request sent with verification switched off; reports count it. */
        const val VERIFY_DISABLED_WARNING = "TLS certificate verification is disabled for this request"
    }
}
