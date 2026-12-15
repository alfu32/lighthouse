package lh.session

import lh.model.NetTls
import lh.model.SessionSpec
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.test.fail

/** Server side of one accepted connection, with the few primitives protocol fakes need. */
class Wire(private var socket: Socket, private val certs: HandshakeCertificates?) {
    /** Everything the client said, as text lines / notes, for assertions. */
    val seen = CopyOnWriteArrayList<String>()
    val tls: Boolean get() = socket is SSLSocket

    fun write(bytes: ByteArray) { socket.getOutputStream().apply { write(bytes); flush() } }
    fun say(text: String) = write(text.toByteArray())
    fun line(text: String) = say(text + "\r\n")

    fun readByte(): Int = socket.getInputStream().read()
    fun readN(n: Int): ByteArray {
        val b = socket.getInputStream().readNBytes(n)
        if (b.size < n) throw EOFException("wanted $n bytes, got ${b.size}")
        return b
    }

    /** Reads up to and excluding [end]. */
    fun readUntil(end: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val c = readByte()
            if (c < 0) throw EOFException("closed while waiting for delimiter; got '${out.toString(Charsets.ISO_8859_1)}'")
            out.write(c)
            val a = out.toByteArray()
            if (a.size >= end.size && a.copyOfRange(a.size - end.size, a.size).contentEquals(end)) return a.copyOfRange(0, a.size - end.size)
        }
    }
    fun readLine(): String = String(readUntil("\r\n".toByteArray())).also { seen += it }

    /** Server side of STARTTLS. */
    fun startTls() {
        val c = certs ?: error("fake server has no certificate")
        val ssl = c.sslSocketFactory().createSocket(socket, null, socket.port, true) as SSLSocket
        ssl.useClientMode = false
        ssl.startHandshake()
        socket = ssl
    }
    fun close() { runCatching { socket.close() } }
    fun shutdownOutput() { runCatching { socket.shutdownOutput() } }
}

/** One in-process fake server on 127.0.0.1; [handler] runs per connection. Errors in handlers are kept for [check]. */
class FakeServer(val tls: Tls? = null, private val implicitTls: Boolean = false, private val handler: (Wire) -> Unit) : Closeable {
    private val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0)) }
    val port: Int = server.localPort
    val errors = CopyOnWriteArrayList<Throwable>()
    val wires = CopyOnWriteArrayList<Wire>()
    private val done = java.util.concurrent.LinkedBlockingQueue<CountDownLatch>()
    private val open = CopyOnWriteArrayList<Socket>()
    private val accept = Thread({
        while (!server.isClosed) {
            val s = try { server.accept() } catch (e: Exception) { break }
            open += s
            val latch = CountDownLatch(1); done += latch
            Thread({
                val w = Wire(s, tls?.server)
                wires += w
                try { if (implicitTls) w.startTls(); handler(w) } catch (e: Throwable) { errors += e } finally { w.close(); latch.countDown() }
            }, "fake-conn-$port").apply { isDaemon = true; start() }
        }
    }, "fake-accept-$port").apply { isDaemon = true; start() }

    /** Waits until [connections] more connections were accepted and their handlers finished; rethrows the first handler failure. */
    fun check(connections: Int = 1) {
        repeat(connections) {
            val latch = done.poll(10, TimeUnit.SECONDS) ?: fail("fake server: no connection was accepted")
            if (!latch.await(10, TimeUnit.SECONDS)) fail("fake server handler still running")
        }
        errors.firstOrNull()?.let { throw AssertionError("fake server handler failed: $it", it) }
    }
    val seen: List<String> get() = wires.flatMap { it.seen }

    override fun close() { runCatching { server.close() }; open.forEach { runCatching { it.close() } }; accept.join(2000) }
}

/** UDP fake: [reply] maps each datagram to an answer (null = stay silent). */
class FakeUdp(private val reply: (ByteArray, Int) -> ByteArray?) : Closeable {
    private val socket = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
    val port: Int = socket.localPort
    val received = CopyOnWriteArrayList<ByteArray>()
    val got = CountDownLatch(1)
    private val thread = Thread({
        val buf = ByteArray(65536)
        while (!socket.isClosed) {
            val p = DatagramPacket(buf, buf.size)
            try { socket.receive(p) } catch (e: Exception) { break }
            val data = p.data.copyOfRange(0, p.length)
            received += data
            val n = received.size
            got.countDown()
            reply(data, n)?.let { socket.send(DatagramPacket(it, it.size, p.socketAddress)) }
        }
    }, "fake-udp-$port").apply { isDaemon = true; start() }
    override fun close() { socket.close(); thread.join(2000) }
}

/** A throwaway CA-less server certificate for 127.0.0.1/localhost plus the PEM file clients trust. */
class Tls(dir: Path) {
    private val held: HeldCertificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").addSubjectAlternativeName("127.0.0.1").build()
    val server: HandshakeCertificates = HandshakeCertificates.Builder().heldCertificate(held).build()
    val pem: Path = dir.resolve("server.pem").also { Files.writeString(it, held.certificatePem()) }
    val trust: NetTls get() = NetTls(caCertPem = listOf(pem.toString()))
}

class Recorder : SessionListener {
    val tests = CopyOnWriteArrayList<Triple<String, Boolean, String?>>()
    val logs = CopyOnWriteArrayList<String>()
    val states = CopyOnWriteArrayList<String>()
    override fun onTest(name: String, passed: Boolean, message: String?) { tests += Triple(name, passed, message) }
    override fun onLog(level: String, text: String) { logs += "$level: $text" }
    override fun onState(state: String) { states += state }
}

fun runLibrary(id: String, port: Int, with: Map<String, String> = emptyMap(), tls: NetTls = NetTls(), transport: String = "", listener: SessionListener = Recorder(), edit: (SessionSpec) -> SessionSpec = { it }): SessionResult =
    SessionInterpreter(ProtocolLibrary.resolve(edit(SessionSpec(library = id, host = "127.0.0.1", port = port.toString(), with = with, tls = tls, transport = transport, stepTimeoutMs = 5000))), listener).run()

fun SessionResult.mustPass(): SessionResult { if (!ok) fail("session failed: $error\n${transcript.render()}"); return this }
fun hex(s: String): ByteArray = lh.net.ByteCodec.hexToBytes(s)
