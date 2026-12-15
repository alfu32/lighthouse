package lh.ws

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import lh.exec.Direction
import lh.exec.ExecEvent

/** How a received message is matched. Matchers see the payload as bytes and as UTF-8 text. */
fun interface MessageMatcher {
    fun matches(payload: ByteArray, text: String): Boolean

    companion object {
        val any = MessageMatcher { _, _ -> true }
        fun contains(s: String, ignoreCase: Boolean = false) = MessageMatcher { _, t -> t.contains(s, ignoreCase) }
        fun equalTo(s: String) = MessageMatcher { _, t -> t == s }
        fun regex(r: Regex) = MessageMatcher { _, t -> r.containsMatchIn(t) }
        fun regex(pattern: String) = regex(Regex(pattern))
        fun bytes(expected: ByteArray) = MessageMatcher { p, _ -> p.contentEquals(expected) }
        fun predicate(f: (String) -> Boolean) = MessageMatcher { _, t -> f(t) }
    }
}

/** Outcome of one assertion; [matched] holds the matching payloads in arrival order (at most the requested count). */
class StreamAssertionResult(
    val passed: Boolean,
    val message: String,
    val matched: List<ByteArray>,
    /** Messages seen (consumed) that did not match, while waiting. */
    val skipped: Int,
) {
    val matchedText: List<String> get() = matched.map { String(it, Charsets.UTF_8) }
    fun toTestResult(name: String) = ExecEvent.TestResult(name, passed, if (passed) null else message)
    fun orThrow(): StreamAssertionResult = if (passed) this else throw AssertionError(message)
}

/**
 * "Receive N messages matching X within T" (FR-WS, FR-PROTO-03) over any source of [ExecEvent.Message]s, so the runner can use
 * it for WebSocket, SSE, gRPC streams or TCP alike. Pure Kotlin: no dependency on a transport.
 *
 * Messages are consumed sequentially: each [expect] call continues where the previous one stopped, and messages that did not
 * match are discarded. Only [direction] messages (default inbound) are considered. Create the instance before the interesting
 * traffic starts, or over a replaying source (a [WebSocketSession] replays its last 1000 events) to include earlier messages.
 * Call [close] when finished.
 */
class StreamAssertions(
    source: Flow<ExecEvent.Message>,
    private val direction: Direction = Direction.IN,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) : AutoCloseable {
    constructor(session: WebSocketSession, direction: Direction = Direction.IN) : this(session.messages, direction)

    private val ownScope = scope
    private val queue = Channel<ExecEvent.Message>(Channel.UNLIMITED)
    private val collector: Job = ownScope.launch {
        try { source.collect { if (it.direction == direction) queue.trySend(it) } } finally { queue.close() }
    }

    /**
     * Waits up to [withinMs] for [count] messages accepted by [matcher]. Non-matching messages are skipped (and counted).
     * Never throws on failure; inspect [StreamAssertionResult.passed] or call [StreamAssertionResult.orThrow].
     */
    suspend fun expect(count: Int = 1, withinMs: Long = 5000, matcher: MessageMatcher = MessageMatcher.any): StreamAssertionResult {
        require(count >= 0) { "count must be >= 0" }
        val matched = ArrayList<ByteArray>()
        var skipped = 0
        var streamEnded = false
        withTimeoutOrNull(withinMs.coerceAtLeast(0)) {
            while (matched.size < count) {
                val r = queue.receiveCatching()
                val m = r.getOrNull()
                if (m == null) { streamEnded = true; break }
                if (matcher.matches(m.payload, String(m.payload, Charsets.UTF_8))) matched += m.payload else skipped++
            }
        }
        val ok = matched.size >= count
        val msg = when {
            ok -> "received $count matching message(s)" + if (skipped > 0) " ($skipped other message(s) skipped)" else ""
            streamEnded -> "expected $count matching message(s) but the stream ended after ${matched.size} ($skipped non-matching)"
            else -> "expected $count matching message(s) within ${withinMs}ms but received ${matched.size} ($skipped non-matching)"
        }
        return StreamAssertionResult(ok, msg, matched, skipped)
    }

    /** Asserts that no message accepted by [matcher] arrives within [forMs]. */
    suspend fun expectNone(forMs: Long = 500, matcher: MessageMatcher = MessageMatcher.any): StreamAssertionResult {
        var hit: ByteArray? = null
        withTimeoutOrNull(forMs.coerceAtLeast(0)) {
            while (true) {
                val m = queue.receiveCatching().getOrNull() ?: break
                if (matcher.matches(m.payload, String(m.payload, Charsets.UTF_8))) { hit = m.payload; break }
            }
        }
        val h = hit
        return if (h == null) StreamAssertionResult(true, "no matching message within ${forMs}ms", emptyList(), 0)
        else StreamAssertionResult(false, "unexpected message: ${String(h, Charsets.UTF_8).take(200)}", listOf(h), 0)
    }

    override fun close() { collector.cancel(); ownScope.cancel() }
}
