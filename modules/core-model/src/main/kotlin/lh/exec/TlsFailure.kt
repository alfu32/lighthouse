package lh.exec

import java.time.Instant

enum class TlsFailureReason { UNKNOWN_ISSUER, SELF_SIGNED, EXPIRED, NOT_YET_VALID, HOSTNAME_MISMATCH, REVOKED, OTHER }

/** One certificate of a server chain, as shown to the user (and storable via [pem]). [sha256] is upper-case hex with colons. */
data class CertInfo(
    val subject: String,
    val issuer: String,
    val notBefore: Instant,
    val notAfter: Instant,
    val sha256: String,
    val sans: List<String> = emptyList(),
    val selfSigned: Boolean = false,
    /** The certificate as a PEM block, so a UI can store it ("Trust this certificate") straight from a failure. */
    val pem: String = "",
)

/**
 * Structured reason a TLS connection was refused, carried by [ExecEvent.Failed.tls] so UIs can offer "trust this certificate".
 * [chain] is leaf first (may be empty when the handshake failed before a certificate arrived).
 */
data class TlsFailure(
    val host: String,
    val port: Int,
    val reason: TlsFailureReason,
    val chain: List<CertInfo>,
    /** One-line message including the fix. */
    val message: String,
) {
    val leaf: CertInfo? get() = chain.firstOrNull()
}
