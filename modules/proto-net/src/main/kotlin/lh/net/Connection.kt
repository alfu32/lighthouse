package lh.net

import lh.model.NetSpec
import lh.model.NetTls
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.Paths
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Transport abstraction (03 §5.3.1 layer 1). Blocking; one reader and one writer at a time.
 * TCP can be upgraded in place to TLS ([upgradeTls], STARTTLS style); UDP delivers one datagram per [read].
 */
interface Connection : Closeable {
    val transport: String
    val remote: String
    val datagram: Boolean

    /** Local address as "ip:port", when known. */
    val local: String?

    fun write(data: ByteArray, off: Int = 0, len: Int = data.size - off)

    /** Waits up to [timeoutMs] (>= 1). Returns bytes read (>0), 0 on timeout, -1 at end of stream. */
    fun read(buf: ByteArray, timeoutMs: Int): Int

    /** Half close (TCP FIN). No-op for UDP. */
    fun shutdownOutput()

    /** Starts a TLS client handshake on the existing TCP connection. [serverName] is used for SNI and host verification. */
    fun upgradeTls(tls: NetTls, serverName: String)
}

object Connections {
    data class Opened(val connection: Connection, val dnsMs: Long, val connectMs: Long, val tlsMs: Long)

    /** Opens the transport described by [spec] ("tcp", "tls" or "udp"), performing the TLS handshake for "tls". */
    fun open(spec: NetSpec): Opened {
        val t0 = System.nanoTime()
        val addrs = resolve(spec.host, spec.ipVersion, spec.proxy != null)
        val dnsMs = ms(t0)
        return when (spec.transport.lowercase()) {
            "tcp", "tls" -> {
                val t1 = System.nanoTime()
                val conn = TcpConnection.connect(spec, addrs)
                val connectMs = ms(t1)
                var tlsMs = 0L
                if (spec.transport.equals("tls", true)) {
                    val t2 = System.nanoTime()
                    try { conn.upgradeTls(spec.tls, spec.tls.sni ?: spec.host) } catch (e: Throwable) { runCatching { conn.close() }; throw e }
                    tlsMs = ms(t2)
                }
                Opened(conn, dnsMs, connectMs, tlsMs)
            }
            "udp" -> Opened(UdpConnection.open(spec, addrs.first()), dnsMs, 0, 0)
            else -> throw IllegalArgumentException("unknown transport '${spec.transport}' (tcp, tls, udp)")
        }
    }

    internal fun resolve(host: String, ipVersion: String, viaProxy: Boolean): List<InetAddress> {
        if (viaProxy) return listOf(InetAddress.getByAddress(host, byteArrayOf(0, 0, 0, 0))) // resolved by the proxy
        val all = try { InetAddress.getAllByName(host).toList() } catch (e: java.net.UnknownHostException) { throw NetException("cannot resolve host '$host'", e) }
        val filtered = when (ipVersion.lowercase()) {
            "any", "" -> all
            "4" -> all.filterIsInstance<Inet4Address>()
            "6" -> all.filterIsInstance<Inet6Address>()
            else -> throw IllegalArgumentException("ipVersion must be any, 4 or 6")
        }
        if (filtered.isEmpty()) throw NetException("host '$host' has no IPv$ipVersion address")
        return filtered
    }

    internal fun ms(sinceNanos: Long) = (System.nanoTime() - sinceNanos) / 1_000_000
}

internal class TcpConnection private constructor(private var socket: Socket, override val remote: String, override val transport: String = "tcp") : Connection {
    private var input: InputStream = socket.getInputStream()
    private var output: OutputStream = socket.getOutputStream()
    override val datagram get() = false
    override val local: String? get() = socket.localSocketAddress?.toString()?.removePrefix("/")

