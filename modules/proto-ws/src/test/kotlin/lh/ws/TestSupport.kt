package lh.ws

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.model.KeyValue
import lh.model.Request
import lh.model.WebSocketSpec
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Returns Unit on purpose: JUnit 5 silently skips test methods with a non-void return type. */
fun runTest(block: suspend CoroutineScope.() -> Unit) { runBlocking { block() } }

/** Server-side listener: echoes text as "echo:<text>" and binary unchanged; records what it saw. */
open class EchoListener : WebSocketListener() {
    val texts = LinkedBlockingQueue<String>()
    val binaries = LinkedBlockingQueue<ByteString>()
    val closing = LinkedBlockingQueue<Pair<Int, String>>()
    @Volatile var socket: WebSocket? = null
    private val opened = java.util.concurrent.CountDownLatch(1)
    override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) { socket = webSocket; opened.countDown() }
    /** The server-side socket. The client can finish connecting before the server's onOpen has run (slow CI), so wait. */
    fun serverSocket(): WebSocket { check(opened.await(5, TimeUnit.SECONDS)) { "server side never opened" }; return socket!! }
    override fun onMessage(webSocket: WebSocket, text: String) { texts.add(text); webSocket.send("echo:$text") }
    override fun onMessage(webSocket: WebSocket, bytes: ByteString) { binaries.add(bytes); webSocket.send(bytes) }
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { closing.add(code to reason); webSocket.close(code, reason) }
}

fun <T> LinkedBlockingQueue<T>.next(): T = poll(5, TimeUnit.SECONDS) ?: error("nothing received by the server")

/** Binds to 127.0.0.1 (never "localhost": CI runners resolve it to ::1). */
inline fun withServer(block: (MockWebServer) -> Unit) {
    val s = MockWebServer(); s.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
    try { block(s) } finally { s.close() }
}

fun MockWebServer.wsUrl(path: String = "/ws") = "ws://127.0.0.1:$port$path"
fun MockWebServer.enqueueWs(listener: WebSocketListener) = enqueue(MockResponse.Builder().webSocketUpgrade(listener).build())
fun MockWebServer.take(): RecordedRequest = takeRequest(5, TimeUnit.SECONDS) ?: error("no request received")

fun spec(url: String, block: (WebSocketSpec) -> WebSocketSpec = { it }) = block(WebSocketSpec(url = url))
fun req(spec: WebSocketSpec) = ResolvedRequest(Request(name = "ws", websocket = spec), emptyMap())
fun h(k: String, v: String) = KeyValue(k, v)

suspend fun WebSocketEngine.run(spec: WebSocketSpec): List<ExecEvent> = execute(req(spec)).toList()

val List<ExecEvent>.messages get() = filterIsInstance<ExecEvent.Message>()
fun List<ExecEvent.Message>.inText() = filter { it.direction == Direction.IN }.map { String(it.payload) }
val List<ExecEvent>.failure get() = filterIsInstance<ExecEvent.Failed>().singleOrNull()
val List<ExecEvent>.logs get() = filterIsInstance<ExecEvent.Log>().map { it.text }
