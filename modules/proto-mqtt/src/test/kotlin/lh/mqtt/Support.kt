package lh.mqtt

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import lh.model.MqttSpec
import lh.model.TlsPolicy
import java.util.concurrent.CopyOnWriteArrayList

val VERSIONS = listOf("3.1.1", "5")

/** A session whose events are recorded; `await*` polls with a deadline (no fixed sleeps deciding the outcome). */
class Client(spec: MqttSpec, tls: TlsPolicy = TlsPolicy.DEFAULT, ackTimeoutMs: Long = 5000) : AutoCloseable {
    val session = MqttSession(spec, tls, ackTimeoutMs)
    val events = CopyOnWriteArrayList<MqttEvent>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    init { scope.launch { session.events.collect { events += it } } }

    val received: List<MqttMessage> get() = events.filterIsInstance<MqttEvent.Received>().map { it.message }
    val disconnected: MqttEvent.Disconnected? get() = events.filterIsInstance<MqttEvent.Disconnected>().firstOrNull()

    fun awaitReceived(n: Int, timeoutMs: Long = 5000): List<MqttMessage> {
        await("$n message(s), got ${received.map { it.topic + "=" + it.text }}", timeoutMs) { received.size >= n }
        return received
    }
    fun awaitDisconnected(timeoutMs: Long = 5000): MqttEvent.Disconnected { await("Disconnected event", timeoutMs) { disconnected != null }; return disconnected!! }

    override fun close() { session.close(); scope.cancel() }
}

fun await(what: String, timeoutMs: Long = 5000, cond: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) { if (System.nanoTime() > end) throw AssertionError("timed out waiting for $what"); Thread.sleep(5) }
}
