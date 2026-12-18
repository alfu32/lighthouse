package lh.http

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import lh.exec.Capability
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.HttpOptions
import lh.model.TlsPolicy
import lh.tls.OkHttpTls
import lh.tls.TlsErrors
import lh.tls.TlsLayers
import javax.net.ssl.KeyManager
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import java.io.IOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.ProxySelector
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * `http` protocol engine (FR-HTTP-01..12). Stateless per request; connection pool, cookie jar and TLS material
 * live on the instance, so create one engine per isolated run. Registered via ServiceLoader with default config.
 */
class HttpEngine(val config: HttpEngineConfig = HttpEngineConfig()) : ProtocolEngine, AutoCloseable {
    override val id: String = "http"
    override val capabilities: Set<Capability> = setOf(Capability.SCRIPT_HOOKS, Capability.MOCKABLE)

    private val basePolicy: TlsPolicy = basePolicy(config)
    private val keyManagers: Array<KeyManager>? =
        if (config.tls.clientCerts.isEmpty()) null else arrayOf(HostKeyManager(config.tls.clientCerts.map(::loadClientCert)))
    private val client: OkHttpClient = buildClient(config, basePolicy, keyManagers)

    /**
     * The trust policy of one request: the runner's resolved policy ([ResolvedRequest.tls]) when present, otherwise the engine's base
     * policy with the request's own options (`verifyTls`, `tls`) on top.
     */
    private fun policyFor(request: ResolvedRequest, o: HttpOptions): TlsPolicy {
        request.tls?.let { return it }
        var p = basePolicy
        o.tls?.let { t ->
            p = p.copy(
                verify = t.verify ?: p.verify,
                useSystemStore = t.useSystemStore ?: p.useSystemStore,
                trustedCerts = (p.trustedCerts + t.trustedCerts.map { TlsLayers.absolute(it, null) }).distinct(),
            )
        }
        if (o.tls?.verify == null) o.verifyTls?.let { p = p.copy(verify = it) }
        return p
    }

    /**
     * Per-request overrides (HttpOptions). Derived clients share the base client's connection pool and dispatcher;
     * OkHttp keys pooled connections by address (proxy, TLS factory), so differently configured requests never share a connection.
     * `timeoutMs` replaces the engine's per-hop call timeout (total time incl. body download).
     */
    private fun clientFor(o: HttpOptions, policy: TlsPolicy, proxyOverride: lh.net.ProxyResolver? = null): OkHttpClient {
        val tlsOverride = policy != basePolicy
        if (o.timeoutMs == null && o.proxy == null && !tlsOverride && proxyOverride == null) return client
        val b = client.newBuilder()
        o.timeoutMs?.let {
            require(it >= 0) { "timeoutMs must be >= 0" }
            b.callTimeout(it, TimeUnit.MILLISECONDS)
        }
        if (tlsOverride) OkHttpTls.apply(b, policy, keyManagers)
        if (proxyOverride != null) applyResolver(b, proxyOverride)
        o.proxy?.let { applyProxy(b, parseProxyUrl(it, config.proxy)) }
        return b.build()
    }

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
        emit(ExecEvent.Started(request.request.name))
        val spec = request.request.http
        if (spec == null) {
            emit(ExecEvent.Failed("Request '${request.request.name}' has no http section"))
            return@flow
        }
        val log = ExchangeLog()
        val events: List<ExecEvent> = try {
            runCancellable { calls -> perform(request, spec, calls, log) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val target = runCatching { java.net.URI(spec.url.trim()) }.getOrNull()
            val port = target?.let { if (it.port > 0) it.port else 443 } ?: -1
            listOf(TlsErrors.failedEvent(e, target?.host, port, describe(e)).copy(exchanges = log.snapshot()))
        }
        events.forEach { emit(it) }
        if (events.none { it is ExecEvent.Failed }) emit(ExecEvent.Completed)
    }

    override fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    // ---- internals ------------------------------------------------------------------------------------------------

    /** Tracks the in-flight OkHttp call so coroutine cancellation can abort blocking IO. */
    private class Calls {
        @Volatile var current: Call? = null
        @Volatile var cancelled = false
        fun cancelAll() { cancelled = true; current?.cancel() }
    }

