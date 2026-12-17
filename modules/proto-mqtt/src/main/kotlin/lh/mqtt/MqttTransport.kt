package lh.mqtt

import lh.model.KeyValue
import lh.model.TlsPolicy
import lh.tls.OkHttpTls
import lh.tls.TlsTrust
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import javax.net.ssl.SSLSocket

/** Where an MQTT URL points. [scheme] is normalised to `mqtt`, `mqtts`, `ws` or `wss`. */
data class MqttEndpoint(val scheme: String, val host: String, val port: Int, val path: String) {
    val tls: Boolean get() = scheme == "mqtts" || scheme == "wss"
    val webSocket: Boolean get() = scheme == "ws" || scheme == "wss"

    companion object {
        /** @throws IllegalArgumentException with a user-facing message */
        fun parse(url: String): MqttEndpoint {
            val u = try { URI(url.trim()) } catch (e: Exception) { throw IllegalArgumentException("invalid MQTT url '$url'") }
            val scheme = when (u.scheme?.lowercase()) {
                "mqtt", "tcp" -> "mqtt"
                "mqtts", "ssl", "tls" -> "mqtts"
                "ws" -> "ws"
                "wss" -> "wss"
                null -> throw IllegalArgumentException("MQTT url needs a scheme (mqtt://, mqtts://, ws:// or wss://): '$url'")
                else -> throw IllegalArgumentException("unsupported MQTT url scheme '${u.scheme}' (use mqtt, mqtts, ws or wss)")
            }
            val host = u.host?.removeSurrounding("[", "]")?.takeIf { it.isNotEmpty() } ?: throw IllegalArgumentException("MQTT url has no host: '$url'")
            val port = if (u.port > 0) u.port else when (scheme) { "mqtt" -> 1883; "mqtts" -> 8883; "ws" -> 80; else -> 443 }
            val path = (u.rawPath?.takeIf { it.isNotEmpty() } ?: if (scheme.startsWith("ws")) "/mqtt" else "") + (u.rawQuery?.let { "?$it" } ?: "")
            return MqttEndpoint(scheme, host, port, path)
        }
    }
}

/** A connected byte stream to the broker. */
interface MqttTransport : AutoCloseable {
    val input: InputStream
    val output: OutputStream
    override fun close()

    companion object {
        fun open(ep: MqttEndpoint, policy: TlsPolicy, connectTimeoutMs: Long, headers: List<KeyValue> = emptyList()): MqttTransport =
            if (ep.webSocket) WsTransport.open(ep, policy, connectTimeoutMs, headers) else SocketTransport.open(ep, policy, connectTimeoutMs)
    }
}

internal class SocketTransport(private val socket: Socket) : MqttTransport {
    override val input: InputStream = socket.getInputStream().buffered()
    override val output: OutputStream = socket.getOutputStream().buffered()
    override fun close() { runCatching { socket.close() } }

    companion object {
        fun open(ep: MqttEndpoint, policy: TlsPolicy, connectTimeoutMs: Long): SocketTransport {
            val timeout = connectTimeoutMs.coerceIn(1, Int.MAX_VALUE.toLong()).toInt()
            // direct or through the configured proxy (HTTP CONNECT / SOCKS); TLS to the broker is done on top of the tunnel
            val plain = lh.net.ProxyTunnel.connect(lh.net.ProxyContext.resolver, if (ep.tls) "mqtts" else "mqtt", ep.host, ep.port, timeout).socket
            try {
                plain.tcpNoDelay = true
                if (!ep.tls) return SocketTransport(plain)
                val ctx = TlsTrust.cached(policy)
                val ssl = ctx.socketFactory.createSocket(plain, ep.host, ep.port, true) as SSLSocket
                ctx.applyTo(ssl)
                ssl.soTimeout = timeout
                ssl.startHandshake()
                ssl.soTimeout = 0
                return SocketTransport(ssl)
            } catch (e: Exception) { runCatching { plain.close() }; throw e }
        }
    }
}

