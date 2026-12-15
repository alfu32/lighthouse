package lh.auth

import java.security.SecureRandom
import java.time.Clock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.last

/** Progress and result events of an OAuth flow. Failures are thrown as [OAuthException] from the Flow. */
sealed interface FlowEvent {
    data class Info(val message: String) : FlowEvent
    data class AuthorizeUrl(val url: String, val state: String, val nonce: String?) : FlowEvent
    data class AwaitingRedirect(val redirectUri: String) : FlowEvent
    data class DevicePrompt(val userCode: String, val verificationUri: String, val verificationUriComplete: String?, val expiresInSec: Long, val intervalSec: Long) : FlowEvent
    data class Polling(val attempt: Int) : FlowEvent
    data class Completed(val tokens: TokenSet) : FlowEvent
}

fun interface Sleeper { suspend fun sleep(ms: Long) }

/** Collects the flow and returns the final tokens. */
suspend fun Flow<FlowEvent>.awaitTokens(): TokenSet =
    (last() as? FlowEvent.Completed)?.tokens ?: throw OAuthException("no_result", "Flow ended without tokens")

/** Optional ID-token check after the code exchange; throws via [OAuthException] on failure. */
fun interface IdTokenCheck { suspend fun check(idToken: String, accessToken: String, code: String?, nonce: String?): IdTokenResult }

