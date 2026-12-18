package lh.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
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
    /** Host name put into the redirect URI: `127.0.0.1`, `[::1]` or `localhost` (the socket is always bound to loopback only). */
    advertisedHost: String,
) : RedirectSource {
    private val result = CompletableDeferred<Map<String, String>>()
    override val redirectUri: String = "http://$advertisedHost:${server.address.port}$path"

    init {
        server.createContext("/") { ex -> handle(ex) }
        server.start()
    }

    private fun handle(ex: HttpExchange) {
        ex.use {
            if (ex.requestURI.path != path) { respond(ex, 404, "Not found"); return }
            val params = parseQuery(ex.requestURI.rawQuery)
            // a bare visit (a prefetch, someone opening the address) must not end the wait
            if (params.isEmpty()) { respond(ex, 400, "This address receives the result of a sign-in. It was opened without one."); return }
            val first = result.complete(params)
            val failed = params["error"]
            respond(ex, 200, when {
                !first -> "Already handled."
                failed != null -> "Sign-in failed: $failed. Return to Lighthouse for details; you can close this window."
                else -> "Sign-in finished. You can close this window and return to Lighthouse."
            })
        }
    }

    private fun respond(ex: HttpExchange, code: Int, text: String) {
        val bytes = "<html><head><title>Lighthouse</title></head><body><p>${text.replace("&", "&amp;").replace("<", "&lt;")}</p></body></html>".toByteArray()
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
        /**
         * [port] 0 picks a free port. Only loopback hosts are accepted. With host `localhost` the redirect URI says `localhost`
         * (some providers accept only that spelling) while the socket is bound to 127.0.0.1.
         */
        fun start(port: Int = 0, path: String = "/callback", timeoutMs: Long = 300_000, host: String = "127.0.0.1"): LoopbackRedirectListener {
            val named = host.removePrefix("[").removeSuffix("]").lowercase()
            val addr = if (named == "localhost") InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)) else InetAddress.getByName(host)
            require(addr.isLoopbackAddress) { "Redirect listener must bind to loopback, got $host" }
            val label = if (named == "localhost") "localhost" else if (addr is java.net.Inet6Address) "[::1]" else "127.0.0.1"
            return LoopbackRedirectListener(HttpServer.create(InetSocketAddress(addr, port), 0), path, timeoutMs, label)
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

/**
 * Waits for the loopback listener and for a pasted redirect URL at the same time (the desktop app offers both): whichever
 * arrives first wins. The redirect URI sent to the provider is the listener's.
 */
class EitherRedirectSource(private val listener: RedirectSource, private val pasted: suspend () -> String) : RedirectSource {
    override val redirectUri: String get() = listener.redirectUri
    override suspend fun awaitCallback(): Map<String, String> = kotlinx.coroutines.coroutineScope {
        val a = async { listener.awaitCallback() }
        val b = async { ManualRedirectSource(redirectUri, pasted).awaitCallback() }
        try {
            kotlinx.coroutines.selects.select<Map<String, String>> { a.onAwait { it }; b.onAwait { it } }
        } finally { a.cancel(); b.cancel() }
    }
    override fun close() = listener.close()
}