    override fun write(data: ByteArray, off: Int, len: Int) {
        try { output.write(data, off, len); output.flush() } catch (e: IOException) { throw NetException("write failed: ${e.message}", e) }
    }

    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        socket.soTimeout = maxOf(1, timeoutMs)
        return try { input.read(buf) } catch (_: SocketTimeoutException) { 0 }
    }

    override fun shutdownOutput() { runCatching { socket.shutdownOutput() } }

    override fun upgradeTls(tls: NetTls, serverName: String) {
        check(socket !is SSLSocket) { "already TLS" }
        val ctx = TlsSupport.context(tls)
        val ssl = ctx.socketFactory.createSocket(socket, serverName, socket.port, true) as SSLSocket
        TlsSupport.configure(ssl, tls, serverName)
        ssl.soTimeout = 10_000
        try { ssl.startHandshake() } catch (e: IOException) { runCatching { ssl.close() }; throw NetException("TLS handshake with $serverName failed: ${e.message}", e) }
        socket = ssl; input = ssl.inputStream; output = ssl.outputStream
    }

    override fun close() { runCatching { socket.close() } }

    companion object {
        fun connect(spec: NetSpec, addrs: List<InetAddress>): TcpConnection {
            var last: Exception? = null
            val proxy = spec.proxy?.let { parseProxy(it) }
            for (addr in addrs) {
                val s = if (proxy?.type() == Proxy.Type.SOCKS) Socket(proxy) else Socket()
                try {
                    s.tcpNoDelay = spec.tcpNoDelay
                    s.keepAlive = spec.keepAlive
                    spec.receiveBufferSize?.let { s.receiveBufferSize = it }
                    spec.sendBufferSize?.let { s.sendBufferSize = it }
                    if (spec.localHost != null || spec.localPort != 0) {
                        s.bind(InetSocketAddress(spec.localHost?.let { InetAddress.getByName(it) }, spec.localPort))
                    }
                    when {
                        proxy == null -> s.connect(InetSocketAddress(addr, spec.port), spec.connectTimeoutMs.toInt())
                        proxy.type() == Proxy.Type.SOCKS -> s.connect(InetSocketAddress.createUnresolved(spec.host, spec.port), spec.connectTimeoutMs.toInt())
                        else -> {
                            s.connect(proxy.address(), spec.connectTimeoutMs.toInt())
                            httpConnect(s, spec.host, spec.port, spec.connectTimeoutMs.toInt())
                        }
                    }
                    val remote = if (proxy == null) "${addr.hostAddress}:${spec.port}" else "${spec.host}:${spec.port} via ${spec.proxy}"
                    return TcpConnection(s, remote)
                } catch (e: IOException) {
                    runCatching { s.close() }
                    last = e
                }
            }
            throw NetException("connect to ${spec.host}:${spec.port} failed: ${last?.message}", last)
        }

        private fun parseProxy(p: String): Proxy {
            val u = java.net.URI(p)
            require(u.host != null && u.port > 0) { "proxy must look like socks5://host:port or http://host:port" }
            val type = when (u.scheme?.lowercase()) {
                "socks5", "socks" -> Proxy.Type.SOCKS
                "http" -> Proxy.Type.HTTP
                else -> throw IllegalArgumentException("proxy scheme must be socks5 or http")
            }
            return Proxy(type, InetSocketAddress(u.host, u.port))
        }

        private fun httpConnect(s: Socket, host: String, port: Int, timeoutMs: Int) {
            s.soTimeout = timeoutMs
            val target = if (':' in host) "[$host]:$port" else "$host:$port"
            s.getOutputStream().write("CONNECT $target HTTP/1.1\r\nHost: $target\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            s.getOutputStream().flush()
            val head = StringBuilder()
            val ins = s.getInputStream()
            while (!head.endsWith("\r\n\r\n")) {
                val b = ins.read()
                if (b < 0) throw IOException("proxy closed the connection during CONNECT")
                head.append(b.toChar())
                if (head.length > 16_384) throw IOException("proxy CONNECT response too large")
            }
            val status = head.lineSequence().first()
            if (!Regex("HTTP/1\\.[01] 2\\d\\d.*").matches(status)) throw IOException("proxy refused CONNECT: $status")
        }
    }
}

