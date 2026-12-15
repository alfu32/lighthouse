package lh.tls

import lh.exec.TlsFailure
import lh.exec.TlsFailureReason
import lh.model.TlsPolicy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * TLS material for one [TlsPolicy], ready for OkHttp (`sslSocketFactory(socketFactory, trustManager)` + `hostnameVerifier`), the JDK
 * `HttpClient` (`sslContext`), grpc-okhttp and plain `SSLSocket`s (call [applyTo] so the JDK also checks the host name).
 */
class TlsContext internal constructor(
    val policy: TlsPolicy,
    val sslContext: SSLContext,
    val trustManager: X509ExtendedTrustManager,
    val hostnameVerifier: HostnameVerifier,
) {
    val socketFactory: SSLSocketFactory get() = sslContext.socketFactory

    /** Enables the JDK's own host name check on [socket] when the policy verifies; with "trust everything" this is a no-op. */
    fun applyTo(socket: SSLSocket) {
        if (!policy.verify) return
        val p = socket.sslParameters
        p.endpointIdentificationAlgorithm = "HTTPS"
        socket.sslParameters = p
    }
}

object TlsTrust {
    /** Builds the trust material. Throws IllegalArgumentException (clear message) when a listed trusted certificate is missing or unreadable. */
    fun context(policy: TlsPolicy, keyManagers: Array<KeyManager>? = null, systemStores: SystemStoreProbe = SystemStores): TlsContext {
        val ctx = SSLContext.getInstance("TLS")
        if (!policy.verify) {
            ctx.init(keyManagers, arrayOf<TrustManager>(TrustAll), null)
            return TlsContext(policy, ctx, TrustAll, HostnameVerifier { _, _ -> true })
        }
        val tm = PolicyTrustManager.build(policy, systemStores)
        ctx.init(keyManagers, arrayOf<TrustManager>(tm), null)
        return TlsContext(policy, ctx, tm, PolicyHostnameVerifier(tm.trustedFingerprints))
    }

    private data class CacheKey(val policy: TlsPolicy, val stamps: List<Long>)
    private val cache = ConcurrentHashMap<CacheKey, TlsContext>()

    /** Like [context] without client certificates, cached per policy and re-created when a listed certificate file changes. */
    fun cached(policy: TlsPolicy, systemStores: SystemStoreProbe = SystemStores): TlsContext {
        if (systemStores !== SystemStores) return context(policy, null, systemStores)
        val stamps = policy.trustedCerts.map { runCatching { Files.getLastModifiedTime(Path.of(it)).toMillis() }.getOrDefault(-1L) }
        if (cache.size > 64) cache.clear()
        return cache.computeIfAbsent(CacheKey(policy, stamps)) { context(policy, null, systemStores) }
    }

    /**
     * Validates an already obtained chain (leaf first) against [policy] for [host]:[port]. Returns null when it would be accepted,
     * otherwise the structured failure. Used by `lh tls inspect` and the UI; never connects.
     */
    fun check(policy: TlsPolicy, chain: List<X509Certificate>, host: String, port: Int, systemStores: SystemStoreProbe = SystemStores): TlsFailure? {
        if (!policy.verify) return null
        val tm = PolicyTrustManager.build(policy, systemStores)
        try {
            tm.check(chain.toTypedArray(), "UNKNOWN", host, port, hostCheck = false)
        } catch (e: TlsTrustException) {
            return e.failure
        }
        val leaf = chain.first()
        if (CertUtil.sha256(leaf).let(CertUtil::normalizeFingerprint) in tm.trustedFingerprints) return null
        if (HostMatch.matches(host, leaf)) return null
        return failure(TlsFailureReason.HOSTNAME_MISMATCH, host, port, chain)
    }

    internal fun failure(reason: TlsFailureReason, host: String, port: Int, chain: List<X509Certificate>, detail: String? = null): TlsFailure {
        val infos = chain.map(CertUtil::info)
        return TlsFailure(host, port, reason, infos, TlsMessages.build(reason, host, port, infos, detail))
    }
}

