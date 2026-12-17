package lh.report

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import lh.exec.Direction
import lh.exec.ExecEvent

/** One assertion/test outcome. */
data class TestCase(val name: String, val passed: Boolean, val message: String? = null)

/**
 * One frame of a streaming exchange (WebSocket, SSE, gRPC, TCP/UDP, subscriptions). [data] is the UTF-8 text when the payload is
 * valid text ([encoding] `text`), otherwise base64 ([encoding] `base64`); [truncated] marks a payload cut at [MAX_PAYLOAD_CHARS].
 */
data class StreamMessage(
    val direction: String,
    val atMs: Long,
    val sizeBytes: Int,
    val encoding: String,
    val data: String,
    val truncated: Boolean = false,
) {
    val incoming: Boolean get() = direction == "in"

    companion object {
        const val MAX_PAYLOAD_CHARS = 16 * 1024
        /** A report keeps at most this many frames per request (the rest are only counted). */
        const val MAX_KEPT = 1000
    }
}

/** Result of running one request in one iteration. [error] set when the request itself failed (not a test failure). */
data class ItemResult(
    val name: String,
    val folder: String? = null,
    val iteration: Int = 1,
    val status: Int? = null,
    val statusText: String? = null,
    val durationMs: Long = 0,
    val sizeBytes: Long? = null,
    val tests: List<TestCase> = emptyList(),
    val error: String? = null,
    val logs: List<String> = emptyList(),
    /** Streamed frames in arrival order (capped at [StreamMessage.MAX_KEPT]); totals below count every frame. */
    val messages: List<StreamMessage> = emptyList(),
    val messagesIn: Int = 0,
    val messagesOut: Int = 0,
    /** The request was sent with TLS certificate verification switched off (FR-TLS-07). */
    val tlsVerifyDisabled: Boolean = false,
    /** What went on the wire (every hop and challenge round), secrets masked; empty for protocols without an HTTP exchange. Never carries the unmasked twins. */
    val exchanges: List<lh.exec.Exchange> = emptyList(),
    /** SQL requests: the masked result document (rows), capped at [RESULT_BODY_CAP] bytes; only the JSON reporter with `--report-bodies` prints it. */
    val resultBody: String? = null,
) {
    val passed: Boolean get() = error == null && tests.all { it.passed }
    val failedTests: Int get() = tests.count { !it.passed }
    companion object { const val RESULT_BODY_CAP = 256 * 1024 }
}

data class RunReport(
    val name: String,
    val startedAtEpochMs: Long,
    val items: List<ItemResult>,
    val environment: String? = null,
) {
    val totalTests: Int get() = items.sumOf { it.tests.size }
    val failedTests: Int get() = items.sumOf { it.failedTests }
    val erroredItems: Int get() = items.count { it.error != null }
    val durationMs: Long get() = items.sumOf { it.durationMs }
    val passed: Boolean get() = items.all { it.passed }
    /** Requests sent with TLS certificate verification switched off. */
    val tlsVerifyDisabled: Int get() = items.count { it.tlsVerifyDisabled }
    /** One-line warning shown by every reporter when [tlsVerifyDisabled] > 0, else null. */
    val tlsWarning: String? get() = tlsVerifyDisabled.takeIf { it > 0 }?.let { "WARNING: TLS certificate verification was DISABLED for $it request(s)" }
    /** Exit code contract of FR-RUN-02: 0 pass, 1 test failures or request errors. */
    val exitCode: Int get() = if (passed) 0 else 1
}

/** Folds the [ExecEvent] stream of one request into an [ItemResult]. */
object ReportCollector {
    suspend fun collect(name: String, events: Flow<ExecEvent>, folder: String? = null, iteration: Int = 1): ItemResult {
        var status: Int? = null; var statusText: String? = null; var dur = 0L; var size: Long? = null
        var error: String? = null
        val tests = mutableListOf<TestCase>(); val logs = mutableListOf<String>()
        val messages = mutableListOf<StreamMessage>(); var messagesIn = 0; var messagesOut = 0
        var tlsOff = false
        var exchanges: List<lh.exec.Exchange> = emptyList()
        var resultBody: String? = null
        events.catch { error = error ?: (it.message ?: it::class.simpleName) }.collect { e ->
            when (e) {
                is ExecEvent.Response -> { status = e.response.status; statusText = e.response.statusText; dur = e.response.timings.totalMs; size = e.response.sizeBytes; exchanges = e.response.exchanges.map { it.copy(unmasked = null) }
                    if (e.response.headers.any { it.first.equals("lh-sql", true) }) resultBody = String(e.response.body, 0, minOf(e.response.body.size, ItemResult.RESULT_BODY_CAP), Charsets.UTF_8) }
                is ExecEvent.TestResult -> tests += TestCase(e.name, e.passed, e.message)
                is ExecEvent.Log -> { logs += "[${e.level}] ${e.text}"; if (e.text == lh.model.TlsPolicy.VERIFY_DISABLED_WARNING) tlsOff = true }
                is ExecEvent.Failed -> { error = e.error; if (e.exchanges.isNotEmpty()) exchanges = e.exchanges.map { it.copy(unmasked = null) } }
                is ExecEvent.Message -> {
                    if (e.direction == Direction.IN) messagesIn++ else messagesOut++
                    if (messages.size < StreamMessage.MAX_KEPT) messages += streamMessage(e)
                }
                else -> {}
            }
        }
        return ItemResult(name, folder, iteration, status, statusText, dur, size, tests, error, logs, messages, messagesIn, messagesOut, tlsOff, exchanges, resultBody)
    }

    private fun streamMessage(e: ExecEvent.Message): StreamMessage {
        val dir = if (e.direction == Direction.IN) "in" else "out"
        val text = runCatching {
            Charsets.UTF_8.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(e.payload)).toString()
        }.getOrNull()
        if (text != null) {
            val cut = text.length > StreamMessage.MAX_PAYLOAD_CHARS
            return StreamMessage(dir, e.atMs, e.payload.size, "text", if (cut) text.take(StreamMessage.MAX_PAYLOAD_CHARS) else text, cut)
        }
        val cut = e.payload.size > StreamMessage.MAX_PAYLOAD_CHARS / 2
        val bytes = if (cut) e.payload.copyOf(StreamMessage.MAX_PAYLOAD_CHARS / 2) else e.payload
        return StreamMessage(dir, e.atMs, e.payload.size, "base64", java.util.Base64.getEncoder().encodeToString(bytes), cut)
    }
}

interface Reporter {
    val id: String
    val fileExtension: String
    fun render(report: RunReport): String
}
