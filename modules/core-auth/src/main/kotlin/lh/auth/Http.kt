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
    private val client: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
    private val timeout: Duration = Duration.ofSeconds(30),
) : TokenHttp {
    override suspend fun send(request: TokenHttpRequest): TokenHttpResponse = withContext(Dispatchers.IO) {
        val builder = HttpRequest.newBuilder(URI.create(request.url)).timeout(timeout)
        request.headers.forEach { (k, v) -> builder.header(k, v) }
        val publisher = request.body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()
        builder.method(request.method.uppercase(), publisher)
        val resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        TokenHttpResponse(
            status = resp.statusCode(),
            headers = resp.headers().map().flatMap { (k, vs) -> vs.map { k to it } },
            body = resp.body().orEmpty(),
        )
    }
}
