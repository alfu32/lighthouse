package lh.tls

import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/** Certificates made on the fly; every server in these tests listens on 127.0.0.1. */
object TestCerts {
    val ca: HeldCertificate = HeldCertificate.Builder().certificateAuthority(1).commonName("Lighthouse Test CA").build()
    val otherCa: HeldCertificate = HeldCertificate.Builder().certificateAuthority(1).commonName("Some Other CA").build()

    fun selfSigned(cn: String = "self-signed.test"): HeldCertificate =
        HeldCertificate.Builder().commonName(cn).addSubjectAlternativeName("127.0.0.1").build()

    fun signed(by: HeldCertificate = ca, san: String = "127.0.0.1", cn: String = "leaf.test"): HeldCertificate =
        HeldCertificate.Builder().commonName(cn).addSubjectAlternativeName(san).signedBy(by).build()

    fun expired(by: HeldCertificate? = ca): HeldCertificate {
        val now = System.currentTimeMillis()
        val b = HeldCertificate.Builder().commonName("expired.test").addSubjectAlternativeName("127.0.0.1")
            .validityInterval(now - TimeUnit.DAYS.toMillis(30), now - TimeUnit.DAYS.toMillis(1))
        if (by != null) b.signedBy(by)
        return b.build()
    }

    fun notYetValid(): HeldCertificate {
        val now = System.currentTimeMillis()
        return HeldCertificate.Builder().commonName("future.test").addSubjectAlternativeName("127.0.0.1").signedBy(ca)
            .validityInterval(now + TimeUnit.DAYS.toMillis(1), now + TimeUnit.DAYS.toMillis(30)).build()
    }

    fun pemFile(dir: Path, name: String, cert: HeldCertificate): Path =
        dir.resolve(name).also { Files.writeString(it, cert.certificatePem()) }
}

/** A TLS server on 127.0.0.1 that completes handshakes and answers one line per connection. */
class TlsTestServer(leaf: HeldCertificate, vararg intermediates: HeldCertificate) : AutoCloseable {
    private val server: SSLServerSocket
    private val open = CopyOnWriteArrayList<SSLSocket>()
    private val thread: Thread
    val port: Int get() = server.localPort

    init {
        val hc = HandshakeCertificates.Builder().heldCertificate(leaf, *intermediates.map { it.certificate }.toTypedArray()).build()
        server = hc.sslContext().serverSocketFactory.createServerSocket(0, 50, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
        thread = Thread {
            while (!server.isClosed) {
                val s = try { server.accept() as SSLSocket } catch (_: Exception) { break }
                open += s
                Thread {
                    try {
                        s.soTimeout = 5000
                        s.startHandshake()
                        s.outputStream.write("hello\n".toByteArray()); s.outputStream.flush()
                        s.inputStream.read()
                    } catch (_: Exception) {
                    } finally { runCatching { s.close() }; open.remove(s) }
                }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; start() }
    }

    override fun close() {
        runCatching { (server as ServerSocket).close() }
        open.forEach { runCatching { it.close() } }
        thread.join(2000)
    }
}
