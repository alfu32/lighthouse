package lh.net

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** A proxy-level failure, distinguishable from a failure of the origin server. Messages never contain credentials. */
class ProxyException(val kind: Kind, message: String, cause: Throwable? = null) : IOException(message, cause) {
    enum class Kind { AUTH_REQUIRED, REFUSED, UNREACHABLE, PROTOCOL, RESOLUTION }
}

/** Proxies that recently failed to connect; they are tried last for a short time. Shared by every engine. */
object BadProxies {
    private val until = ConcurrentHashMap<String, Long>()
    fun mark(display: String, ms: Long = 30_000) { until[display] = System.currentTimeMillis() + ms }
    fun isBad(display: String): Boolean = (until[display] ?: 0L) > System.currentTimeMillis()
    fun clear() = until.clear()
}

/** A connected socket plus the route that produced it ("direct" or "HTTP proxy host:port"; no credentials). */
class TunnelResult(val socket: Socket, val route: ProxyRoute) {
    val via: String get() = route.label
}

/**
 * Opens TCP connections to a target through HTTP CONNECT, SOCKS5 (user/pass, remote DNS) or SOCKS4/4a, for engines whose
 * libraries have no proxy support of their own (FR-PROXY-05). No AWT. UDP is never proxied.
 * TLS to the origin is done by the caller on top of the returned socket, so the app's trust policy still applies.
 */
object ProxyTunnel {
    /** Tries the routes [resolver] gives for [scheme]://[host]:[port] in order (at most 4) and returns the first that connects. */
    fun connect(resolver: ProxyResolver, scheme: String, host: String, port: Int, timeoutMs: Int = 15_000): TunnelResult {
        val decision = try { resolver.resolve(ProxyTarget(scheme, host, port)) } catch (e: ProxyResolutionException) {
            throw ProxyException(ProxyException.Kind.RESOLUTION, "Proxy error: ${e.message}", e)
        }
        val routes = decision.routes.take(4).sortedBy { r -> if (r is ProxyRoute.Via && BadProxies.isBad(r.proxy.display)) 1 else 0 }
        var last: Exception? = null
        for (r in routes) {
            try {
                return TunnelResult(connectVia(r, host, port, timeoutMs), r)
            } catch (e: IOException) {
                if (r is ProxyRoute.Via) BadProxies.mark(r.proxy.display)
                last = e
                // an authentication failure is not fixed by another route to the same credentials
            }
        }
        throw last ?: ProxyException(ProxyException.Kind.UNREACHABLE, "No route to $host:$port")
    }

    fun connectVia(route: ProxyRoute, host: String, port: Int, timeoutMs: Int): Socket = when (route) {
        ProxyRoute.Direct -> Socket().also { s ->
            try { s.connect(InetSocketAddress(host, port), timeoutMs) } catch (e: IOException) { s.close(); throw e }
        }
        is ProxyRoute.Via -> {
            val p = route.proxy
            val s = Socket()
            try {
                try { s.connect(InetSocketAddress(p.host, p.port), timeoutMs) } catch (e: IOException) {
                    throw ProxyException(ProxyException.Kind.UNREACHABLE, "Cannot reach the proxy ${p.display}: ${e.message}", e)
                }
                s.soTimeout = timeoutMs
                when (p.kind) {
                    ProxyKind.HTTP -> httpConnect(s, p, host, port)
                    ProxyKind.SOCKS5 -> socks5(s, p, host, port)
                    ProxyKind.SOCKS4 -> socks4(s, p, host, port)
                }
                s.soTimeout = 0
                s
            } catch (e: SocketTimeoutException) {
                s.close(); throw ProxyException(ProxyException.Kind.UNREACHABLE, "The proxy ${p.display} did not answer in time", e)
            } catch (e: Exception) {
                s.close(); throw e
            }
        }
    }

