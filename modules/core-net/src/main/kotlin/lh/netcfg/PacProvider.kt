package lh.netcfg

import lh.net.PacEvaluator
import lh.script.ScriptEngine
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/** Fetches PAC script text. Replaceable in tests. */
fun interface PacFetcher { fun fetch(source: String): String }

/** Loads from a local file or an http(s) URL; the URL is fetched DIRECT (never through the proxy the script chooses), 1 MiB cap. */
class DefaultPacFetcher(
    private val maxBytes: Int = MAX_BYTES,
    private val timeout: Duration = Duration.ofSeconds(10),
    private val sslContext: javax.net.ssl.SSLContext? = null,
) : PacFetcher {
    override fun fetch(source: String): String {
        val s = source.trim()
        if (s.startsWith("http://", true) || s.startsWith("https://", true)) return fetchUrl(s)
        val path = Path.of(if (s.startsWith("file:", true)) URI(s).path else s)
        if (!Files.isRegularFile(path)) throw IOException("PAC file not found: $path")
        if (Files.size(path) > maxBytes) throw IOException("PAC file is larger than ${maxBytes / 1024} KiB")
        return Files.readString(path)
    }

    private fun fetchUrl(url: String): String {
        val client = HttpClient.newBuilder().proxy(java.net.ProxySelector.of(null)) // NO proxy: direct, whatever the JVM default is
            .followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(timeout).also { b -> sslContext?.let(b::sslContext) }.build()
        val req = HttpRequest.newBuilder(URI(url)).timeout(timeout).header("Accept", "application/x-ns-proxy-autoconfig, */*").GET().build()
        val resp = client.send(req, HttpResponse.BodyHandlers.ofInputStream())
        resp.body().use { body ->
            if (resp.statusCode() !in 200..299) throw IOException("PAC download failed: HTTP ${resp.statusCode()}")
            val declared = resp.headers().firstValueAsLong("Content-Length").orElse(-1)
            if (declared > maxBytes) throw IOException("PAC script is larger than ${maxBytes / 1024} KiB")
            val bytes = body.readNBytes(maxBytes + 1)
            if (bytes.size > maxBytes) throw IOException("PAC script is larger than ${maxBytes / 1024} KiB")
            return String(bytes, Charsets.UTF_8)
        }
    }

    companion object { const val MAX_BYTES = 1 shl 20 }
}

/**
 * The PAC script of the current settings: loaded lazily, cached for [refreshMinutes], replaceable by [reload]. A failed refresh keeps
 * the previous script (and says so in [status]); a failed first load makes every lookup fail with the load error.
 */
class PacProvider(
    val source: String,
    private val engine: () -> ScriptEngine,
    private val fetcher: PacFetcher = DefaultPacFetcher(),
    private val dns: PacDns = SystemPacDns(),
    private val refreshMinutes: Int = 60,
    private val clock: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
    /** After a failed first load, lookups fail with the same error for this long instead of fetching again (0: fetch every time). */
    private val failedLoadRetryMs: Long = 0,
) : PacEvaluator {
    private class Loaded(val script: PacScript, val at: Long, val bytes: Int)
    private val loaded = AtomicReference<Loaded?>()
    @Volatile var status: String = "not loaded yet"
        private set
    private var failure: Pair<Long, IOException>? = null

    @Synchronized fun reload() {
        try {
            val text = fetcher.fetch(source)
            loaded.set(Loaded(PacScript(text, engine(), dns, log = log), clock(), text.length))
            failure = null
            status = "loaded ${text.length} bytes"
        } catch (e: Exception) {
            status = "load failed: ${e.message}"
            if (loaded.get() == null) {
                val err = IOException("PAC script could not be loaded from $source: ${e.message}", e)
                failure = clock() to err
                throw err
            }
            log("PAC refresh failed, keeping the previous script: ${e.message}")
            loaded.set(loaded.get()!!.let { Loaded(it.script, clock(), it.bytes) })
        }
    }

    private fun current(): PacScript {
        val l = loaded.get()
        if (l == null) failure?.let { (at, err) -> if (clock() - at < failedLoadRetryMs) throw err }
        if (l == null || clock() - l.at > refreshMinutes.coerceAtLeast(1) * 60_000L) reload()
        return loaded.get()!!.script
    }

    override fun findProxyForUrl(url: String, host: String) =
        runCatching { current() }.fold({ it.findProxyForUrl(url, host) }, { Result.failure(it) })
}
