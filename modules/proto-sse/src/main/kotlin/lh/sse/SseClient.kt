package lh.sse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import lh.model.Body
import lh.model.SseSpec
import okhttp3.Call
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** Effective run limits. `null` = unlimited. */
data class SseLimits(
    val maxEvents: Int? = null,
    val durationMs: Long? = null,
    val maxReconnects: Int? = null,
    /** Reconnection delay used until the server sends `retry:`. */
    val defaultRetryMs: Long = 3000,
) {
    companion object {
        /** Request values win; [defaults] fill the gaps. */
        fun of(spec: SseSpec, defaults: SseLimits = SseLimits()) = SseLimits(
            maxEvents = spec.maxEvents ?: defaults.maxEvents,
            durationMs = spec.durationMs ?: defaults.durationMs,
            maxReconnects = spec.maxReconnects ?: defaults.maxReconnects,
            defaultRetryMs = defaults.defaultRetryMs,
        )
    }
}

/**
 * The streaming core: connects, parses, reconnects. Cold: each collection of [stream] is one independent run.
 * Cancelling the collector cancels the in-flight OkHttp call, so a blocked read returns promptly.
 *
 * Behaviour (WHATWG "Server-sent events", with deliberate developer-tool deviations marked ★):
 *  - Sends `Accept: text/event-stream`, `Cache-Control: no-cache` (unless the request sets them) and, when the stream
 *    has a non-empty last event ID, `Last-Event-ID`.
 *  - HTTP 204 ends the run without reconnect; any other non-200 status fails the run (no reconnect).
 *  - ★ A `Content-Type` other than `text/event-stream` produces a warning and parsing continues (browsers would fail).
 *  - After a stream was opened once, EOF or an I/O error reconnects (when `autoReconnect`) after `retry:` ms
 *    (default [SseLimits.defaultRetryMs]) sending `Last-Event-ID`.
 *  - ★ A failure to establish the *first* connection fails the run instead of retrying forever.
 */