    private suspend fun <T> runCancellable(block: (Calls) -> T): T = coroutineScope {
        val calls = Calls()
        val worker = async(Dispatchers.IO) { block(calls) }
        try {
            worker.await()
        } catch (e: CancellationException) {
            calls.cancelAll()
            throw e
        }
    }

    private fun perform(request: ResolvedRequest, spec: lh.model.HttpSpec, calls: Calls, exchanges: ExchangeLog): List<ExecEvent> {
        val out = mutableListOf<ExecEvent>()
        val factory = RequestFactory(config, spec)
        val collector = TimingCollector()
        val opts = spec.options
        val policy = policyFor(request, opts)
        // the runner logs this itself when it resolved the policy; direct engine use still gets the line
        if (!policy.verify && request.tls == null) out += ExecEvent.Log("warn", TlsPolicy.VERIFY_DISABLED_WARNING)
        val http = clientFor(opts, policy, request.proxy)
        val follow = opts.followRedirects ?: config.followRedirects
        val maxRedirects = opts.maxRedirects ?: config.maxRedirects
        val redirectUrls = mutableListOf<String>()
        var url: HttpUrl = factory.initialUrl()
        var method = factory.method()
        var useBody = true
        var dropSensitive = false
        var hops = 0
        var sentReported = false

        while (true) {
            if (calls.cancelled) throw IOException("Canceled")
            val body = if (useBody) factory.body(method) else null
            if (!sentReported) {
                out += ExecEvent.Sent(runCatching { body?.contentLength() ?: 0L }.getOrDefault(-1L).coerceAtLeast(0))
                sentReported = true
            }
            val typed = factory.headers(url, dropSensitive).let { h ->
                if (body == null) h.newBuilder().removeAll("Content-Type").build() else h
            }
            val prepared = ConnectionHeaders.prepare(typed.map { it.first to it.second }, body?.let { runCatching { it.contentLength() }.getOrDefault(-1L) }?.takeIf { it >= 0 } ?: if (body == null) 0L else null)
            val headers = okhttp3.Headers.Builder().apply { prepared.headers.forEach { (k, v) -> addUnsafeNonAscii(k, v) } }.build()
            val call = http.newCall(factory.build(url, method, body, headers, collector, exchanges, HeaderPlan(prepared.headers, prepared.notes)))
            calls.current = call
            val response = call.execute()
            val status = response.code
            val location = response.header("Location")
            val redirect = status in setOf(301, 302, 303, 307, 308) && location != null

            if (redirect && follow) {
                if (hops >= maxRedirects) {
                    response.close()
                    throw IOException("Too many redirects (max $maxRedirects)")
                }
                val next = response.request.url.resolve(location!!) ?: run {
                    response.close()
                    throw IOException("Invalid redirect location: $location")
                }
                out += ExecEvent.Log("info", "redirect: $status $url -> $next")
                redirectUrls += next.toString()
                response.close()
                hops++
                val toGet = status == 303 && method != "HEAD" ||
                    (status == 301 || status == 302) && method == "POST" && !config.preserveMethodOnRedirect
                if (toGet) { method = "GET"; useBody = false }
                if (next.host != url.host || next.port != url.port || next.scheme != url.scheme) dropSensitive = true
                url = next
                continue
            }

            factory.warnings().forEach { out += ExecEvent.Log("warn", it) }
            out += readResponse(response, collector, calls, out, redirectUrls.toList(), exchanges)
            return out
        }
    }