/** Blocking stream over chunks handed in by another thread. */
internal class QueueInputStream : InputStream() {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private var current: ByteArray = EMPTY
    private var pos = 0
    @Volatile private var failure: Throwable? = null
    @Volatile private var ended = false

    fun offer(bytes: ByteArray) { if (bytes.isNotEmpty()) queue.put(bytes) }
    fun end(error: Throwable? = null) { failure = error; ended = true; queue.put(EOF) }

    private fun fill(): Boolean {
        while (pos >= current.size) {
            if (ended && queue.isEmpty()) { failure?.let { throw IOException(it.message ?: "connection failed", it) }; return false }
            val next = queue.take()
            if (next === EOF) { queue.put(EOF); failure?.let { throw IOException(it.message ?: "connection failed", it) }; return false }
            current = next; pos = 0
        }
        return true
    }
    override fun read(): Int = if (fill()) current[pos++].toInt() and 0xFF else -1
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, current.size - pos)
        System.arraycopy(current, pos, b, off, n); pos += n
        return n
    }
    private companion object { val EMPTY = ByteArray(0); val EOF = ByteArray(0) }
}

/** MQTT over WebSocket: binary frames, subprotocol `mqtt`. One frame is sent per flush. */
internal class WsTransport private constructor(private val client: OkHttpClient) : MqttTransport {
    private val incoming = QueueInputStream()
    private lateinit var ws: WebSocket
    override val input: InputStream = incoming
    override val output: OutputStream = object : OutputStream() {
        private val buf = ByteArrayOutputStream()
        override fun write(b: Int) { buf.write(b) }
        override fun write(b: ByteArray, off: Int, len: Int) { buf.write(b, off, len) }
        override fun flush() {
            if (buf.size() == 0) return
            val bytes = buf.toByteArray(); buf.reset()
            if (!ws.send(bytes.toByteString())) throw IOException("WebSocket is closed")
        }
    }

    override fun close() {
        runCatching { ws.close(1000, null) }
        incoming.end()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    companion object {
        fun open(ep: MqttEndpoint, policy: TlsPolicy, connectTimeoutMs: Long, headers: List<KeyValue>): WsTransport {
            val client = OkHttpTls.apply(OkHttpClient.Builder().also { lh.http.applyResolver(it, lh.net.ProxyContext.resolver) }, policy)
                .connectTimeout(connectTimeoutMs, TimeUnit.MILLISECONDS).readTimeout(0, TimeUnit.MILLISECONDS)
                .protocols(listOf(Protocol.HTTP_1_1)).retryOnConnectionFailure(false).build()
            val t = WsTransport(client)
            val opened = CompletableFuture<Unit>()
            val req = Request.Builder().url("${if (ep.tls) "https" else "http"}://${if (ep.host.contains(':')) "[${ep.host}]" else ep.host}:${ep.port}${ep.path}")
                .header("Sec-WebSocket-Protocol", "mqtt")
            for (h in headers) if (h.enabled && h.key.isNotBlank()) req.addHeader(h.key, h.value)
            t.ws = client.newWebSocket(req.build(), object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) { opened.complete(Unit) }
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = t.incoming.offer(bytes.toByteArray())
                override fun onMessage(webSocket: WebSocket, text: String) = t.incoming.end(MqttProtocolException("the server sent a text frame; MQTT over WebSocket uses binary frames"))
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null); t.incoming.end() }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = t.incoming.end()
                override fun onFailure(webSocket: WebSocket, e: Throwable, response: Response?) {
                    val err = if (response != null && !opened.isDone) IOException("WebSocket upgrade refused: HTTP ${response.code}", e) else e
                    if (!opened.completeExceptionally(err)) t.incoming.end(err)
                }
            })
            try { opened.get(connectTimeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS) }
            catch (e: TimeoutException) { t.ws.cancel(); t.close(); throw IOException("WebSocket connect timed out after ${connectTimeoutMs}ms") }
            catch (e: java.util.concurrent.ExecutionException) { t.close(); throw (e.cause ?: e) }
            return t
        }
    }
}