    private fun hostPort(host: String, port: Int) = (if (':' in host && !host.startsWith("[")) "[$host]" else host) + ":$port"

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = i.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 8192) throw ProxyException(ProxyException.Kind.PROTOCOL, "The proxy sent an oversized response header")
        }
    }

    private fun httpConnect(s: Socket, p: ProxyEndpoint, host: String, port: Int) {
        val o = s.getOutputStream(); val i = s.getInputStream()
        val target = hostPort(host, port)
        val auth = if (p.user != null && p.password != null) "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString("${p.user}:${p.password}".toByteArray(Charsets.UTF_8)) + "\r\n" else ""
        o.write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n$auth\r\n".toByteArray(Charsets.ISO_8859_1)); o.flush()
        val status = readLine(i) ?: throw ProxyException(ProxyException.Kind.PROTOCOL, "The proxy ${p.display} closed the connection without answering CONNECT")
        var n = 0
        while (true) { val l = readLine(i) ?: break; if (l.isEmpty()) break; if (++n > 100) throw ProxyException(ProxyException.Kind.PROTOCOL, "Too many proxy response headers") }
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw ProxyException(ProxyException.Kind.PROTOCOL, "The proxy ${p.display} did not answer with HTTP: ${status.take(60)}")
        when (code) {
            in 200..299 -> return
            407 -> throw ProxyException(
                ProxyException.Kind.AUTH_REQUIRED,
                if (auth.isEmpty()) "Proxy authentication required (407) by ${p.display}: no credentials are configured"
                else "Proxy authentication required (407): ${p.display} rejected the configured credentials",
            )
            else -> throw ProxyException(ProxyException.Kind.REFUSED, "The proxy ${p.display} refused the tunnel to $target: $status")
        }
    }

    private fun isIpLiteral(h: String) = NoProxyMatcher.ipLiteral(h.trim('[', ']')) != null

    private fun socks5(s: Socket, p: ProxyEndpoint, host: String, port: Int) {
        val o = s.getOutputStream(); val i = s.getInputStream()
        val hasAuth = p.user != null && p.password != null
        o.write(if (hasAuth) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0)); o.flush()
        if (u8(i) != 5) throw ProxyException(ProxyException.Kind.PROTOCOL, "${p.display} is not a SOCKS5 server")
        when (val m = u8(i)) {
            0 -> Unit
            2 -> {
                if (!hasAuth) throw ProxyException(ProxyException.Kind.AUTH_REQUIRED, "Proxy authentication required: ${p.display} wants a user name and password")
                val u = p.user!!.toByteArray(Charsets.UTF_8); val pw = p.password!!.toByteArray(Charsets.UTF_8)
                if (u.size > 255 || pw.size > 255) throw ProxyException(ProxyException.Kind.AUTH_REQUIRED, "SOCKS5 credentials longer than 255 bytes")
                o.write(byteArrayOf(1, u.size.toByte()) + u + byteArrayOf(pw.size.toByte()) + pw); o.flush()
                u8(i); if (u8(i) != 0) throw ProxyException(ProxyException.Kind.AUTH_REQUIRED, "Proxy authentication required: ${p.display} rejected the configured credentials")
            }
            0xFF -> throw ProxyException(ProxyException.Kind.AUTH_REQUIRED, "Proxy authentication required: ${p.display} accepts none of our authentication methods")
            else -> throw ProxyException(ProxyException.Kind.PROTOCOL, "${p.display} chose an unsupported SOCKS5 method $m")
        }
        val req = java.io.ByteArrayOutputStream()
        req.write(byteArrayOf(5, 1, 0))
        val bare = host.trim('[', ']')
        val ip = NoProxyMatcher.ipLiteral(bare)
        when {
            ip != null -> { req.write(if (ip.size == 4) 1 else 4); req.write(ip) }
            p.remoteDns -> { val b = bare.toByteArray(Charsets.UTF_8); require(b.size <= 255) { "host name too long" }; req.write(3); req.write(b.size); req.write(b) }
            else -> {
                val a = try { InetAddress.getByName(bare).address } catch (e: IOException) { throw ProxyException(ProxyException.Kind.RESOLUTION, "Cannot resolve $bare locally", e) }
                req.write(if (a.size == 4) 1 else 4); req.write(a)
            }
        }
        req.write(port shr 8); req.write(port and 0xFF)
        o.write(req.toByteArray()); o.flush()
        if (u8(i) != 5) throw ProxyException(ProxyException.Kind.PROTOCOL, "Bad SOCKS5 reply from ${p.display}")
        val rep = u8(i); u8(i)
        val atyp = u8(i)
        when (atyp) { 1 -> skip(i, 4); 4 -> skip(i, 16); 3 -> skip(i, u8(i)); else -> throw ProxyException(ProxyException.Kind.PROTOCOL, "Bad SOCKS5 address type") }
        skip(i, 2)
        if (rep != 0) {
            val why = when (rep) { 1 -> "general failure"; 2 -> "connection not allowed by ruleset"; 3 -> "network unreachable"; 4 -> "host unreachable"; 5 -> "connection refused"; 6 -> "TTL expired"; 7 -> "command not supported"; 8 -> "address type not supported"; else -> "error $rep" }
            throw ProxyException(ProxyException.Kind.REFUSED, "The SOCKS5 proxy ${p.display} could not connect to ${hostPort(host, port)}: $why")
        }
    }

    private fun socks4(s: Socket, p: ProxyEndpoint, host: String, port: Int) {
        val o = s.getOutputStream(); val i = s.getInputStream()
        val bare = host.trim('[', ']')
        val ip = NoProxyMatcher.ipLiteral(bare)
        val req = java.io.ByteArrayOutputStream()
        req.write(byteArrayOf(4, 1, (port shr 8).toByte(), (port and 0xFF).toByte()))
        var name: ByteArray? = null
        when {
            ip != null && ip.size == 4 -> req.write(ip)
            ip != null -> throw ProxyException(ProxyException.Kind.PROTOCOL, "SOCKS4 cannot carry an IPv6 address")
            p.remoteDns -> { req.write(byteArrayOf(0, 0, 0, 1)); name = bare.toByteArray(Charsets.UTF_8) }
            else -> {
                val a = try { InetAddress.getAllByName(bare).firstOrNull { it.address.size == 4 }?.address } catch (e: IOException) { null }
                    ?: throw ProxyException(ProxyException.Kind.RESOLUTION, "Cannot resolve $bare to an IPv4 address locally (SOCKS4)")
                req.write(a)
            }
        }
        req.write((p.user ?: "").toByteArray(Charsets.UTF_8)); req.write(0)
        if (name != null) { req.write(name); req.write(0) }
        o.write(req.toByteArray()); o.flush()
        u8(i)
        val rep = u8(i); skip(i, 6)
        when (rep) {
            90 -> return
            91 -> throw ProxyException(ProxyException.Kind.REFUSED, "The SOCKS4 proxy ${p.display} rejected or failed the request")
            92, 93 -> throw ProxyException(ProxyException.Kind.AUTH_REQUIRED, "The SOCKS4 proxy ${p.display} rejected the user id")
            else -> throw ProxyException(ProxyException.Kind.PROTOCOL, "Bad SOCKS4 reply from ${p.display}")
        }
    }

    private fun u8(i: InputStream): Int = i.read().also { if (it < 0) throw ProxyException(ProxyException.Kind.PROTOCOL, "The proxy closed the connection during the handshake") }
    private fun skip(i: InputStream, n: Int) { repeat(n) { u8(i) } }
    @Suppress("unused") private fun OutputStream.unused() {}
}
