package lh.mock

import java.time.Instant
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

data class LogEntry(
    val id: Long,
    val time: Instant,
    val method: String,
    val path: String,
    val query: String,
    val headers: Map<String, String>,
    val bodyPreview: String,
    val bodySize: Int,
    /** True when a route (not the fallback/404) answered. */
    val matched: Boolean,
    val route: String?,
    val status: Int?,
    val fault: FaultKind?,
    val durationMs: Long,
    val note: String? = null,
    /** The first [BODY_BYTES_CAP] bytes of the request body (for the hex and image viewers; [bodyPreview] is the text form). */
    val body: ByteArray = ByteArray(0),
    /** The request's Content-Type header, if it sent one. */
    val contentType: String? = null,
) {
    companion object { const val BODY_BYTES_CAP = 64 * 1024 }
}

/** Bounded request log (FR-MOCK-07): a snapshot [entries] plus a live [events] stream. */
class RequestLog(val capacity: Int = 1000) {
    init { require(capacity > 0) }
    private val seq = AtomicLong()
    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    private val _events = MutableSharedFlow<LogEntry>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Oldest first, at most [capacity] entries. */
    val entries: StateFlow<List<LogEntry>> = _entries
    val events: SharedFlow<LogEntry> = _events
    /** Total requests ever recorded (not bounded by [capacity]). */
    val total: Long get() = seq.get()

    fun nextId(): Long = seq.incrementAndGet()

    fun record(e: LogEntry) {
        _entries.update { cur -> if (cur.size >= capacity) cur.drop(cur.size - capacity + 1) + e else cur + e }
        _events.tryEmit(e)
    }

    fun clear() { _entries.value = emptyList() }

    private inline fun MutableStateFlow<List<LogEntry>>.update(f: (List<LogEntry>) -> List<LogEntry>) {
        while (true) { val cur = value; if (compareAndSet(cur, f(cur))) return }
    }
}
