package lh.session

import lh.model.Request
import lh.model.SessionSpec
import lh.model.SessionState
import lh.model.SessionStep
import lh.net.ByteCodec
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One recorded chunk of the conversation, as seen on the relay. */
class RecordedChunk(val fromClient: Boolean, val bytes: ByteArray, val atMs: Long)

/**
 * Record to session: a plain TCP relay between a local port and `[targetHost]:[targetPort]` that records both directions
 * of the first connection and turns them into a session definition ([toSpec]). A TLS handshake is detected and passed
 * through unparsed (the bytes are encrypted, so nothing is recorded for it; [tlsDetected]). Further connections are relayed
 * but not recorded. The relay stops after [maxConnections] connections have closed, or on [close].
 */
class SessionRecorder(
    private val targetHost: String,
    private val targetPort: Int,
    listenHost: String = "127.0.0.1",
    listenPort: Int = 0,
    private val maxConnections: Int = 1,
    private val connectTimeoutMs: Int = 10_000,
    /** Live view for the designer: called for every chunk of the recorded connection. */
    private val onChunk: ((RecordedChunk) -> Unit)? = null,
) : Closeable {
    private val server = ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(InetAddress.getByName(listenHost), listenPort)) }
    val port: Int = server.localPort
    private val started = System.nanoTime()
    private val chunks = CopyOnWriteArrayList<RecordedChunk>()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val accepted = AtomicInteger()
    private val finished = AtomicInteger()
    private val doneLatch = CountDownLatch(1)
    @Volatile private var closed = false
    @Volatile var tlsDetected = false; private set
    @Volatile var error: String? = null; private set
    var encryptedBytes = 0L; private set

    val recorded: List<RecordedChunk> get() = chunks.toList()
    val connections: Int get() = accepted.get()

    private val acceptor = Thread({
        while (!closed) {
            val client = try { server.accept() } catch (e: IOException) { break }
            val n = accepted.incrementAndGet()
            sockets += client
            Thread({ relay(client, record = n == 1) }, "lh-record-$port-$n").apply { isDaemon = true; start() }
        }
    }, "lh-record-accept-$port").apply { isDaemon = true; start() }

    private fun relay(client: Socket, record: Boolean) {
        val upstream = Socket()
        try {
            upstream.connect(InetSocketAddress(targetHost, targetPort), connectTimeoutMs)
            sockets += upstream
        } catch (e: IOException) {
            error = "cannot connect to $targetHost:$targetPort: ${e.message}"
            runCatching { client.close() }
            end(); return
        }
        val up = Thread({ pump(client, upstream, true, record) }, "lh-record-up-$port").apply { isDaemon = true; start() }
        pump(upstream, client, false, record)
        up.join(2_000)
        runCatching { client.close() }; runCatching { upstream.close() }
        end()
    }

    private fun end() { if (finished.incrementAndGet() >= maxConnections) doneLatch.countDown() }

    /** Copies [from] to [to] until [from] ends, then half-closes [to] so the other direction can finish. */
    private fun pump(from: Socket, to: Socket, fromClient: Boolean, record: Boolean) {
        val buf = ByteArray(16_384)
        var first = true
        try {
            val input = from.getInputStream(); val output = to.getOutputStream()
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (record) {
                    if (first && fromClient && n >= 3 && buf[0].toInt() == 0x16 && buf[1].toInt() == 3) tlsDetected = true
                    first = false
                    if (tlsDetected) synchronized(this) { encryptedBytes += n }
                    else {
                        val c = RecordedChunk(fromClient, buf.copyOf(n), (System.nanoTime() - started) / 1_000_000)
                        chunks += c; onChunk?.invoke(c)
                    }
                }
                output.write(buf, 0, n); output.flush()
            }
        } catch (_: IOException) {
        } finally {
            runCatching { to.shutdownOutput() }
        }
    }

    /** Waits until [maxConnections] connections have closed. */
    fun await(timeoutMs: Long): Boolean = doneLatch.await(timeoutMs, TimeUnit.MILLISECONDS)

    override fun close() {
        closed = true
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        doneLatch.countDown()
        acceptor.join(2_000)
    }

    /** The recorded conversation as a client session: `send` for what the client sent, `expect` for what the server answered. */
    fun toSpec(host: String = targetHost, port: Int = targetPort): SessionSpec = fromChunks(chunks.toList(), host, port)

    fun toRequest(name: String, host: String = targetHost, port: Int = targetPort): Request = Request(
        name = name, protocol = "session", session = toSpec(host, port),
        docs = buildString {
            append("Recorded by Lighthouse from $host:$port. Each server reply is matched by its first bytes; tighten or loosen the expect steps as needed.")
            if (tlsDetected) append(" The connection used TLS, which the relay passes through unparsed ($encryptedBytes encrypted byte(s)): set the transport to tls and record against a plain-text port, or script the steps by hand.")
        },
    )

    companion object {
        private fun printable(b: ByteArray): Boolean = b.isNotEmpty() && b.all { val v = it.toInt() and 0xFF; v in 0x20..0x7e || v == 9 || v == 10 || v == 13 }

        /** Text payload escapes: backslash, control characters and `${` (which would start a session variable). */
        internal fun escapeText(s: String): String = buildString {
            for ((i, c) in s.withIndex()) when {
                c == '\\' -> append("\\\\"); c == '\r' -> append("\\r"); c == '\n' -> append("\\n"); c == '\t' -> append("\\t")
                c == '$' && i + 1 < s.length && s[i + 1] == '{' -> append("$$")
                else -> append(c)
            }
        }

        /**
         * Merges consecutive chunks of one direction, then writes the steps. When every server message is text made of whole
         * lines, framing is `line` and each line becomes an `expect ... startsWith`; otherwise framing stays `none` and each
         * message an `expect` with a `hex` prefix pattern.
         */
        fun fromChunks(chunks: List<RecordedChunk>, host: String, port: Int): SessionSpec {
            val messages = ArrayList<Pair<Boolean, ByteArray>>()
            for (c in chunks) {
                val last = messages.lastOrNull()
                if (last != null && last.first == c.fromClient) messages[messages.size - 1] = last.first to last.second + c.bytes else messages += c.fromClient to c.bytes
            }
            val serverMessages = messages.filter { !it.first }.map { it.second }
            val lineMode = serverMessages.isNotEmpty() && serverMessages.all { printable(it) && it.last().toInt() == 10 }
            val steps = ArrayList<SessionStep>()
            var n = 0
            for ((fromClient, bytes) in messages) {
                n++
                if (fromClient) {
                    steps += if (printable(bytes)) SessionStep(op = "send", name = "send #$n", payload = escapeText(String(bytes, Charsets.US_ASCII)))
                    else SessionStep(op = "send", name = "send #$n", encoding = "hex", payload = ByteCodec.bytesToHex(bytes))
                } else if (lineMode) {
                    for (line in String(bytes, Charsets.US_ASCII).split("\n").dropLast(1)) {
                        val text = line.trimEnd('\r')
                        steps += if (text.isEmpty()) SessionStep(op = "expect", name = "expect #$n (empty line)", equals = "") else SessionStep(op = "expect", name = "expect #$n", startsWith = escapeText(text.take(60)))
                    }
                } else steps += SessionStep(op = "expect", name = "expect #$n", hex = ByteCodec.bytesToHex(bytes.copyOf(minOf(bytes.size, 16))))
            }
            return SessionSpec(host = host, port = port.toString(), framing = if (lineMode) "line" else null, states = listOf(SessionState("recorded", steps = steps)))
        }
    }
}
