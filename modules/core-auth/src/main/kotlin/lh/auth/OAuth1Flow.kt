package lh.auth

import java.time.Clock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Temporary credentials of the first leg (RFC 5849 §2.1). */
data class OAuth1Temporary(val token: String, val secret: String, val callbackConfirmed: Boolean)

/** The endpoints and client identity of a three-legged OAuth 1.0a flow. */
data class OAuth1Config(
    val consumerKey: String, val consumerSecret: String = "", val signatureMethod: String = "HMAC-SHA1", val privateKeyPem: String = "",
    val requestTokenUrl: String, val authorizeUrl: String, val accessTokenUrl: String, val realm: String = "",
) {
    /** Cache id of the stored token. */
    val id: String get() = "oauth1:" + Codec.hex(Codec.digest("SHA-256", listOf(consumerKey, accessTokenUrl).joinToString("\u0000").toByteArray())).take(16)
}

/**
 * The OAuth 1.0a token dance (RFC 5849 §2): request token, user authorization in a browser, access token. The access token
 * comes back as a [TokenSet] (`accessToken` = `oauth_token`, `tokenSecret` = `oauth_token_secret`) so it is stored and
 * looked up exactly like OAuth 2.0 tokens.
 */
class OAuth1Flows(private val http: TokenHttp, private val clock: Clock = Clock.systemUTC(), private val allowInsecure: Boolean = false) {
    private fun params(c: OAuth1Config, token: String = "", tokenSecret: String = "", callback: String = "", verifier: String = "") = OAuth1.Params(
        c.consumerKey, c.consumerSecret, token, tokenSecret, c.signatureMethod.ifEmpty { "HMAC-SHA1" }, c.privateKeyPem,
        OAuth1.Placement.HEADER, c.realm, callback, verifier,
    )

    private suspend fun post(c: OAuth1Config, url: String, p: OAuth1.Params, what: String): Map<String, String> {
        EndpointPolicy.require(url, allowInsecure)
        val req = AuthRequest("POST", url)
        OAuth1.apply(req, p, clock.instant())
        val resp = http.send(TokenHttpRequest("POST", url, listOf("Authorization" to req.header("Authorization")!!, "Accept" to "application/x-www-form-urlencoded, */*", "Content-Type" to "application/x-www-form-urlencoded"), ""))
        if (resp.status !in 200..299) throw OAuthException(what + "_failed", "HTTP ${resp.status}: ${resp.body.take(300)}", status = resp.status)
        return Form.decode(resp.body.trim()).toMap()
    }

    /** First leg. [callback] is the redirect URL, or `oob` for out-of-band verifier entry. */
    suspend fun requestToken(c: OAuth1Config, callback: String): OAuth1Temporary {
        val r = post(c, c.requestTokenUrl, params(c, callback = callback), "request_token")
        val t = r["oauth_token"]?.takeIf { it.isNotEmpty() } ?: throw OAuthException("invalid_response", "Missing oauth_token in the request token response")
        return OAuth1Temporary(t, r["oauth_token_secret"].orEmpty(), r["oauth_callback_confirmed"] == "true")
    }

    fun authorizeUrl(c: OAuth1Config, temporaryToken: String): String =
        c.authorizeUrl + (if (c.authorizeUrl.contains('?')) "&" else "?") + "oauth_token=" + Form.enc(temporaryToken)

    /** Third leg. */
    suspend fun accessToken(c: OAuth1Config, temp: OAuth1Temporary, verifier: String): TokenSet {
        val r = post(c, c.accessTokenUrl, params(c, temp.token, temp.secret, verifier = verifier), "access_token")
        val t = r["oauth_token"]?.takeIf { it.isNotEmpty() } ?: throw OAuthException("invalid_response", "Missing oauth_token in the access token response")
        val now = clock.millis()
        return TokenSet(
            accessToken = t, tokenType = "OAuth", tokenSecret = r["oauth_token_secret"].orEmpty(), obtainedAt = now,
            expiresAt = r["oauth_expires_in"]?.toLongOrNull()?.let { now + it * 1000 },
        )
    }

    /**
     * The whole dance. With a [redirect] source (loopback listener) the callback URL is its `redirectUri`; with
     * [pasteVerifier] the flow is out-of-band (`oob`) and asks the user for the verifier the provider displays.
     */
    fun authorize(c: OAuth1Config, redirect: RedirectSource?, browser: BrowserLauncher, pasteVerifier: (suspend () -> String)? = null): Flow<FlowEvent> = flow {
        val oob = redirect == null
        if (oob && pasteVerifier == null) throw OAuthException("invalid_config", "OAuth 1.0 needs a redirect listener or a verifier to paste")
        val temp = requestToken(c, redirect?.redirectUri ?: "oob")
        val url = authorizeUrl(c, temp.token)
        emit(FlowEvent.AuthorizeUrl(url, temp.token, null))
        browser.open(url)
        val verifier: String
        if (redirect != null) {
            val cb = redirect.awaitCallback()
            if (cb["oauth_token"] != null && cb["oauth_token"] != temp.token) throw OAuthException("invalid_state", "The callback carried a different oauth_token than the one requested")
            verifier = cb["oauth_verifier"]?.takeIf { it.isNotEmpty() }
                ?: throw OAuthException(if (cb["denied"] != null) "access_denied" else "invalid_response", "The callback carried no oauth_verifier")
        } else verifier = pasteVerifier!!().trim().let { v -> if (v.contains("oauth_verifier=")) Form.decode(v.substringAfter('?')).toMap()["oauth_verifier"].orEmpty() else v }
        if (verifier.isEmpty()) throw OAuthException("invalid_response", "No verifier given")
        emit(FlowEvent.Completed(accessToken(c, temp, verifier)))
    }
}
