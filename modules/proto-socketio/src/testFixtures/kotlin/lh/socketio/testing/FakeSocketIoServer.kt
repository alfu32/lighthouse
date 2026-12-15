package lh.socketio.testing

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import lh.socketio.SocketIoPacket
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hand-written Socket.IO server for tests: Engine.IO v4 (polling handshake + probe upgrade, or direct WebSocket) and Socket.IO
 * protocol v5 (namespaces, auth, events, acknowledgements, binary attachments). Binds 127.0.0.1.
 *
 * Default behaviour per received event: when it asks for an acknowledgement, answer `["ack:<name>", ...args]` (binary kept);
 * `echo` is emitted back with the same arguments; `shout` is emitted back as `shouted` on the same namespace three times;
 * `ask` makes the server emit `question` WITH an ack id (the client's answer lands in [clientAcks]); `kick` disconnects the namespace.
 * Replace [onEvent] for anything else.
 */
class FakeSocketIoServer(private val path: String = "/socket.io/") : AutoCloseable {
    class Received(val namespace: String, val event: String, val args: List<JsonElement>, val binary: List<ByteArray>, val ackId: Int?)

    val web = MockWebServer()
    val url: String get() = "http://127.0.0.1:${web.port}"

    /** Namespaces that can be joined. */
    val namespaces: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet<String>().apply { add("/"); add("/admin") }
    /** Returns an error message to refuse a namespace CONNECT, or null to accept. */
    @Volatile var authorize: (namespace: String, auth: JsonObject?) -> String? = { _, _ -> null }
    @Volatile var onEvent: (Client, Received) -> Unit = ::defaultBehaviour
    @Volatile var pingIntervalMs = 25_000L
    @Volatile var pingTimeoutMs = 20_000L
    /** Upgrades advertised by the polling handshake. */
    @Volatile var upgrades = listOf("websocket")
    /** Refuse the next n WebSocket connections with HTTP 503 (reconnect tests). */
    val refuseNext = AtomicInteger(0)

    val handshakes = CopyOnWriteArrayList<RecordedRequest>()
    val clients = CopyOnWriteArrayList<Client>()
    val received = CopyOnWriteArrayList<Received>()
    /** CONNECT packets seen: namespace to auth payload. */
    val connects = CopyOnWriteArrayList<Pair<String, JsonObject?>>()
    /** Acknowledgements sent BY clients for server events: ack id to arguments. */
    val clientAcks = CopyOnWriteArrayList<Pair<Int, JsonArray>>()
    val pongs = AtomicInteger(0)
    val disconnects = CopyOnWriteArrayList<String>()
    private val sids = AtomicInteger(0)

    init {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val u = request.url
                if (u.encodedPath != path) return MockResponse.Builder().code(404).body("not found").build()
                if (u.queryParameter("EIO") != "4") return MockResponse.Builder().code(400).body("""{"code":5,"message":"Unsupported protocol version"}""").build()
                return when (u.queryParameter("transport")) {
                    "polling" -> when {
                        request.method == "POST" -> MockResponse.Builder().body("ok").build()
                        u.queryParameter("sid") == null -> { handshakes += request; MockResponse.Builder().body("0" + openJson("E${sids.incrementAndGet()}", upgrades)).build() }
                        else -> MockResponse.Builder().body("6").build()
                    }
                    "websocket" -> {
                        if (refuseNext.getAndUpdate { if (it > 0) it - 1 else 0 } > 0) return MockResponse.Builder().code(503).body("""{"code":1,"message":"Service unavailable"}""").build()
                        val upgrade = u.queryParameter("sid") != null
                        if (!upgrade) handshakes += request
                        MockResponse.Builder().webSocketUpgrade(Client(upgrade)).build()
                    }
                    else -> MockResponse.Builder().code(400).body("""{"code":0,"message":"Transport unknown"}""").build()
                }
            }
        }
        web.start(InetAddress.getByName("127.0.0.1"), 0)
    }

    private fun openJson(sid: String, upgrades: List<String>) =
        """{"sid":"$sid","upgrades":${upgrades.joinToString(",", "[", "]") { "\"$it\"" }},"pingInterval":$pingIntervalMs,"pingTimeout":$pingTimeoutMs,"maxPayload":1000000}"""

    /** Sends an Engine.IO ping to every client (each answers with a pong, counted in [pongs]). */
    fun ping() = clients.forEach { it.ws?.send("2") }

    /** Ends every connection from the server side with WebSocket close 1001 and no Socket.IO goodbye (a server going away). */
    fun drop() = clients.toList().forEach { it.ws?.close(1001, "going away"); clients -= it }

    fun broadcast(namespace: String, event: String, vararg args: JsonElement) = clients.filter { namespace in it.joined }.forEach { it.emit(namespace, event, args.toList()) }

    private fun defaultBehaviour(c: Client, r: Received) {
        if (r.ackId != null) c.ack(r.namespace, r.ackId, listOf<JsonElement>(JsonPrimitive("ack:${r.event}")) + r.args, r.binary)
        when (r.event) {
            "echo" -> c.emit(r.namespace, "echo", r.args, r.binary)
            "shout" -> repeat(3) { i -> c.emit(r.namespace, "shouted", listOf(JsonPrimitive(i + 1)) + r.args) }
            "ask" -> c.emit(r.namespace, "question", r.args, ackId = 7)
            "kick" -> c.send(SocketIoPacket(SocketIoPacket.DISCONNECT, r.namespace), emptyList())
        }
    }

    inner class Client(private val upgrade: Boolean) : WebSocketListener() {
        @Volatile var ws: WebSocket? = null
        val joined: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        private var head: SocketIoPacket? = null
        private val parts = ArrayList<ByteArray>()

        fun send(p: SocketIoPacket, binary: List<ByteArray>) {
            val w = ws ?: return
            synchronized(this) { w.send("4" + p.encode()); binary.forEach { w.send(it.toByteString()) } }
        }

        private fun withPlaceholders(first: List<JsonElement>, binary: List<ByteArray>) = JsonArray(first + binary.indices.map { SocketIoPacket.placeholder(it) })

        fun emit(namespace: String, event: String, args: List<JsonElement> = emptyList(), binary: List<ByteArray> = emptyList(), ackId: Int? = null) =
            send(SocketIoPacket(if (binary.isEmpty()) SocketIoPacket.EVENT else SocketIoPacket.BINARY_EVENT, namespace, withPlaceholders(listOf<JsonElement>(JsonPrimitive(event)) + args, binary), ackId, binary.size), binary)

        fun ack(namespace: String, id: Int, args: List<JsonElement>, binary: List<ByteArray> = emptyList()) =
            send(SocketIoPacket(if (binary.isEmpty()) SocketIoPacket.ACK else SocketIoPacket.BINARY_ACK, namespace, withPlaceholders(args, binary), id, binary.size), binary)

        override fun onOpen(webSocket: WebSocket, response: Response) {
            ws = webSocket; clients += this
            if (!upgrade) webSocket.send("0" + openJson("E${sids.incrementAndGet()}", emptyList()))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            when {
                text == "2probe" -> webSocket.send("3probe")
                text == "5" -> {}
                text == "3" -> pongs.incrementAndGet()
                text == "1" -> webSocket.close(1000, null)
                text.startsWith("4") -> onPacket(SocketIoPacket.decode(text.substring(1)))
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val h = head ?: return
            parts += bytes.toByteArray()
            if (parts.size >= h.attachments) { val b = parts.toList(); head = null; parts.clear(); handle(h, b) }
        }

        private fun onPacket(p: SocketIoPacket) {
            if ((p.type == SocketIoPacket.BINARY_EVENT || p.type == SocketIoPacket.BINARY_ACK) && p.attachments > 0) { head = p; parts.clear() } else handle(p, emptyList())
        }

        private fun handle(p: SocketIoPacket, binary: List<ByteArray>) {
            when (p.type) {
                SocketIoPacket.CONNECT -> {
                    val auth = p.data as? JsonObject
                    connects += p.namespace to auth
                    val refusal = if (p.namespace !in namespaces) "Invalid namespace" else authorize(p.namespace, auth)
                    if (refusal != null) send(SocketIoPacket(SocketIoPacket.CONNECT_ERROR, p.namespace, JsonObject(mapOf("message" to JsonPrimitive(refusal)))), emptyList())
                    else { joined += p.namespace; send(SocketIoPacket(SocketIoPacket.CONNECT, p.namespace, JsonObject(mapOf("sid" to JsonPrimitive("S${sids.incrementAndGet()}")))), emptyList()) }
                }
                SocketIoPacket.DISCONNECT -> { joined -= p.namespace; disconnects += p.namespace }
                SocketIoPacket.EVENT, SocketIoPacket.BINARY_EVENT -> {
                    if (p.namespace !in joined) return
                    val arr = p.data as JsonArray
                    // Placeholders are dropped from the argument list: the attachments travel in `binary`.
                    val args = arr.drop(1).filterNot { it is JsonObject && it["_placeholder"] != null }
                    val r = Received(p.namespace, (arr[0] as JsonPrimitive).content, args, binary, p.id)
                    received += r
                    onEvent(this, r)
                }
                SocketIoPacket.ACK, SocketIoPacket.BINARY_ACK -> clientAcks += p.id!! to (p.data as JsonArray)
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null); clients -= this }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { clients -= this }
    }

    override fun close() {
        clients.toList().forEach { runCatching { it.ws?.close(1001, null) } }
        web.close()
    }

    companion object { fun json(text: String): JsonElement = Json.parseToJsonElement(text) }
}