/** Accepts everything. Extends X509ExtendedTrustManager so the JDK adds neither its own algorithm constraints nor an identity check. */
internal object TrustAll : X509ExtendedTrustManager() {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {}
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {}
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {}
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {}
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** Where a trust manager came from, for diagnostics. */
internal class TrustSource(val name: String, val tm: X509ExtendedTrustManager)

/**
 * Accepts a chain when ANY source validates it: the JVM default trust store, the OS store (optional), and the user's trusted certificates
 * (CAs as trust anchors). A trusted certificate equal to the presented leaf is accepted outright. Rejections throw [TlsTrustException]
 * carrying the chain and the reason.
 */
internal class PolicyTrustManager(
    val policy: TlsPolicy,
    private val sources: List<TrustSource>,
    val trustedFingerprints: Set<String>,
) : X509ExtendedTrustManager() {

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = check(chain, authType, "", -1, hostCheck = false)

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
        val (h, p) = peer(socket)
        check(chain, authType, h, p, socket = socket)
    }

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) =
        check(chain, authType, engine?.peerHost.orEmpty(), engine?.peerPort ?: -1, engine = engine)

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = sources.first().tm.checkClientTrusted(chain, authType)
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) = sources.first().tm.checkClientTrusted(chain, authType, socket)
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) = sources.first().tm.checkClientTrusted(chain, authType, engine)
    override fun getAcceptedIssuers(): Array<X509Certificate> = sources.flatMap { it.tm.acceptedIssuers.toList() }.toTypedArray()

    private fun peer(socket: Socket?): Pair<String, Int> {
        if (socket is SSLSocket) {
            val hs = socket.handshakeSession
            val host = hs?.peerHost ?: socket.inetAddress?.hostAddress.orEmpty()
            val port = hs?.peerPort?.takeIf { it > 0 } ?: socket.port
            return host to port
        }
        return (socket?.inetAddress?.hostAddress.orEmpty()) to (socket?.port ?: -1)
    }

    fun check(chain: Array<X509Certificate>, authType: String, host: String, port: Int, socket: Socket? = null, engine: SSLEngine? = null, hostCheck: Boolean = true) {
        if (chain.isEmpty()) throw CertificateException("Empty certificate chain")
        if (CertUtil.normalizeFingerprint(CertUtil.sha256(chain[0])) in trustedFingerprints) return
        var first: CertificateException? = null
        for (s in sources) {
            try {
                when {
                    !hostCheck -> s.tm.checkServerTrusted(chain, authType)
                    socket != null -> s.tm.checkServerTrusted(chain, authType, socket)
                    engine != null -> s.tm.checkServerTrusted(chain, authType, engine)
                    else -> s.tm.checkServerTrusted(chain, authType)
                }
                return
            } catch (e: CertificateException) {
                if (first == null) first = e
            }
        }
        // Rejected. If the chain is fine without the host-aware (identity) check, the host name was the problem.
        val chainOk = hostCheck && (socket != null || engine != null) && sources.any { runCatching { it.tm.checkServerTrusted(chain, authType) }.isSuccess }
        val list = chain.toList()
        val failure = when {
            chainOk -> TlsTrust.failure(TlsFailureReason.HOSTNAME_MISMATCH, host, port, list)
            else -> classify(list, host, port, first)
        }
        TlsFailures.record(failure)
        throw TlsTrustException(failure, first)
    }

    private fun classify(chain: List<X509Certificate>, host: String, port: Int, cause: Exception?): TlsFailure {
        val now = java.util.Date()
        val expired = chain.firstOrNull { now.after(it.notAfter) }
        val early = chain.firstOrNull { now.before(it.notBefore) }
        val reason = when {
            expired != null -> TlsFailureReason.EXPIRED
            early != null -> TlsFailureReason.NOT_YET_VALID
            chain.size == 1 && CertUtil.isSelfSigned(chain[0]) -> TlsFailureReason.SELF_SIGNED
            cause?.message?.contains("revoked", ignoreCase = true) == true -> TlsFailureReason.REVOKED
            chain.isNotEmpty() && (cause == null || isPathProblem(cause)) -> TlsFailureReason.UNKNOWN_ISSUER
            else -> TlsFailureReason.OTHER
        }
        // an expired/not-yet-valid failure is reported against the offending certificate: put it first for the message
        val ordered = when (reason) {
            TlsFailureReason.EXPIRED -> listOf(expired!!) + chain.filter { it !== expired }
            TlsFailureReason.NOT_YET_VALID -> listOf(early!!) + chain.filter { it !== early }
            else -> chain
        }
        val f = TlsTrust.failure(reason, host, port, ordered, cause?.message)
        return if (ordered === chain) f else f.copy(chain = chain.map(CertUtil::info))
    }

    private fun isPathProblem(e: Throwable): Boolean {
        var c: Throwable? = e
        while (c != null) {
            val m = c.message.orEmpty()
            if (m.contains("path building failed") || m.contains("unable to find valid certification path") || m.contains("trust anchor") || m.contains("PKIX")) return true
            c = c.cause?.takeIf { it !== c }
        }
        return false
    }

    companion object {
        fun build(policy: TlsPolicy, systemStores: SystemStoreProbe): PolicyTrustManager {
            val sources = mutableListOf<TrustSource>()
            sources += TrustSource("jvm-default", extended(TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).also { it.init(null as KeyStore?) }))
            if (policy.useSystemStore) {
                for (s in systemStores.load()) {
                    val ks = s.keyStore ?: continue
                    if (s.anchors == 0) continue
                    runCatching { sources += TrustSource(s.name, extended(TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).also { it.init(ks) })) }
                }
            }
            val fingerprints = mutableSetOf<String>()
            if (policy.trustedCerts.isNotEmpty()) {
                val certs = CertFiles.load(policy.trustedCerts)
                certs.mapTo(fingerprints) { CertUtil.normalizeFingerprint(CertUtil.sha256(it)) }
                sources += TrustSource("trusted-certificates", extended(TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).also { it.init(SystemStores.inMemory(certs)) }))
            }
            return PolicyTrustManager(policy, sources, fingerprints)
        }

        private fun extended(f: TrustManagerFactory): X509ExtendedTrustManager {
            val tm = f.trustManagers.filterIsInstance<X509TrustManager>().first()
            return tm as? X509ExtendedTrustManager ?: object : X509ExtendedTrustManager() {
                override fun checkClientTrusted(c: Array<X509Certificate>, a: String) = tm.checkClientTrusted(c, a)
                override fun checkServerTrusted(c: Array<X509Certificate>, a: String) = tm.checkServerTrusted(c, a)
                override fun checkClientTrusted(c: Array<X509Certificate>, a: String, s: Socket?) = tm.checkClientTrusted(c, a)
                override fun checkServerTrusted(c: Array<X509Certificate>, a: String, s: Socket?) = tm.checkServerTrusted(c, a)
                override fun checkClientTrusted(c: Array<X509Certificate>, a: String, e: SSLEngine?) = tm.checkClientTrusted(c, a)
                override fun checkServerTrusted(c: Array<X509Certificate>, a: String, e: SSLEngine?) = tm.checkServerTrusted(c, a)
                override fun getAcceptedIssuers(): Array<X509Certificate> = tm.acceptedIssuers
            }
        }
    }
}

/** Host name verifier for clients that verify names themselves (OkHttp): subject alternative names, or an explicitly trusted leaf. */
internal class PolicyHostnameVerifier(private val trustedFingerprints: Set<String>) : HostnameVerifier {
    override fun verify(host: String, session: SSLSession): Boolean {
        val chain = runCatching { session.peerCertificates.filterIsInstance<X509Certificate>() }.getOrDefault(emptyList())
        val leaf = chain.firstOrNull() ?: return false
        if (CertUtil.normalizeFingerprint(CertUtil.sha256(leaf)) in trustedFingerprints) return true
        if (HostMatch.matches(host, leaf)) return true
        TlsFailures.record(TlsTrust.failure(TlsFailureReason.HOSTNAME_MISMATCH, host, session.peerPort, chain))
        return false
    }
}