class SseClient(
    private val http: OkHttpClient = defaultClient(),
    /** Trust policy for streams that are given none (FR-TLS); null keeps [http] as configured. */
    private val tls: lh.model.TlsPolicy? = null,
) {
    /** [tls] is the trust policy of this stream (the runner's resolved policy); null falls back to the client's own. */
    fun stream(spec: SseSpec, limits: SseLimits = SseLimits.of(spec), tls: lh.model.TlsPolicy? = null): Flow<SseSignal> = channelFlow {
        val policy = tls ?: this@SseClient.tls
        val client = if (policy == null) http else try {
            http.newBuilder().also { lh.tls.OkHttpTls.apply(it, policy) }.build()
        } catch (e: IllegalArgumentException) { send(SseSignal.Failed(e.message ?: "invalid TLS settings", e)); return@channelFlow }
        val run = Run(spec, limits, System.nanoTime(), client)
        val done = withTimeoutOrNull(limits.durationMs ?: Long.MAX_VALUE) {
            coroutineScope {
                val canceller = launch { try { awaitCancellation() } finally { run.call?.cancel() } }
                try { withContext(Dispatchers.IO) { run.loop(this@channelFlow) } } finally { canceller.cancel() }
            }
            true
        }
        if (done == null) send(SseSignal.Closed(CloseReason.DURATION, "duration limit of ${limits.durationMs} ms reached"))
    }

    private sealed interface Outcome {
        data object Done : Outcome
        /** Connection ended; [opened] tells whether the server accepted the stream (200) at least this time. */
        data class Dropped(val opened: Boolean, val error: Throwable?, val detail: String) : Outcome
    }

    private inner class Run(val spec: SseSpec, val limits: SseLimits, val startNs: Long, val http: OkHttpClient) {
        @Volatile var call: Call? = null
        val parser = SseParser(clock = ::elapsedMs)
        var events = 0
        var everOpened = false
        /** The exchanges of the latest attempt (a network interceptor fills it). */
        @Volatile var wire = lh.http.ExchangeLog()

        fun elapsedMs() = (System.nanoTime() - startNs) / 1_000_000

        suspend fun loop(out: ProducerScope<SseSignal>) {
            parser.seedLastEventId(spec.lastEventId?.takeIf { it.isNotEmpty() })
            val built = try { RequestBuilder(spec).build(out) } catch (e: CancellationException) { throw e } catch (e: Exception) {
                out.send(SseSignal.Failed(e.message ?: e.toString(), e)); return
            }
            var attempt = 0
            var reconnects = 0
            while (true) {
                attempt++
                val lastId = parser.lastEventId?.takeIf { it.isNotEmpty() }
                out.send(SseSignal.Connecting(attempt, built.url, lastId))
                val outcome = attemptOnce(out, built, attempt, lastId)
                if (outcome is Outcome.Done) return
                outcome as Outcome.Dropped
                coroutineContext.ensureActive()
                // an untrusted certificate is never transient: fail with the chain instead of reconnecting
                val trust = outcome.error?.let { e -> runCatching { built.request.url }.getOrNull()?.let { u -> lh.tls.TlsErrors.failureOf(e, u.host, u.port) } }
                if (trust != null) { out.send(SseSignal.Failed(trust.message, outcome.error, trust)); return }
                if (!everOpened) { out.send(SseSignal.Failed(outcome.detail, outcome.error, exchanges = wire.snapshot())); return }
                if (!spec.autoReconnect) {
                    if (outcome.error != null) out.send(SseSignal.Failed(outcome.detail, outcome.error))
                    else out.send(SseSignal.Closed(CloseReason.STREAM_ENDED, "server closed the stream"))
                    return
                }
                val max = limits.maxReconnects
                if (max != null && reconnects >= max) {
                    out.send(SseSignal.Closed(CloseReason.MAX_RECONNECTS, "reconnect limit of $max reached (${outcome.detail})")); return
                }
                reconnects++
                val wait = parser.retryMs ?: limits.defaultRetryMs
                out.send(SseSignal.Reconnecting(attempt + 1, wait, parser.lastEventId?.takeIf { it.isNotEmpty() }, outcome.detail))
                delay(wait)
            }
        }

        private suspend fun attemptOnce(out: ProducerScope<SseSignal>, built: Built, attempt: Int, lastId: String?): Outcome {
            wire = lh.http.ExchangeLog()
            val req = built.request.newBuilder().tag(lh.http.ExchangeLog::class.java, wire).apply { if (lastId != null) header("Last-Event-ID", lastId) }.build()
            val c = http.newBuilder().addNetworkInterceptor(lh.http.ExchangeInterceptor()).build().newCall(req)
            call = c
            coroutineContext.ensureActive()
            if (attempt == 1 || built.bodyBytes > 0) out.send(SseSignal.Sent(maxOf(0L, built.bodyBytes)))
            val started = System.nanoTime()
            val response = try { c.execute() } catch (e: IOException) {
                coroutineContext.ensureActive()
                return Outcome.Dropped(false, e, describe(e))
            }
            return response.use { r ->
                val ttfb = (System.nanoTime() - started) / 1_000_000
                val headers = r.headers.map { it.first to it.second }
                if (r.code == 204) {
                    out.send(SseSignal.Opened(attempt, r.code, r.message, headers, ttfb, wire.snapshot()))
                    out.send(SseSignal.Closed(CloseReason.NO_CONTENT, "server answered 204 No Content: it asks the client not to reconnect"))
                    return@use Outcome.Done
                }
                if (r.code != 200) {
                    out.send(SseSignal.Opened(attempt, r.code, r.message, headers, ttfb, wire.snapshot()))
                    out.send(SseSignal.Failed("unexpected HTTP status ${r.code} ${r.message}".trim(), exchanges = wire.snapshot()))
                    return@use Outcome.Done
                }
                everOpened = true
                out.send(SseSignal.Opened(attempt, r.code, r.message, headers, ttfb, wire.snapshot()))
                val ct = r.header("Content-Type")
                if (ct == null || !ct.lowercase().startsWith("text/event-stream"))
                    out.send(SseSignal.Warning("Content-Type is ${ct ?: "missing"}, expected text/event-stream; parsing anyway"))
                parser.reset()
                readLoop(out, r, c)
            }
        }

        private suspend fun readLoop(out: ProducerScope<SseSignal>, r: okhttp3.Response, c: Call): Outcome {
            val buf = ByteArray(8192)
            try {
                val input = r.body.byteStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) return Outcome.Dropped(true, null, "stream ended")
                    for (item in parser.feed(buf, 0, n)) {
                        when (item) {
                            is SseItem.Comment -> out.send(SseSignal.Comment(item.text, item.atMs))
                            is SseItem.Retry -> out.send(SseSignal.RetryChanged(item.ms))
                            is SseItem.Event -> {
                                out.send(SseSignal.Event(item.event))
                                events++
                                if (limits.maxEvents != null && events >= limits.maxEvents) {
                                    c.cancel()
                                    out.send(SseSignal.Closed(CloseReason.MAX_EVENTS, "received $events event(s), limit reached"))
                                    return Outcome.Done
                                }
                            }
                        }
                    }
                }
            } catch (e: SseProtocolException) {
                c.cancel()
                out.send(SseSignal.Failed(e.message ?: "protocol error", e)); return Outcome.Done
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                return Outcome.Dropped(true, e, describe(e))
            }
        }
    }

    private class Built(val request: Request, val url: String, val bodyBytes: Long)

    private class RequestBuilder(val spec: SseSpec) {
        suspend fun build(out: ProducerScope<SseSignal>): Built {
            val raw = spec.url.trim()
            val url = (if (raw.contains("://")) raw else "http://$raw").toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Invalid URL: ${spec.url}")
            val method = spec.method.trim().uppercase().ifEmpty { "GET" }
            val hs = spec.headers.filter { it.enabled && it.key.isNotBlank() }
            fun has(n: String) = hs.any { it.key.equals(n, ignoreCase = true) }
            val h = Headers.Builder()
            // Content-Length / Transfer-Encoding belong to the client (same rule as the http engine)
            val prepared = lh.http.ConnectionHeaders.prepare(hs.map { it.key to it.value }, if (spec.body is Body.None) 0L else null)
            prepared.notes.forEach { out.send(SseSignal.Warning(it)) }
            for ((k, v) in prepared.headers) h.addUnsafeNonAscii(k.trim(), v)
            if (!has("Accept")) h.add("Accept", "text/event-stream")
            if (!has("Cache-Control")) h.add("Cache-Control", "no-cache")
            var body: RequestBody? = body(hs.firstOrNull { it.key.equals("Content-Type", true) }?.value)
            if ((method == "GET" || method == "HEAD") && body != null) {
                out.send(SseSignal.Warning("$method request cannot carry a body; body ignored")); body = null
            } else if (body == null && method in BODY_REQUIRED) body = ByteArray(0).toRequestBody(null)
            return Built(Request.Builder().url(url).headers(h.build()).method(method, body).build(), url.toString(), body?.contentLength() ?: 0)
        }

        private fun body(userContentType: String?): RequestBody? = when (val b = spec.body) {
            Body.None -> null
            is Body.Text -> b.content.toRequestBody((userContentType ?: b.contentType).toMediaTypeOrNull())
            is Body.Form -> FormBody.Builder().apply { b.fields.filter { it.enabled }.forEach { add(it.key, it.value) } }.build()
            is Body.Multipart -> MultipartBody.Builder().setType(MultipartBody.FORM).apply {
                for (p in b.parts.filter { it.enabled }) {
                    val ct = p.contentType?.toMediaTypeOrNull()
                    if (p.filePath != null) {
                        val f = Path.of(p.filePath)
                        if (!Files.isRegularFile(f)) throw IOException("File not found: ${p.filePath}")
                        addPart(MultipartBody.Part.createFormData(p.name, f.fileName.toString(), f.toFile().asRequestBody(ct ?: "application/octet-stream".toMediaTypeOrNull())))
                    } else addPart(MultipartBody.Part.createFormData(p.name, null, (p.value ?: "").toRequestBody(ct)))
                }
            }.build()
            is Body.File -> {
                val f = Path.of(b.path)
                if (!Files.isRegularFile(f)) throw IOException("File not found: ${b.path}")
                f.toFile().asRequestBody((userContentType ?: "application/octet-stream").toMediaTypeOrNull())
            }
        }
    }

    companion object {
        private val BODY_REQUIRED = setOf("POST", "PUT", "PATCH")

        /** Streaming-friendly client: no read/call timeout (idle streams are normal). */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder().also { lh.http.applyResolver(it, lh.net.ProxyContext.resolver) }
            .also { lh.tls.OkHttpTls.apply(it, lh.model.TlsPolicy.DEFAULT) }
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()

        internal fun describe(e: Throwable): String = when (e) {
            is java.net.UnknownHostException -> "unknown host: ${e.message}"
            is java.net.ConnectException -> "connection failed: ${e.message ?: "refused"}"
            is java.net.SocketTimeoutException -> "timed out: ${e.message ?: ""}".trim()
            else -> e.message?.let { "${e::class.simpleName}: $it" } ?: (e::class.simpleName ?: e.toString())
        }
    }
}