    private fun readResponse(response: Response, collector: TimingCollector, calls: Calls, log: MutableList<ExecEvent>, redirects: List<String>, exchanges: ExchangeLog): ExecEvent {
        response.use { r ->
            val head = r.headers.map { it.first to it.second }
            val encodings = r.headers("Content-Encoding").flatMap { it.split(',') }
                .map { it.trim().lowercase() }.filter { it.isNotEmpty() && it != "identity" }
            val decodable = config.decompress && encodings.isNotEmpty() && encodings.all { it in SUPPORTED_ENCODINGS }
            if (config.decompress && encodings.isNotEmpty() && !decodable) {
                log += ExecEvent.Log("warn", "unsupported Content-Encoding '${encodings.joinToString()}'; body left encoded")
            }
            var spillPath: Path? = null
            var spillOut: OutputStream? = null
            val mem = java.io.ByteArrayOutputStream()
            val preview = java.io.ByteArrayOutputStream()
            var total = 0L
            val rb = r.body
            val stream = rb.byteStream().let { if (decodable) decodeStream(it, encodings) else it }
            try {
                val buf = ByteArray(64 * 1024)
                while (true) {
                    if (calls.cancelled) throw IOException("Canceled")
                    val n = stream.read(buf)
                    if (n < 0) break
                    total += n
                    if (spillOut != null) {
                        spillOut.write(buf, 0, n)
                        if (preview.size() < config.previewBytes) preview.write(buf, 0, minOf(n, config.previewBytes - preview.size()))
                    } else {
                        mem.write(buf, 0, n)
                        if (total > config.spillThresholdBytes) {
                            Files.createDirectories(config.spillDir)
                            val p = Files.createTempFile(config.spillDir, "lh-body-", ".bin")
                            spillPath = p
                            spillOut = Files.newOutputStream(p).buffered()
                            val all = mem.toByteArray()
                            spillOut.write(all)
                            preview.write(all, 0, minOf(all.size, config.previewBytes))
                            mem.reset()
                        }
                    }
                }
            } finally {
                spillOut?.close()
                stream.close()
            }
            val bodyBytes = if (spillPath != null) preview.toByteArray() else mem.toByteArray()
            if (spillPath != null) log += ExecEvent.Log("info", "body-file: ${spillPath.toAbsolutePath()} size=$total")
            return ExecEvent.Response(
                HttpResponse(
                    status = r.code,
                    statusText = r.message,
                    headers = head,
                    body = bodyBytes,
                    timings = collector.snapshot(),
                    sizeBytes = total,
                    bodyFile = spillPath?.toAbsolutePath()?.toString(),
                    redirects = redirects,
                    exchanges = exchanges.snapshot(),
                ),
            )
        }
    }

    private fun describe(e: Throwable): String = connectionLost(e) ?: when (e) {
        is UnknownHostException -> "Could not resolve host: ${e.message}"
        is SocketTimeoutException -> "Request timed out: ${e.message}"
        is ConnectException -> "Connection failed: ${e.message}"
        is SSLException -> "TLS error: ${e.message}"
        // proxy failures read differently from origin failures (the desktop offers Preferences > Proxy for them)
        is IOException -> if (e.message == "Failed to authenticate with proxy") "Proxy authentication required (407): the proxy rejected the configured credentials, or none are set"
        else if (e.message?.startsWith("Unexpected response code for CONNECT") == true) "The proxy refused the tunnel: ${e.message}"
        else if (e.message?.contains("timeout", true) == true) "Request timed out: ${e.message}" else (e.message ?: e.toString())
        else -> e.message ?: e.toString()
    }

