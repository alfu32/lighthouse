package lh.tls

import lh.exec.CertInfo
import lh.exec.TlsFailure
import lh.model.TlsPolicy
import java.net.InetSocketAddress
import java.net.Socket
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager

/** What a server presented. [failure] is null when [TlsInspector.inspect]'s policy accepts the chain. */
class InspectResult(
    val host: String,
    val port: Int,
    val certificates: List<X509Certificate>,
    val failure: TlsFailure?,
    val protocol: String,
    val cipherSuite: String,
) {
    /** Leaf first. */
    val chain: List<CertInfo> get() = certificates.map(CertUtil::info)
    val accepted: Boolean get() = failure == null
}

/** Connects to a TLS server, captures the certificate chain without judging it, then judges it against a policy. Sends no application data. */
object TlsInspector {
    fun inspect(host: String, port: Int = 443, policy: TlsPolicy = TlsPolicy.DEFAULT, timeoutMs: Int = 10_000, systemStores: SystemStoreProbe = SystemStores): InspectResult {
        val ctx = SSLContext.getInstance("TLS").also { it.init(null, arrayOf<TrustManager>(TrustAll), null) }
        // through the app-wide proxy settings (HTTP CONNECT / SOCKS), like every other connection
        lh.net.ProxyTunnel.connect(lh.net.ProxyContext.resolver, "https", host, port, timeoutMs).socket.use { raw ->
            raw.soTimeout = timeoutMs
            (ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket).use { ssl ->
                if (!CertUtil.isIpLiteral(host)) {
                    val p = ssl.sslParameters
                    runCatching { p.serverNames = listOf(SNIHostName(host)) }
                    ssl.sslParameters = p
                }
                ssl.startHandshake()
                val chain = ssl.session.peerCertificates.filterIsInstance<X509Certificate>()
                val failure = TlsTrust.check(policy, chain, host, port, systemStores)
                return InspectResult(host, port, chain, failure, ssl.session.protocol, ssl.session.cipherSuite)
            }
        }
    }

    /** Splits `host`, `host:port`, `[v6]:port` or a URL into host and port (default 443). */
    fun parseTarget(target: String): Pair<String, Int> {
        val t = target.trim()
        if ("://" in t) {
            val u = java.net.URI(t)
            val host = u.host ?: throw IllegalArgumentException("No host in $target")
            val port = if (u.port > 0) u.port else when (u.scheme?.lowercase()) { "http", "ws" -> 80; else -> 443 }
            return host to port
        }
        if (t.startsWith("[")) {
            val end = t.indexOf(']')
            require(end > 0) { "Invalid address: $target" }
            val port = t.substring(end + 1).removePrefix(":").toIntOrNull() ?: 443
            return t.substring(1, end) to port
        }
        val i = t.lastIndexOf(':')
        if (i > 0 && t.indexOf(':') == i) {
            val port = t.substring(i + 1).toIntOrNull() ?: throw IllegalArgumentException("Invalid port in $target")
            return t.substring(0, i) to port
        }
        require(t.isNotEmpty()) { "Missing host" }
        return t to 443
    }
}
