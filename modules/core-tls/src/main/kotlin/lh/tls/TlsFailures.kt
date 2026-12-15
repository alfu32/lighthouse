package lh.tls

import lh.exec.CertInfo
import lh.exec.ExecEvent
import lh.exec.TlsFailure
import lh.exec.TlsFailureReason
import java.security.cert.CertificateException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.SSLException

/** A certificate was refused. Carries the structured [failure] (reason + chain) so UIs can offer "trust this certificate". */
class TlsTrustException(val failure: TlsFailure, cause: Throwable? = null) : CertificateException(failure.message, cause)

internal object TlsMessages {
    private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneOffset.UTC)

    private fun shortFp(c: CertInfo?) = c?.sha256?.split(':')?.take(8)?.joinToString(":")?.let { "$it:…" } ?: "unknown"

    fun build(reason: TlsFailureReason, host: String, port: Int, chain: List<CertInfo>, detail: String? = null): String {
        val leaf = chain.firstOrNull()
        val target = if (port == 443 || port <= 0) host else "$host:$port"
        val fix = "Trust it with `lh tls trust $target`, add its CA with --cacert FILE, or skip verification with --insecure."
        return when (reason) {
            TlsFailureReason.SELF_SIGNED -> "Certificate for $host is self-signed (SHA-256 ${shortFp(leaf)}). $fix"
            TlsFailureReason.UNKNOWN_ISSUER -> "Certificate for $host was issued by an unknown authority '${leaf?.issuer}' (SHA-256 ${shortFp(leaf)}). $fix"
            TlsFailureReason.EXPIRED -> "Certificate for $host expired on ${leaf?.notAfter?.let(DATE::format)} (SHA-256 ${shortFp(leaf)}). $fix"
            TlsFailureReason.NOT_YET_VALID -> "Certificate for $host is not valid before ${leaf?.notBefore?.let(DATE::format)} (SHA-256 ${shortFp(leaf)}). $fix"
            TlsFailureReason.HOSTNAME_MISMATCH -> "Certificate presented by $host is not valid for that name (valid for: ${leaf?.sans?.joinToString(", ")?.ifEmpty { "no DNS or IP names" }}; SHA-256 ${shortFp(leaf)}). $fix"
            TlsFailureReason.REVOKED -> "Certificate for $host has been revoked (SHA-256 ${shortFp(leaf)})."
            TlsFailureReason.OTHER -> "The TLS certificate of $host was rejected${detail?.let { ": $it" } ?: ""}. Skip verification with --insecure if this is a test server."
        }
    }
}

/** Remembers the last certificate failure per host:port so engines whose exceptions lose the cause chain can still report it. */
object TlsFailures {
    private class Entry(val failure: TlsFailure, val at: Long)
    private val recent = ConcurrentHashMap<String, Entry>()

    private fun key(host: String, port: Int) = "${host.lowercase()}:$port"

    fun record(failure: TlsFailure) {
        if (recent.size > 256) { val cutoff = System.nanoTime() - 60_000_000_000L; recent.entries.removeIf { it.value.at < cutoff } }
        recent[key(failure.host, failure.port)] = Entry(failure, System.nanoTime())
    }

    /** The last failure for [host]:[port] younger than [maxAgeMs] (port <= 0 matches any port of that host). */
    fun recent(host: String, port: Int, maxAgeMs: Long = 30_000): TlsFailure? {
        val cutoff = System.nanoTime() - maxAgeMs * 1_000_000
        val e = if (port > 0) recent[key(host, port)] else recent.entries.firstOrNull { it.key.startsWith(host.lowercase() + ":") }?.value
        return e?.takeIf { it.at >= cutoff }?.failure
    }

    fun clear() = recent.clear()
}

object TlsErrors {
    private val CERT_HINTS = listOf("not verified", "No subject alternative", "No name matching", "certificate", "PKIX", "trust anchor", "path building")

    /**
     * Extracts the structured certificate failure from any exception thrown by a TLS connection, or null when it was not a trust problem.
     * Pass the target [host]/[port] when known: some stacks (OkHttp host name checks, gRPC) drop the cause chain, so the last recorded failure
     * for that endpoint is used as a fallback.
     */
    fun failureOf(t: Throwable, host: String? = null, port: Int = -1): TlsFailure? {
        var c: Throwable? = t
        var depth = 0
        var tlsish = false
        while (c != null && depth++ < 12) {
            if (c is TlsTrustException) return c.failure
            if (c is SSLException) tlsish = true
            val m = c.message.orEmpty()
            if (CERT_HINTS.any { m.contains(it, ignoreCase = true) }) tlsish = true
            c = c.cause?.takeIf { it !== c }
        }
        if (host != null && tlsish) return TlsFailures.recent(host, port)
        return null
    }

    /** A `Failed` event for [t]; carries the structured [TlsFailure] when it was a certificate problem, otherwise [fallbackMessage]. */
    fun failedEvent(t: Throwable, host: String?, port: Int, fallbackMessage: String): ExecEvent.Failed {
        val f = failureOf(t, host, port)
        return if (f != null) ExecEvent.Failed(f.message, t, f) else ExecEvent.Failed(fallbackMessage, t)
    }

    internal fun nowInstant(): Instant = Instant.now()
}
