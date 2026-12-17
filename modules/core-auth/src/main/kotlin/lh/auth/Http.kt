package lh.auth

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Minimal HTTP request used for token/discovery/JWKS/userinfo calls (kept separate from http-engine on purpose). */
data class TokenHttpRequest(
    val method: String = "POST",
    val url: String,
    val headers: List<Pair<String, String>> = emptyList(),
    val body: String? = null,
)

data class TokenHttpResponse(val status: Int, val headers: List<Pair<String, String>>, val body: String) {
    fun header(name: String): String? = headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
}

fun interface TokenHttp {
    suspend fun send(request: TokenHttpRequest): TokenHttpResponse
}

/** Default [TokenHttp] on the JDK client. Redirects are not followed (tokens must not leak to other hosts). */
class JdkTokenHttp(
    private val client: HttpClient = lh.net.ProxyContext.configure(HttpClient.newBuilder()).followRedirects(HttpClient.Redirect.NEVER).build(),
    private val timeout: Duration = Duration.ofSeconds(30),
) : TokenHttp {
    companion object {
        /**
         * A client that judges server certificates by [policy] (FR-TLS): the same trust decision as every protocol engine, for
         * discovery, token, JWKS, device and revocation calls. Redirects are not followed.
         */
        fun withPolicy(policy: lh.model.TlsPolicy, timeout: Duration = Duration.ofSeconds(30)): JdkTokenHttp =
            JdkTokenHttp(lh.net.ProxyContext.configure(HttpClient.newBuilder()).followRedirects(HttpClient.Redirect.NEVER).sslContext(lh.tls.TlsTrust.cached(policy).sslContext).build(), timeout)
    }

    override suspend fun send(request: TokenHttpRequest): TokenHttpResponse = withContext(Dispatchers.IO) {
        lh.net.ProxyContext.requireHttpProxySupport(request.url)
        val builder = HttpRequest.newBuilder(URI.create(request.url)).timeout(timeout)
        request.headers.forEach { (k, v) -> builder.header(k, v) }
        val publisher = request.body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
        builder.method(request.method.uppercase(), publisher)
        val resp = try {
            client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        } catch (e: java.io.IOException) {
            // With a proxy login installed the JDK client rejects an origin 401 that has no WWW-Authenticate header; a 401 is an answer, not a failure.
            if (e.message?.startsWith("WWW-Authenticate header missing") == true) return@withContext TokenHttpResponse(401, emptyList(), "")
            val uri = runCatching { URI.create(request.url) }.getOrNull()
            val port = uri?.let { if (it.port > 0) it.port else 443 } ?: -1
            val f = lh.tls.TlsErrors.failureOf(e, uri?.host, port) ?: throw e
            throw OAuthException("tls_error", f.message, cause = e, tlsFailure = f)
        }
        TokenHttpResponse(
            status = resp.statusCode(),
            headers = resp.headers().map().flatMap { (k, vs) -> vs.map { k to it } },
            body = resp.body().orEmpty(),
        )
    }
}