internal class UdpConnection(
    private val socket: DatagramSocket,
    private val target: InetSocketAddress,
    private val groupAddr: InetAddress?,
    private val groupIface: NetworkInterface?,
    private val filterHost: InetAddress?,
    private val filterPort: Int,
) : Connection {
    override val transport get() = "udp"
    override val remote get() = "${target.address.hostAddress}:${target.port}"
    override val datagram get() = true
    override val local: String? get() = "${socket.localAddress?.hostAddress}:${socket.localPort}"

    override fun write(data: ByteArray, off: Int, len: Int) {
        try {
            socket.send(if (socket.isConnected) DatagramPacket(data, off, len) else DatagramPacket(data, off, len, target))
        } catch (e: IOException) { throw NetException("send failed: ${e.message}", e) }
    }

    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        val deadline = System.nanoTime() + timeoutMs.coerceAtLeast(1) * 1_000_000L
        while (true) {
            val left = (deadline - System.nanoTime()) / 1_000_000
            if (left <= 0) return 0
            socket.soTimeout = left.toInt().coerceAtLeast(1)
            val p = DatagramPacket(buf, buf.size)
            try {
                socket.receive(p)
            } catch (_: SocketTimeoutException) { return 0 }
            catch (e: java.net.PortUnreachableException) { throw NetException("port unreachable (ICMP) at $remote", e) }
            if (filterHost != null && p.address != filterHost) continue
            if (filterPort > 0 && p.port != filterPort) continue
            if (p.length == 0) continue // empty datagrams carry nothing to show; skipped
            return p.length
        }
    }

    override fun shutdownOutput() {}
    override fun upgradeTls(tls: NetTls, serverName: String) = throw UnsupportedOperationException("TLS over UDP (DTLS) is not supported")

    override fun close() {
        if (groupAddr != null && socket is MulticastSocket) runCatching { socket.leaveGroup(InetSocketAddress(groupAddr, 0), groupIface) }
        runCatching { socket.close() }
    }

    companion object {
        /** "host", "host:port" or "[v6]:port". */
        internal fun parseSourceFilter(f: String): Pair<InetAddress, Int> {
            val m = Regex("^\\[(.+)]:(\\d+)$|^([^:]+):(\\d+)$").find(f)
            return if (m != null) InetAddress.getByName(m.groupValues[1].ifEmpty { m.groupValues[3] }) to (m.groupValues[2].ifEmpty { m.groupValues[4] }).toInt()
            else InetAddress.getByName(f) to 0
        }

        fun open(spec: NetSpec, addr: InetAddress): UdpConnection {
            val u = spec.udp
            val localAddr = spec.localHost?.let { InetAddress.getByName(it) }
            val group = u.multicastGroup?.let { InetAddress.getByName(it) }
            val iface = u.multicastInterface?.let { NetworkInterface.getByName(it) ?: runCatching { NetworkInterface.getByInetAddress(InetAddress.getByName(it)) }.getOrNull() ?: throw NetException("unknown multicast interface '$it'") }
            val filter = u.sourceFilter?.let(::parseSourceFilter)
            try {
                val sock: DatagramSocket
                if (group != null) {
                    val ms = MulticastSocket(null)
                    ms.reuseAddress = true
                    // Default to the group's port so datagrams sent to the group are received.
                    ms.bind(InetSocketAddress(localAddr, if (spec.localPort != 0) spec.localPort else spec.port))
                    u.ttl?.let { ms.timeToLive = it }
                    iface?.let { ms.networkInterface = it }
                    ms.joinGroup(InetSocketAddress(group, spec.port), iface)
                    sock = ms
                } else {
                    sock = DatagramSocket(null)
                    sock.reuseAddress = false
                    sock.bind(InetSocketAddress(localAddr, spec.localPort))
                    if (u.broadcast) sock.broadcast = true
                }
                spec.receiveBufferSize?.let { sock.receiveBufferSize = it }
                spec.sendBufferSize?.let { sock.sendBufferSize = it }
                val target = InetSocketAddress(group ?: addr, spec.port)
                // Connected UDP sockets filter the source for us and surface ICMP port-unreachable; not for multicast/broadcast.
                if (group == null && !u.broadcast && !addr.isAnyLocalAddress) {
                    sock.connect(target)
                }
                return UdpConnection(sock, target, group, iface, filter?.first, filter?.second ?: 0)
            } catch (e: IOException) {
                throw NetException("cannot open UDP socket: ${e.message}", e)
            }
        }
    }
}

internal object TlsSupport {
    fun context(tls: NetTls): SSLContext {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(trustManager(tls)), null)
        return ctx
    }

    fun configure(ssl: SSLSocket, tls: NetTls, serverName: String) {
        val p = ssl.sslParameters
        // SNI is never sent for IP literals (RFC 6066).
        if (!isIpLiteral(serverName)) p.serverNames = listOf(SNIHostName(serverName))
        if (tls.verify) p.endpointIdentificationAlgorithm = "HTTPS"
        if (tls.alpn.isNotEmpty()) p.applicationProtocols = tls.alpn.toTypedArray()
        tls.protocols?.let { p.protocols = it.toTypedArray() }
        tls.cipherSuites?.let { p.cipherSuites = it.toTypedArray() }
        ssl.sslParameters = p
        ssl.useClientMode = true
    }

    fun isIpLiteral(h: String) = ':' in h || Regex("\\d{1,3}(\\.\\d{1,3}){3}").matches(h)

    private fun trustManager(tls: NetTls): X509TrustManager {
        if (!tls.verify) return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val system = systemTrust(null)
        if (tls.caCertPem.isEmpty()) return system
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
        val cf = CertificateFactory.getInstance("X.509")
        var n = 0
        for (path in tls.caCertPem) {
            Files.newInputStream(Paths.get(path)).use { ins -> cf.generateCertificates(ins).forEach { ks.setCertificateEntry("lh-ca-${n++}", it) } }
        }
        require(n > 0) { "no certificates found in ${tls.caCertPem}" }
        val custom = systemTrust(ks)
        return object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                try { custom.checkServerTrusted(chain, authType) } catch (e: java.security.cert.CertificateException) { system.checkServerTrusted(chain, authType) }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + custom.acceptedIssuers
        }
    }

    private fun systemTrust(ks: KeyStore?): X509TrustManager {
        val f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        f.init(ks)
        return f.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}
