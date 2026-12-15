package lh.net

import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread

/** Everything binds 127.0.0.1 (not "localhost": CI resolves that to ::1). */
const val LOOP = "127.0.0.1"

/**
 * Scriptable in-process TCP server. [handler] runs per connection on its own thread.
 * [tls] makes it a TLS server using the given certificate (which must carry a 127.0.0.1 SAN).
 */
class TcpServer(tls: HeldCertificate? = null, private val handler: (Socket) -> Unit) : Closeable {
    private val server: ServerSocket = if (tls == null) {
        ServerSocket(0, 50, InetAddress.getByName(LOOP))
    } else {
        val hc = HandshakeCertificates.Builder().heldCertificate(tls).build()
        hc.sslContext().serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName(LOOP))
    }
    val port get() = server.localPort
    @Volatile private var closed = false
    val accepted = java.util.concurrent.atomic.AtomicInteger()

    init {
        thread(isDaemon = true, name = "test-tcp-server") {
            while (!closed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                accepted.incrementAndGet()
                thread(isDaemon = true) { try { handler(s) } catch (_: Exception) {} finally { runCatching { s.close() } } }
            }
        }
    }

    override fun close() { closed = true; runCatching { server.close() } }

    companion object {
        /** Echoes every received chunk straight back until the client closes. */
        fun echo(tls: HeldCertificate? = null) = TcpServer(tls) { s ->
            val ins = s.getInputStream(); val outs = s.getOutputStream(); val b = ByteArray(4096)
            while (true) { val n = ins.read(b); if (n < 0) break; outs.write(b, 0, n); outs.flush() }
        }
    }
}

class UdpEchoServer(private val reply: (ByteArray) -> List<ByteArray> = { listOf(it) }) : Closeable {
    private val sock = DatagramSocket(0, InetAddress.getByName(LOOP))
    val port get() = sock.localPort
    @Volatile private var closed = false

    init {
        thread(isDaemon = true, name = "test-udp-server") {
            val buf = ByteArray(65535)
            while (!closed) {
                val p = DatagramPacket(buf, buf.size)
                try { sock.receive(p) } catch (_: Exception) { break }
                val data = p.data.copyOfRange(p.offset, p.offset + p.length)
                for (r in reply(data)) sock.send(DatagramPacket(r, r.size, p.address, p.port))
            }
        }
    }

    override fun close() { closed = true; sock.close() }
}

fun selfSigned(): HeldCertificate = HeldCertificate.Builder().commonName("lh-test").addSubjectAlternativeName(LOOP).build()

fun writePem(dir: Path, name: String, cert: HeldCertificate): Path = Files.writeString(dir.resolve(name), cert.certificatePem())
