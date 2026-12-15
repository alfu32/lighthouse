package lh.sse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import lh.model.SseSpec

/**
 * GUI-facing handle on one live stream. Thread-safe; collect the flows from any dispatcher.
 *  - [state]: connection state (Idle → Connecting → Open → Reconnecting → … → Closed/Failed).
 *  - [events]: snapshot of received events, oldest dropped beyond [maxBuffered].
 *  - [signals]: every signal incl. comments/retry/warnings/reconnects (replay 0; a slow collector loses the oldest).
 *  - [live]: only new events.
 * Limits default to unlimited (a session runs until [stop] or the server ends it); set them in the spec to bound it.
 */
class SseSession(
    private val spec: SseSpec,
    private val scope: CoroutineScope,
    private val client: SseClient = SseClient(),
    private val limits: SseLimits = SseLimits.of(spec),
    private val maxBuffered: Int = 5000,
    /** Trust policy of this stream (FR-TLS); null uses the client's own. */
    private val tls: lh.model.TlsPolicy? = null,
) {
    private val _state = MutableStateFlow<SseState>(SseState.Idle)
    val state: StateFlow<SseState> = _state.asStateFlow()

    private val _events = MutableStateFlow<List<SseEvent>>(emptyList())
    val events: StateFlow<List<SseEvent>> = _events.asStateFlow()

    private val _signals = MutableSharedFlow<SseSignal>(extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val signals: SharedFlow<SseSignal> = _signals.asSharedFlow()

    private val _live = MutableSharedFlow<SseEvent>(extraBufferCapacity = 1024, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val live: SharedFlow<SseEvent> = _live.asSharedFlow()

    private var job: Job? = null
    private val lock = Any()

    /** Starts the stream; no-op while one is running. Clears previously received events. */
    fun start() = synchronized(lock) {
        if (job?.isActive == true) return
        _events.value = emptyList()
        _state.value = SseState.Connecting(1)
        job = scope.launch {
            try {
                client.stream(spec, limits, tls).collect { s ->
                    when (s) {
                        is SseSignal.Connecting -> _state.value = SseState.Connecting(s.attempt)
                        is SseSignal.Opened -> _state.value = if (s.status == 200) SseState.Open(s.attempt, s.status) else _state.value
                        is SseSignal.Event -> {
                            _events.update { (it + s.event).let { l -> if (l.size > maxBuffered) l.subList(l.size - maxBuffered, l.size).toList() else l } }
                            _live.emit(s.event)
                        }
                        is SseSignal.Reconnecting -> _state.value = SseState.Reconnecting(s.attempt, s.delayMs)
                        is SseSignal.Closed -> _state.value = SseState.Closed(s.reason, s.detail)
                        is SseSignal.Failed -> _state.value = SseState.Failed(s.error, s.tls)
                        else -> Unit
                    }
                    _signals.emit(s)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.value = SseState.Failed(SseClient.describe(e))
            }
        }
    }

    /** Stops the stream (cancels the in-flight call) and waits for it to wind down. */
    suspend fun stop() {
        val j = synchronized(lock) { job } ?: return
        if (j.isActive) {
            j.cancel()
            _state.value = SseState.Closed(CloseReason.CANCELLED, "stopped by user")
        }
        j.join()
    }

    /** Suspends until the run ended by itself or was stopped. */
    suspend fun join() { synchronized(lock) { job }?.join() }

    fun clear() { _events.value = emptyList() }

    /** Events matching [filter], re-evaluated on every change. */
    fun filtered(filter: SseFilter): Flow<List<SseEvent>> = events.map { filter.apply(it) }
}
