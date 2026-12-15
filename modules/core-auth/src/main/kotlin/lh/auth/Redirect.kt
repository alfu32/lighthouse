package lh.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

/** Where the authorization server sends the user agent back to (FR-OAUTH-03). */
interface RedirectSource : AutoCloseable {
    val redirectUri: String
    /** Query parameters of the callback (code, state, error, ...). */
    suspend fun awaitCallback(): Map<String, String>
    override fun close() {}
}

fun interface BrowserLauncher {
    /** Returns false if no browser could be opened (the flow then relies on the emitted URL being shown to the user). */
    fun open(url: String): Boolean
}

object NoBrowserLauncher : BrowserLauncher { override fun open(url: String) = false }

/** Opens the URL with the OS URL handler. AWT-free (core libraries and the CLI must not touch AWT); the desktop app wraps this with `AwtBrowserLauncher`. Returns false on failure. */
object SystemBrowserLauncher : BrowserLauncher {
    override fun open(url: String): Boolean {
        val os = System.getProperty("os.name").lowercase()
        val cmd = when {
            "win" in os -> listOf("rundll32", "url.dll,FileProtocolHandler", url)
            "mac" in os -> listOf("open", url)
            else -> listOf("xdg-open", url)
        }
        return runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start(); true }.getOrDefault(false)
    }
}

internal fun parseQuery(raw: String?): Map<String, String> =
    if (raw.isNullOrEmpty()) emptyMap() else Form.decode(raw).toMap()

/** Loopback redirect listener: binds 127.0.0.1 (or ::1) only, handles one callback. */
class LoopbackRedirectListener private constructor(
    private val server: HttpServer,
    private val path: String,
    private val timeoutMs: Long,
) : RedirectSource {
    private val result = CompletableDeferred<Map<String, String>>()
    override val redirectUri: String = "http://${server.address.address.let { if (it is java.net.Inet6Address) "[::1]" else "127.0.0.1" }}:${server.address.port}$path"

    init {
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    private fun handle(ex: HttpExchange) {
        ex.use {
            if (ex.requestURI.path != path) { respond(ex, 404, "Not found"); return }
            val first = result.complete(parseQuery(ex.requestURI.rawQuery))
            respond(ex, 200, if (first) "Authorization received. You can close this window." else "Already handled.")
        }
    }

    private fun respond(ex: HttpExchange, code: Int, text: String) {
        val bytes = "<html><body><p>$text</p></body></html>".toByteArray()
        ex.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    override suspend fun awaitCallback(): Map<String, String> = try {
        withTimeout(timeoutMs) { result.await() }
    } catch (e: TimeoutCancellationException) {
        throw OAuthException("timeout", "No redirect received within ${timeoutMs / 1000}s", cause = e)
    }

    override fun close() = server.stop(0)

    companion object {
        /** [port] 0 picks a free port. Only loopback hosts are accepted. */
        fun start(port: Int = 0, path: String = "/callback", timeoutMs: Long = 300_000, host: String = "127.0.0.1"): LoopbackRedirectListener {
            val addr = InetAddress.getByName(host)
            require(addr.isLoopbackAddress) { "Redirect listener must bind to loopback, got $host" }
            return LoopbackRedirectListener(HttpServer.create(InetSocketAddress(addr, port), 0), path, timeoutMs)
        }
    }
}

/** "Paste the redirected URL" fallback for headless/CI (FR-OAUTH-10). */
class ManualRedirectSource(override val redirectUri: String, private val supplier: suspend () -> String) : RedirectSource {
    override suspend fun awaitCallback(): Map<String, String> {
        val pasted = supplier().trim()
        val query = if (pasted.contains('?')) URI(pasted).rawQuery else pasted.removePrefix("?")
        return parseQuery(query)
    }
}
