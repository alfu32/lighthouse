package lh.net

import java.io.IOException
import java.net.Authenticator
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Adapts a [ProxyResolver] to `java.net.ProxySelector` (OkHttp, `java.net.http.HttpClient`). Fails closed: if the decision fails
 * (PAC error, incomplete manual proxy) the returned proxy is an unreachable placeholder, never DIRECT.
 * Credentials are remembered per proxy host:port and only handed out to that proxy ([authenticator], [credentialsFor]).
 */
class JavaProxySelector(
    private val resolver: ProxyResolver,
    /** Called with the credentials of every SOCKS route handed out (the JVM's SOCKS client asks the default Authenticator). */
    private val onSocksCredentials: ((host: String, port: Int, user: String, password: String) -> Unit)? = null,
) : ProxySelector() {
    private val creds = ConcurrentHashMap<String, Pair<String, String>>()

    fun credentialsFor(host: String, port: Int): Pair<String, String>? = creds["${host.lowercase()}:$port"]

    override fun select(uri: URI?): List<Proxy> {
        val host = uri?.host ?: return listOf(Proxy.NO_PROXY)
        val scheme = uri.scheme ?: "http"
        // The JDK asks with "socket://host:port" for every plain java.net.Socket in the process (database drivers, our own tunnel code).
        // Engines that want a proxy for raw sockets use ProxyTunnel explicitly; implicit proxying would also proxy the proxy connection.
        if (scheme.equals("socket", true)) return listOf(Proxy.NO_PROXY)
        val target = ProxyTarget(scheme, host.trim('[', ']'), if (uri.port > 0) uri.port else ProxyTarget.defaultPort(scheme))
        val decision = try { resolver.resolve(target) } catch (_: ProxyResolutionException) {
            return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy-resolution-failed.invalid", 1)))
        }
        val ordered = decision.routes.sortedBy { r -> if (r is ProxyRoute.Via && BadProxies.isBad(r.proxy.display)) 1 else 0 }
        return ordered.map { r ->
            when (r) {
                ProxyRoute.Direct -> Proxy.NO_PROXY
                is ProxyRoute.Via -> {
                    val ep = r.proxy
                    if (ep.user != null && ep.password != null) {
                        creds["${ep.host.lowercase()}:${ep.port}"] = ep.user to ep.password
                        if (ep.kind != ProxyKind.HTTP) onSocksCredentials?.invoke(ep.host, ep.port, ep.user, ep.password)
                    }
                    // JDK SOCKS proxies speak SOCKS5 and fall back to SOCKS4; the version cannot be forced per proxy here.
                    Proxy(if (ep.kind == ProxyKind.HTTP) Proxy.Type.HTTP else Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(ep.host, ep.port))
                }
            }
        }
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        val a = sa as? InetSocketAddress ?: return
        BadProxies.mark("${a.hostString}:${a.port}")
    }

    /** For `HttpClient.Builder.authenticator`: answers only proxy challenges, only for proxies this selector handed out. */
    val authenticator: Authenticator = object : Authenticator() {
        override fun getPasswordAuthentication(): PasswordAuthentication? {
            // HTTP proxies ask with requestorType PROXY; the JDK SOCKS client asks with protocol "SOCKS5"/"SOCKS4".
            if (requestorType != RequestorType.PROXY && requestingProtocol?.startsWith("SOCKS", true) != true) return null
            val c = credentialsFor(requestingHost ?: return null, requestingPort) ?: return null
            return PasswordAuthentication(c.first, c.second.toCharArray())
        }
    }

    companion object {
        /**
         * `java.net.http.HttpClient` refuses Basic authentication towards HTTPS CONNECT proxies unless this is cleared. Called when a
         * resolver is installed, before any HttpClient is used.
         */
        fun allowBasicTunnelAuth() {
            if (System.getProperty("jdk.http.auth.tunneling.disabledSchemes") == null) System.setProperty("jdk.http.auth.tunneling.disabledSchemes", "")
        }
    }
}
