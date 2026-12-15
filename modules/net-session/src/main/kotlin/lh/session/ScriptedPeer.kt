package lh.session

import lh.model.NetTls
import lh.model.SessionSpec
import lh.net.Connection
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocket

/** A [Connection] over an accepted (server side) socket. `upgrade-tls` performs the SERVER side of the handshake with [serverTls]. */
class AcceptedConnection(private var socket: Socket, private val serverTls: SSLContext?) : Connection, Resettable {
    override fun reset() { runCatching { socket.setSoLinger(true, 0) }; runCatching { socket.close() } }
    override val transport: String get() = if (socket is SSLSocket) "tls" else "tcp"
    override val remote: String = socket.remoteSocketAddress.toString()
    override val datagram: Boolean = false
    override val local: String? = socket.localSocketAddress?.toString()
    override fun write(data: ByteArray, off: Int, len: Int) { socket.getOutputStream().apply { write(data, off, len); flush() } }
    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        socket.soTimeout = maxOf(1, timeoutMs)
        return try { socket.getInputStream().read(buf) } catch (e: SocketTimeoutException) { 0 }
    }
    override fun shutdownOutput() { runCatching { socket.shutdownOutput() } }
    override fun upgradeTls(tls: NetTls, serverName: String) {
        val ctx = serverTls ?: throw IllegalStateException("this peer has no TLS certificate configured")
        val ssl = ctx.socketFactory.createSocket(socket, null, socket.port, true) as SSLSocket
        ssl.useClientMode = false
        ssl.soTimeout = 10_000
        ssl.startHandshake()
        socket = ssl
    }
    override fun tlsSession(): SSLSession? = (socket as? SSLSocket)?.session
    override fun close() { runCatching { socket.close() } }
}

/** One UDP "conversation": replies go to whoever sent the last datagram. */
private class DatagramPeerConnection(private val socket: DatagramSocket) : Connection {
    @Volatile private var peer: SocketAddress? = null
    override val transport = "udp"
    override val remote: String get() = peer?.toString() ?: "(none yet)"
    override val datagram = true
    override val local: String? = socket.localSocketAddress?.toString()
    override fun write(data: ByteArray, off: Int, len: Int) {
        val to = peer ?: throw IllegalStateException("no datagram received yet: nobody to reply to")
        socket.send(DatagramPacket(data, off, len, to))
    }
    override fun read(buf: ByteArray, timeoutMs: Int): Int {
        socket.soTimeout = maxOf(1, timeoutMs)
        val p = DatagramPacket(buf, buf.size)
        return try { socket.receive(p); peer = p.socketAddress; p.length } catch (e: SocketTimeoutException) { 0 }
    }
    override fun shutdownOutput() {}
    override fun upgradeTls(tls: NetTls, serverName: String) = throw UnsupportedOperationException("TLS over UDP (DTLS) is not supported")
    override fun close() {} // the peer owns the socket
}

/**
 * Server role (FR-NEG stretch): a scripted peer on 127.0.0.1 that runs [spec] against every client. The same step language
 * as the client role, mirrored: `expect` what the client sends, `send` the replies, `branch`, `upgrade-tls` (server side of
 * STARTTLS, needs [tls]). TCP: one session per accepted connection (concurrent); UDP ([SessionSpec.transport] = udp): sessions
 * run one after another, each starting with the next datagram. Used by tests and usable as a mock of a custom protocol.
 */
class ScriptedPeer(
    private val spec: SessionSpec,
    private val tls: SSLContext? = null,
    port: Int = 0,
    bind: String = "127.0.0.1",
    /** Called (on the session's thread) with the client's address and the outcome of every finished session. */
    private val onFinished: ((String, SessionResult) -> Unit)? = null,
    /** Called when a client connects, before its session starts (the mock request log shows it as in progress). */
    private val onConnect: ((String) -> Unit)? = null,
) : Closeable {
    private val udp = spec.transport.equals("udp", true)
    private val server: ServerSocket? = if (udp) null else ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName(bind), port)) }
    private val datagrams: DatagramSocket? = if (udp) DatagramSocket(InetSocketAddress(InetAddress.getByName(bind), port)) else null
    private val open = CopyOnWriteArrayList<Closeable>()
    private val threads = CopyOnWriteArrayList<Thread>()
    @Volatile private var closed = false

    val port: Int = server?.localPort ?: datagrams!!.localPort
    /** Result of every finished session, in completion order. */
    val results = LinkedBlockingQueue<SessionResult>()

    private val listener = object : SessionListener { override fun cancelled() = closed }

    init {
        thread("lh-peer-accept-${this.port}") {
            if (udp) {
                val conn = DatagramPeerConnection(datagrams!!)
                // implicit TLS makes no sense here; each loop turn is one scripted conversation
                while (!closed) SessionInterpreter(spec, listener).runOn(conn).also { if (it.framesIn > 0) { results += it; onFinished?.invoke(conn.remote, it) } }
            } else {
                while (!closed) {
                    val s = try { server!!.accept() } catch (e: Exception) { break }
                    open += s
                    thread("lh-peer-${this.port}") {
                        try {
                            val conn = AcceptedConnection(s, tls)
                            onConnect?.invoke(conn.remote)
                            if (spec.transport.equals("tls", true)) conn.upgradeTls(spec.tls, "")
                            val result = SessionInterpreter(spec, listener).runOn(conn)
                            results += result
                            onFinished?.invoke(conn.remote, result)
                        } catch (e: Exception) { // a client that fails the implicit TLS handshake is not a session
                        } finally { runCatching { s.close() }; open -= s }
                    }
                }
            }
        }
    }

    private fun thread(name: String, body: () -> Unit) { threads += Thread(body, name).apply { isDaemon = true; start() } }

    /** Waits for the next finished session. */
    fun await(timeoutMs: Long = 10_000): SessionResult = results.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw IllegalStateException("no session finished within $timeoutMs ms")

    override fun close() {
        closed = true
        runCatching { server?.close() }
        runCatching { datagrams?.close() }
        open.forEach { runCatching { it.close() } }
        threads.forEach { runCatching { it.join(2_000) } }
    }
}