    private companion object {
        /** Plain words for a connection that ended unexpectedly (a bare `java.io.EOFException`, "unexpected end of stream", resets); null for other errors. */
        fun connectionLost(e: Throwable): String? {
            val chain = generateSequence(e) { it.cause?.takeIf { c -> c !== it } }.take(8).toList()
            val msg = e.message.orEmpty()
            return when {
                chain.any { it is javax.net.ssl.SSLException } -> null
                e is java.net.ProtocolException && msg.startsWith("unexpected end of stream") ->
                    "The server closed the connection while sending the response body, so the body is incomplete."
                e is java.io.EOFException && msg.contains("ZLIB", true) -> "The compressed response body ended early ($msg)."
                e is java.util.zip.ZipException -> "The response body could not be decompressed ($msg)."
                msg.startsWith("unexpected end of stream") || e is java.io.EOFException || chain.any { it is java.io.EOFException } ->
                    "The server closed the connection before sending a response. It may have dropped an idle connection, or rejected the request; try sending again."
                e is okhttp3.internal.http2.StreamResetException -> "The server reset the HTTP/2 stream (${msg.removePrefix("stream was reset: ")}) before the response was complete."
                e is java.net.SocketException && (msg.contains("reset", true) || msg.contains("broken pipe", true)) ->
                    "The connection was closed by the server while the request was being sent (${msg.trim()})."
                else -> null
            }
        }

        fun basePolicy(cfg: HttpEngineConfig): TlsPolicy {
            val p = cfg.trust ?: TlsPolicy.DEFAULT
            return p.copy(
                verify = p.verify && cfg.tls.verify,
                trustedCerts = (p.trustedCerts + cfg.tls.caCertPem.map { it.toAbsolutePath().normalize().toString() }).distinct(),
            )
        }

        fun buildClient(cfg: HttpEngineConfig, policy: TlsPolicy, keyManagers: Array<KeyManager>?): OkHttpClient {
            val b = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(cfg.connectTimeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(cfg.readTimeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(cfg.writeTimeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(cfg.callTimeoutMs, TimeUnit.MILLISECONDS)
                .protocols(if (cfg.http2) listOf(Protocol.HTTP_2, Protocol.HTTP_1_1) else listOf(Protocol.HTTP_1_1))
                .addNetworkInterceptor(ExchangeInterceptor())
                .eventListenerFactory(EventListener.Factory { call ->
                    TimingListener(call.request().tag(TimingCollector::class.java) ?: TimingCollector())
                })
            b.cookieJar(cfg.cookieStore?.let(::StoreCookieJar) ?: okhttp3.CookieJar.NO_COOKIES)

            applyProxy(b, cfg.proxy)

            OkHttpTls.apply(b, policy, keyManagers)
            if (cfg.tls.protocols != null || cfg.tls.cipherSuites != null) b.connectionSpecs(connectionSpecs(cfg.tls))
            return b.build()
        }
    }
}

/** Applies [proxy] to [b] (selector + authenticator). Shared by the base client and per-request overrides. */
internal fun applyProxy(b: OkHttpClient.Builder, proxy: ProxyOptions) {
    when (proxy) {
        ProxyOptions.None -> b.proxy(java.net.Proxy.NO_PROXY)
        is ProxyOptions.Resolved -> applyResolver(b, proxy.resolver)
        ProxyOptions.System -> b.proxySelector(ProxySelector.getDefault() ?: object : ProxySelector() {
            override fun select(uri: java.net.URI?) = listOf(java.net.Proxy.NO_PROXY)
            override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: IOException?) {}
        })
        is ProxyOptions.Manual -> {
            b.proxySelector(ConfiguredProxySelector(proxy))
            if (proxy.username != null && proxy.password != null) {
                if (proxy.type == ProxyType.HTTP) b.proxyAuthenticator(httpProxyAuthenticator(proxy.username, proxy.password))
                else SocksAuth.register(proxy.host, proxy.port, proxy.username, proxy.password)
            }
        }
    }
}

/**
 * Parses a per-request proxy URL: `http://[user:pass@]host[:port]` (also `https://`, treated as a plain HTTP proxy),
 * `socks5://...` (`socks`, `socks4`, `socks5h` accepted), or `none`/`direct`/empty for no proxy.
 * The engine's configured no-proxy list is kept when the engine proxy is [ProxyOptions.Manual].
 */
internal fun parseProxyUrl(raw: String, engineProxy: ProxyOptions): ProxyOptions {
    val t = raw.trim()
    if (t.isEmpty() || t.equals("none", true) || t.equals("direct", true)) return ProxyOptions.None
    val uri = try { java.net.URI(if ("://" in t) t else "http://$t") } catch (e: Exception) { throw IllegalArgumentException("Invalid proxy URL: $raw") }
    val scheme = uri.scheme?.lowercase() ?: throw IllegalArgumentException("Invalid proxy URL: $raw")
    val host = uri.host ?: throw IllegalArgumentException("Invalid proxy URL (no host): $raw")
    val type = when (scheme) {
        "http", "https" -> ProxyType.HTTP
        "socks", "socks4", "socks5", "socks5h" -> ProxyType.SOCKS
        else -> throw IllegalArgumentException("Unsupported proxy scheme '$scheme' in: $raw")
    }
    val port = if (uri.port > 0) uri.port else when (scheme) { "https" -> 443; "http" -> 8080; else -> 1080 }
    val (user, pass) = uri.userInfo?.split(':', limit = 2)?.let { it[0] to it.getOrNull(1) } ?: (null to null)
    return ProxyOptions.Manual(type, host, port, user, pass, (engineProxy as? ProxyOptions.Manual)?.noProxy ?: emptyList())
}