/** OAuth 2.0 grant state machines as testable Flows (FR-OAUTH-01). */
class OAuthFlows(
    http: TokenHttp,
    private val clock: Clock = Clock.systemUTC(),
    private val sleeper: Sleeper = Sleeper { delay(it) },
    private val random: SecureRandom = SecureRandom(),
    allowInsecure: Boolean = false,
) {
    private val ep = TokenEndpointClient(http, clock, allowInsecure)
    private val insecure = allowInsecure

    fun clientCredentials(config: OAuthConfig): Flow<FlowEvent> = flow {
        emit(FlowEvent.Completed(ep.token(config, listOf("grant_type" to "client_credentials"))))
    }

    /** Deprecated grant (RFC 9700); kept for legacy systems. */
    fun password(config: OAuthConfig, username: String, password: String): Flow<FlowEvent> = flow {
        emit(FlowEvent.Completed(ep.token(config, listOf("grant_type" to "password", "username" to username, "password" to password))))
    }

    fun refresh(config: OAuthConfig, refreshToken: String): Flow<FlowEvent> = flow {
        val t = ep.token(config, listOf("grant_type" to "refresh_token", "refresh_token" to refreshToken))
        // RFC 6749 §6: the server may omit a new refresh token; the old one stays valid.
        emit(FlowEvent.Completed(if (t.refreshToken == null) t.copy(refreshToken = refreshToken) else t))
    }

    /** RFC 7523 §2.1. [assertion] is a signed JWT (see [Jwt.sign]). */
    fun jwtBearer(config: OAuthConfig, assertion: String): Flow<FlowEvent> = flow {
        emit(FlowEvent.Completed(ep.token(config, listOf("grant_type" to "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion" to assertion))))
    }

    /** RFC 8693. */
    fun tokenExchange(
        config: OAuthConfig, subjectToken: String,
        subjectTokenType: String = "urn:ietf:params:oauth:token-type:access_token",
        requestedTokenType: String? = null, actorToken: String? = null, actorTokenType: String? = null,
    ): Flow<FlowEvent> = flow {
        val p = mutableListOf("grant_type" to "urn:ietf:params:oauth:grant-type:token-exchange", "subject_token" to subjectToken, "subject_token_type" to subjectTokenType)
        requestedTokenType?.let { p += "requested_token_type" to it }
        actorToken?.let { p += "actor_token" to it }
        actorTokenType?.let { p += "actor_token_type" to it }
        emit(FlowEvent.Completed(ep.token(config, p)))
    }

    /** RFC 8628. */
    fun deviceAuthorization(config: OAuthConfig): Flow<FlowEvent> = flow {
        val endpoint = config.deviceAuthorizationEndpoint ?: throw OAuthException("invalid_config", "No device authorization endpoint")
        val dev = ep.post(config, endpoint, emptyList())
        val deviceCode = dev["device_code"]?.str() ?: throw OAuthException("invalid_response", "Missing device_code")
        val userCode = dev["user_code"]?.str() ?: throw OAuthException("invalid_response", "Missing user_code")
        val uri = (dev["verification_uri"] ?: dev["verification_url"])?.str() ?: throw OAuthException("invalid_response", "Missing verification_uri")
        val expiresIn = dev["expires_in"]?.str()?.toLongOrNull() ?: 600
        var interval = dev["interval"]?.str()?.toLongOrNull() ?: 5
        emit(FlowEvent.DevicePrompt(userCode, uri, dev["verification_uri_complete"]?.str(), expiresIn, interval))
        val deadline = clock.millis() + expiresIn * 1000
        var attempt = 0
        while (true) {
            sleeper.sleep(interval * 1000)
            if (clock.millis() >= deadline) throw OAuthException("expired_token", "Device code expired")
            emit(FlowEvent.Polling(++attempt))
            try {
                val t = ep.token(config, listOf("grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "device_code" to deviceCode), includeScope = false)
                emit(FlowEvent.Completed(t))
                return@flow
            } catch (e: OAuthException) {
                when (e.error) {
                    "authorization_pending" -> {}
                    "slow_down" -> interval += 5
                    else -> throw e // access_denied, expired_token, ...
                }
            }
        }
    }

    /**
     * Authorization code (+PKCE). [redirect] is a loopback listener or manual-paste source.
     * Pass [nonce]/[idTokenCheck] for OIDC; [extraAuthorizeParams] carry prompt/login_hint/acr_values/max_age.
     */
    fun authorizationCode(
        config: OAuthConfig,
        redirect: RedirectSource,
        browser: BrowserLauncher = NoBrowserLauncher,
        pkce: PkceMethod = PkceMethod.S256,
        nonce: String? = null,
        extraAuthorizeParams: List<Pair<String, String>> = emptyList(),
        idTokenCheck: IdTokenCheck? = null,
    ): Flow<FlowEvent> = flow {
        val authEndpoint = config.authorizationEndpoint ?: throw OAuthException("invalid_config", "No authorization endpoint")
        EndpointPolicy.require(authEndpoint, insecure)
        val state = Codec.b64url(ByteArray(16).also(random::nextBytes))
        val pair = if (pkce == PkceMethod.NONE) null else Pkce.generate(pkce, random)
        val url = buildAuthorizeUrl(config, authEndpoint, redirect.redirectUri, state, pair, nonce, extraAuthorizeParams)
        emit(FlowEvent.AuthorizeUrl(url, state, nonce))
        if (!browser.open(url)) emit(FlowEvent.Info("Could not open a browser; open the authorize URL manually"))
        emit(FlowEvent.AwaitingRedirect(redirect.redirectUri))
        val cb = redirect.awaitCallback()
        cb["error"]?.let { throw OAuthException(it, cb["error_description"], cb["error_uri"]) }
        if (cb["state"] != state) throw OAuthException("invalid_state", "State mismatch (possible CSRF)")
        val code = cb["code"] ?: throw OAuthException("invalid_response", "Redirect carried no code")
        val grant = mutableListOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirect.redirectUri)
        pair?.let { grant += "code_verifier" to it.verifier }
        val tokens = ep.token(config, grant, includeScope = false)
        if (idTokenCheck != null && tokens.idToken != null) {
            val r = idTokenCheck.check(tokens.idToken, tokens.accessToken, code, nonce)
            if (!r.valid) throw OAuthException("invalid_id_token", r.errors.joinToString("; "))
        }
        emit(FlowEvent.Completed(tokens))
    }

    companion object {
        fun buildAuthorizeUrl(
            config: OAuthConfig, authEndpoint: String, redirectUri: String, state: String,
            pkce: PkcePair?, nonce: String?, extra: List<Pair<String, String>> = emptyList(),
        ): String {
            val q = mutableListOf("response_type" to "code", "client_id" to config.client.clientId, "redirect_uri" to redirectUri, "state" to state)
            if (config.scopes.isNotEmpty()) q += "scope" to config.scopes.joinToString(" ")
            pkce?.let { q += "code_challenge" to it.challenge; q += "code_challenge_method" to if (it.method == PkceMethod.S256) "S256" else "plain" }
            nonce?.let { q += "nonce" to it }
            config.audience?.let { q += "audience" to it }
            config.resource?.let { q += "resource" to it }
            q += config.extraAuthorizeParams
            q += extra
            return authEndpoint + (if (authEndpoint.contains('?')) "&" else "?") + Form.encode(q)
        }
    }
}
