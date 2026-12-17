package lh.app.vm

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import lh.model.Request
import java.nio.file.Path

sealed interface ResponseState {
    data object Idle : ResponseState
    data class Sending(val sinceMs: Long) : ResponseState
    data class Done(val view: ResponseView, val prepared: Prepared, val tests: List<lh.report.TestCase> = emptyList(), /** What went on the wire (masked, with the unmasked twins when the runner kept them). */ val exchanges: List<lh.exec.Exchange> = emptyList(), /** "direct" or "via HTTP proxy host:port" (no credentials). */ val via: String? = null) : ResponseState
    data class Failed(val message: String, val prepared: Prepared?, /** Set when the request failed on certificate trust: the response panel shows the trust card. */ val tls: lh.exec.TlsFailure? = null, /** Exchanges that went out before the failure; empty = the request was not sent. */ val exchanges: List<lh.exec.Exchange> = emptyList(), val via: String? = null) : ResponseState
}

/**
 * Editable state of one request tab (FR-UI-04). The draft is an immutable [Request]; views push edits through [update].
 * A tab is *dirty* when its draft differs from the saved copy, or when it has never been saved.
 */
class RequestTabModel(
    val key: String,
    collectionRoot: Path?,
    path: String?,
    saved: Request?,
    initial: Request,
    preview: Boolean = false,
) {
    data class State(val draft: Request, val saved: Request?, val path: String?, val preview: Boolean) {
        val dirty: Boolean get() = path == null || saved != draft
        val title: String get() = draft.name.ifBlank { "Untitled" }
    }

    private val _state = MutableStateFlow(State(initial, saved, path, preview))
    val state: StateFlow<State> = _state

    private val _response = MutableStateFlow<ResponseState>(ResponseState.Idle)
    val response: StateFlow<ResponseState> = _response

    /** The collection this request belongs to; a never-saved tab adopts it when first saved. */
    @Volatile var collectionRoot: Path? = collectionRoot
        private set

    @Volatile var job: Job? = null

    /** One-shot rewrite of the draft for the NEXT send only (SQL "run selection"): applied by the controller, never saved or shown. */
    @Volatile var sendTransform: ((Request) -> Request)? = null
    fun takeSendTransform(): ((Request) -> Request)? { val t = sendTransform; sendTransform = null; return t }

    val path: String? get() = _state.value.path
    val draft: Request get() = _state.value.draft

    /** Applies an edit. Editing pins a preview tab. */
    fun update(edit: (Request) -> Request) {
        _state.update { s ->
            val next = edit(s.draft)
            if (next == s.draft) s else s.copy(draft = next, preview = false)
        }
    }

    fun pin() { _state.update { it.copy(preview = false) } }

    fun markSaved(path: String, request: Request, root: Path? = null) {
        if (root != null) collectionRoot = root
        _state.update { it.copy(path = path, saved = request, draft = request) }
    }

    /** The file moved or was renamed on disk: follow it without touching unsaved edits. */
    fun relocate(newPath: String, newName: String? = null) {
        _state.update { s ->
            if (newName == null) s.copy(path = newPath)
            else s.copy(path = newPath, draft = s.draft.copy(name = newName), saved = s.saved?.copy(name = newName))
        }
    }

    fun revert() { _state.update { s -> s.saved?.let { s.copy(draft = it) } ?: s } }

    fun setResponse(r: ResponseState) { _response.value = r }

    private val _live = MutableStateFlow<List<lh.exec.ExecEvent.Message>>(emptyList())
    /** Frames of the current (or last) run in arrival order, published while the run is in flight (streams, sockets). Capped. */
    val live: StateFlow<List<lh.exec.ExecEvent.Message>> = _live
    fun clearLive() { _live.value = emptyList() }
    fun appendLive(m: lh.exec.ExecEvent.Message) { _live.update { if (it.size >= MAX_LIVE) it else it + m } }

    fun cancel() { job?.cancel(); job = null }

    val sending: Boolean get() = _response.value is ResponseState.Sending

    companion object { const val MAX_LIVE = 10_000 }
}
