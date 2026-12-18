package lh.runner

import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.last
import lh.auth.AuthRequest
import lh.auth.BrowserLauncher
import lh.auth.ClientAuthMethod
import lh.auth.ClientCredentials
import lh.auth.EncryptedFileTokenStore
import lh.auth.FlowEvent
import lh.auth.EitherRedirectSource
import lh.auth.IdTokenCheck
import lh.auth.IdTokenValidator
import lh.auth.InMemoryTokenStore
import lh.auth.JwksCache
import lh.auth.LoopbackRedirectListener
import lh.auth.ManualRedirectSource
import lh.auth.NoBrowserLauncher
import lh.auth.OAuthConfig
import lh.auth.OAuth1Config
import lh.auth.OAuth1Flows
import lh.auth.OAuthException
import lh.auth.OAuthFlows
import lh.auth.OidcDiscovery
import lh.auth.PkceMethod
import lh.auth.RedirectSource
import lh.auth.TokenHttp
import lh.auth.TokenHttpRequest
import lh.auth.TokenHttpResponse
import lh.auth.TokenKey
import lh.auth.TokenManager
import lh.auth.TokenRefresher
import lh.auth.TokenSet
import lh.auth.TokenStore
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpOptions
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock

/**
 * The TLS trust policy of the request being run (app + collection + folders + request + command line). OAuth token and discovery
 * calls made for that request ([OAuthRuntime.token]) read it from the coroutine context, so they judge certificates exactly like the request.
 */
class RunTls(val policy: lh.model.TlsPolicy?) : kotlin.coroutines.AbstractCoroutineContextElement(RunTls) {
    companion object Key : kotlin.coroutines.CoroutineContext.Key<RunTls>
}

/**
 * [TokenHttp] backed by a protocol engine, so token, discovery, JWKS and userinfo calls follow the run's
 * proxy, TLS and cookie settings instead of the JDK defaults (Stream G request 1). Redirects are never followed.
 */
class EngineTokenHttp(
    private val engine: ProtocolEngine,
    private val timeoutMs: Long? = 30_000,
    /** Trust policy for these calls (FR-TLS); null uses the engine's own base policy. */
    private val tls: lh.model.TlsPolicy? = null,
) : TokenHttp {
    override suspend fun send(request: TokenHttpRequest): TokenHttpResponse {
        val ct = request.headers.firstOrNull { it.first.equals("Content-Type", true) }?.second ?: "application/x-www-form-urlencoded"
        val headers = request.headers.filterNot { it.first.equals("Content-Type", true) }.map { KeyValue(it.first, it.second) }
        val spec = HttpSpec(
            method = request.method, url = request.url, headers = headers,
            body = request.body?.let { Body.Text(ct, it) } ?: Body.None,
            options = HttpOptions(followRedirects = false, timeoutMs = timeoutMs),
        )
        var response: HttpResponse? = null
        var failure: String? = null
        var tlsFailure: lh.exec.TlsFailure? = null
        // the request being run decides (see [RunTls]); otherwise the policy this client was built with
        val policy = kotlin.coroutines.coroutineContext[RunTls]?.policy ?: tls
        engine.execute(ResolvedRequest(Request(name = "oauth", protocol = "http", http = spec), emptyMap(), policy)).collect { e ->
            when (e) {
                is ExecEvent.Response -> response = e.response
                is ExecEvent.Failed -> { failure = e.error; tlsFailure = e.tls }
                else -> {}
            }
        }
        val r = response ?: throw tlsFailure?.let { OAuthException("tls_error", it.message, tlsFailure = it) }
            ?: OAuthException("http_error", failure ?: "no response from ${request.url}")
        return TokenHttpResponse(r.status, r.headers, String(r.body, Charsets.UTF_8))
    }
}

/**
 * Documented OAuth2 config keys. These are the snake_case keys importers produce (Postman/Insomnia/Bruno
 * normalized by `lh.importers.OAuthKeys`), plus Lighthouse extras:
 *
 * | key | meaning |
 * |---|---|
 * | `grant_type` | `authorization_code`, `client_credentials`, `password`, `refresh_token`, `device_code`, `jwt_bearer` (`implicit` is rejected as deprecated) |
 * | `access_token_url` (alias `token_url`) | token endpoint; may be omitted when `issuer` is set (OIDC discovery) |
 * | `authorization_url` | authorize endpoint (auth code flow) |
 * | `refresh_token_url` | endpoint used for refreshes when different from the token endpoint |
 * | `client_id`, `client_secret` | client credentials |
 * | `credentials_placement` | `header` (client_secret_basic, default) or `body` (client_secret_post) |
 * | `scope` | space/comma separated |
 * | `redirect_uri` | loopback URI to listen on, or any URI in paste mode |
 * | `pkce` | `true`/`S256` (default for auth code), `plain`, `false` |
 * | `username`, `password` | password grant |
 * | `access_token` | static token used as is when no `grant_type` is set |
 * | `token_placement` | `header` (default) or `query`; `token_header_prefix` default `Bearer`; `token_query_param` default `access_token` |
 * | extras | `validate_id_token` (`false` skips the ID token check of an OIDC login), `issuer`, `device_authorization_url`, `audience`, `resource`, `refresh_token`, `assertion`, `client_auth_method` (`client_secret_basic`, `client_secret_post`, `client_secret_jwt`, `private_key_jwt`, `none`), `private_key` (PKCS#8 PEM or private JWK, for `private_key_jwt`), `client_assertion_alg` (default by key type: RS256 / ES256), `client_assertion_kid`, `client_assertion_audience` (default: the token endpoint), `extra_token_params` / `extra_authorize_params` (`k=v&k2=v2`), `id` (token cache id), `user` (token cache user, default `default`), `nonce` |
 */
object OAuthConfigMapper {
    class Resolved(
        val config: OAuthConfig, val grant: String, val placement: String, val headerPrefix: String, val queryParam: String,
        val user: String, val pkce: PkceMethod, val redirectUri: String?, val raw: Map<String, String>,
    )

    private val tokenUrlKeys = listOf("access_token_url", "token_url", "token_endpoint")

    /** Static token, if the config only carries a ready-made `access_token`. */
    fun staticToken(raw: Map<String, String>): String? =
        if (raw["grant_type"].isNullOrEmpty() && !raw["access_token"].isNullOrEmpty()) raw["access_token"] else null

    suspend fun resolve(raw: Map<String, String>, discovery: OidcDiscovery?, collection: String): Resolved {
        val grant = normalizeGrant(raw["grant_type"] ?: if (!raw["authorization_url"].isNullOrEmpty()) "authorization_code" else "client_credentials")
        var tokenUrl = tokenUrlKeys.firstNotNullOfOrNull { raw[it]?.takeIf(String::isNotEmpty) }
        var authUrl = raw["authorization_url"]?.takeIf(String::isNotEmpty)
        var deviceUrl = (raw["device_authorization_url"] ?: raw["device_authorization_endpoint"])?.takeIf(String::isNotEmpty)
        val issuer = raw["issuer"]?.takeIf(String::isNotEmpty)
        if (issuer != null && (tokenUrl == null || authUrl == null && grant == "authorization_code")) {
            val meta = (discovery ?: throw OAuthException("invalid_config", "OIDC discovery needs an HTTP client")).discover(issuer)
            tokenUrl = tokenUrl ?: meta.tokenEndpoint; authUrl = authUrl ?: meta.authorizationEndpoint; deviceUrl = deviceUrl ?: meta.deviceAuthorizationEndpoint
        }
        val token = tokenUrl ?: throw OAuthException("invalid_config", "OAuth2 config needs access_token_url (or issuer for discovery)")
        val secret = raw["client_secret"]?.takeIf(String::isNotEmpty)
        val method = when (raw["client_auth_method"]?.lowercase()) {
            "client_secret_basic" -> ClientAuthMethod.CLIENT_SECRET_BASIC
            "client_secret_post" -> ClientAuthMethod.CLIENT_SECRET_POST
            "client_secret_jwt" -> ClientAuthMethod.CLIENT_SECRET_JWT
            "none" -> ClientAuthMethod.NONE
            "private_key_jwt" -> ClientAuthMethod.PRIVATE_KEY_JWT
            null -> when {
                secret == null -> ClientAuthMethod.NONE
                raw["credentials_placement"]?.equals("body", true) == true -> ClientAuthMethod.CLIENT_SECRET_POST
                else -> ClientAuthMethod.CLIENT_SECRET_BASIC
            }
            else -> throw OAuthException("invalid_config", "unknown client_auth_method '${raw["client_auth_method"]}'")
        }
        val clientId = raw["client_id"].orEmpty()
        val scopes = (raw["scope"] ?: raw["scopes"]).orEmpty().split(' ', ',').filter { it.isNotBlank() }
        val id = raw["id"]?.takeIf(String::isNotEmpty) ?: fingerprint(token, clientId, scopes.joinToString(" "), grant)
        val kid = raw["client_assertion_kid"]?.takeIf(String::isNotEmpty)
        val assertionAud = raw["client_assertion_audience"]?.takeIf(String::isNotEmpty)
        val client = when (method) {
            ClientAuthMethod.PRIVATE_KEY_JWT -> {
                val pem = raw["private_key"]?.takeIf(String::isNotBlank) ?: throw OAuthException("invalid_config", "client_auth_method private_key_jwt needs 'private_key' (PKCS#8 PEM or private JWK)")
                val key = lh.auth.KeyMaterial.parsePrivateKey(pem)
                val alg = raw["client_assertion_alg"]?.takeIf(String::isNotEmpty)?.let { a ->
                    com.nimbusds.jose.JWSAlgorithm.parse(a.uppercase()).also {
                        if (it.name.startsWith("HS") || it.name == "NONE") throw OAuthException("invalid_config", "private_key_jwt needs an asymmetric client_assertion_alg (RS256, PS256, ES256, ...)")
                    }
                } ?: key.defaultAlg
                ClientCredentials(clientId, secret, method, key.key, alg, kid ?: key.keyId, assertionAud)
            }
            ClientAuthMethod.CLIENT_SECRET_JWT -> {
                if (secret == null) throw OAuthException("invalid_config", "client_auth_method client_secret_jwt needs 'client_secret'")
                ClientCredentials(clientId, secret, method, keyId = kid, assertionAudience = assertionAud)
            }
            else -> ClientCredentials(clientId, secret, method)
        }
        val config = OAuthConfig(
            id = id, tokenEndpoint = token, client = client,
            authorizationEndpoint = authUrl, deviceAuthorizationEndpoint = deviceUrl, scopes = scopes,
            audience = raw["audience"]?.takeIf(String::isNotEmpty), resource = raw["resource"]?.takeIf(String::isNotEmpty),
            extraTokenParams = params(raw["extra_token_params"]), extraAuthorizeParams = params(raw["extra_authorize_params"]),
        )
        val pkce = when (raw["pkce"]?.lowercase()) {
            null, "", "true", "s256" -> if (grant == "authorization_code") PkceMethod.S256 else PkceMethod.NONE
            "plain" -> PkceMethod.PLAIN
            "false", "none" -> PkceMethod.NONE
            else -> throw OAuthException("invalid_config", "pkce must be true, S256, plain or false")
        }
        return Resolved(
            config, grant, raw["token_placement"]?.lowercase() ?: "header", raw["token_header_prefix"]?.takeIf(String::isNotEmpty) ?: "Bearer",
            raw["token_query_param"]?.takeIf(String::isNotEmpty) ?: "access_token", raw["user"]?.takeIf(String::isNotEmpty) ?: "default",
            pkce, raw["redirect_uri"]?.takeIf(String::isNotEmpty), raw,
        )
    }

    fun normalizeGrant(g: String): String = when (g.lowercase().removePrefix("urn:ietf:params:oauth:grant-type:")) {
        "authorization_code", "authorization_code_with_pkce", "code" -> "authorization_code"
        "client_credentials" -> "client_credentials"
        "password", "password_credentials" -> "password"
        "refresh_token" -> "refresh_token"
        "device_code", "device", "device_authorization" -> "device_code"
        "jwt-bearer", "jwt_bearer" -> "jwt_bearer"
        "implicit" -> throw OAuthException("unsupported", "implicit grant is deprecated and not supported; use authorization_code with PKCE")
        else -> throw OAuthException("invalid_config", "unknown grant_type '$g'")
    }

    private fun params(s: String?): List<Pair<String, String>> =
        s.orEmpty().split('&').filter { it.contains('=') }.map { it.substringBefore('=') to it.substringAfter('=') }

    private fun fingerprint(vararg parts: String): String =
        MessageDigest.getInstance("SHA-256").digest(parts.joinToString("\u0000").toByteArray()).take(8).joinToString("") { "%02x".format(it) }
}

/** Refresh via `refresh_token_url` when configured, else the token endpoint. */
private class UrlAwareRefresher(private val flows: OAuthFlows, private val refreshUrls: MutableMap<String, String>) : TokenRefresher {
    override suspend fun refresh(config: OAuthConfig, tokens: TokenSet): TokenSet {
        val rt = tokens.refreshToken ?: throw OAuthException("invalid_grant", "No refresh token")
        val cfg = refreshUrls[config.id]?.let { config.copy(tokenEndpoint = it) } ?: config
        return flows.refresh(cfg, rt).last().let { (it as? FlowEvent.Completed)?.tokens ?: throw OAuthException("no_result", "Refresh produced no tokens") }
    }
}

/**
 * OAuth for the runner: maps `AuthSpec.OAuth2` configs, runs the right grant (headless-capable: client credentials,
 * refresh, device and password work unattended; authorization code uses a loopback listener, or [pasteCallback]
 * for CI/headless), caches tokens through [TokenManager] and returns the token to attach.
 */
class OAuthRuntime(
    http: TokenHttp,
    private val collection: String,
    private val store: TokenStore = InMemoryTokenStore(),
    private val browser: BrowserLauncher = NoBrowserLauncher,
    /** Receives instructions for the human (authorize URL, device code). The CLI prints these to stderr. */
    private val prompt: (String) -> Unit = {},
    /** Supplies the redirected URL (or its query) for the authorization code flow without a browser. Replaces the loopback listener. */
    private val pasteCallback: (suspend () -> String)? = null,
    /** Like [pasteCallback], but offered in addition to the loopback listener (the desktop's "paste the redirected URL"); needed for a non-loopback `redirect_uri`. */
    private val manualCallback: (suspend () -> String)? = null,
    allowInsecure: Boolean = false,
    clock: Clock = Clock.systemUTC(),
) {
    private val flows = OAuthFlows(http, clock, allowInsecure = allowInsecure)
    private val oauth1Flows = OAuth1Flows(http, clock, allowInsecure)
    private val discovery = OidcDiscovery(http, clock, allowInsecure = allowInsecure)
    private val refreshUrls = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val manager = TokenManager(store, UrlAwareRefresher(flows, refreshUrls), clock)
    private val jwks = JwksCache(http, clock, allowInsecure = allowInsecure)
    private val idTokens = IdTokenValidator(jwks, clock)

    class Applied(val placement: String, val headerPrefix: String, val queryParam: String, val token: TokenSet)

    /** True when this run can send a person to a browser (a launcher or a pasted callback is configured): authorization-code grants are possible. */
    val interactive: Boolean = browser !== NoBrowserLauncher || pasteCallback != null || manualCallback != null

    /** A stored or refreshable token for [raw] (no grant is run, nothing interactive happens); null when there is none. */
    suspend fun cachedToken(raw: Map<String, String>): Applied? {
        val r = OAuthConfigMapper.resolve(raw, discovery, collection)
        val tokens = manager.validTokens(TokenKey(collection, r.config.id, r.user), r.config) ?: return null
        return Applied(r.placement, r.headerPrefix, r.queryParam, tokens)
    }

    /** Small remembered values (a dynamically registered client) kept next to the tokens, under [name]. */
    suspend fun remembered(name: String): String? = store.get(TokenKey(collection, "remembered:$name"))?.accessToken
    suspend fun remember(name: String, value: String) = store.put(TokenKey(collection, "remembered:$name"), TokenSet(value))

    /** [tls] is the trust policy of the request the token is for; null keeps the policy the [TokenHttp] was built with. */
    suspend fun token(raw: Map<String, String>, tls: lh.model.TlsPolicy? = null): Applied =
        if (tls == null) token(raw) else kotlinx.coroutines.withContext(RunTls(tls)) { token(raw) }

    suspend fun token(raw: Map<String, String>): Applied {
        OAuthConfigMapper.staticToken(raw)?.let {
            return Applied(raw["token_placement"]?.lowercase() ?: "header", raw["token_header_prefix"] ?: "Bearer", raw["token_query_param"] ?: "access_token", TokenSet(it))
        }
        val r = OAuthConfigMapper.resolve(raw, discovery, collection)
        raw["refresh_token_url"]?.takeIf(String::isNotEmpty)?.let { refreshUrls[r.config.id] = it }
        val key = TokenKey(collection, r.config.id, r.user)
        val tokens = manager.validTokens(key, r.config) { runGrant(r) } ?: throw OAuthException("no_token", "no token available")
        return Applied(r.placement, r.headerPrefix, r.queryParam, tokens)
    }

    private fun oauth1Config(s: AuthSpec.OAuth1) = OAuth1Config(
        s.consumerKey, s.consumerSecret, s.signatureMethod.ifEmpty { "HMAC-SHA1" }, s.privateKey,
        s.requestTokenUrl, s.authorizeUrl, s.accessTokenUrl, s.realm,
    )

    /** The OAuth 1.0a token stored by an earlier "Get access token" for this (already interpolated) [spec], if any. */
    suspend fun oauth1Stored(spec: AuthSpec.OAuth1): TokenSet? =
        if (spec.accessTokenUrl.isEmpty()) null else store.get(TokenKey(collection, oauth1Config(spec).id))

    /**
     * The three-legged OAuth 1.0a flow for an (already interpolated) [spec]: request token, authorization in the browser
     * (loopback callback, or out-of-band with the verifier from [pasteCallback]), access token. The result is stored.
     */
    suspend fun oauth1Authorize(spec: AuthSpec.OAuth1): TokenSet {
        if (spec.requestTokenUrl.isEmpty() || spec.authorizeUrl.isEmpty() || spec.accessTokenUrl.isEmpty())
            throw OAuthException("invalid_config", "OAuth 1.0 needs requestTokenUrl, authorizeUrl and accessTokenUrl to obtain a token")
        val cfg = oauth1Config(spec)
        val oob = spec.callback.equals("oob", true) || (pasteCallback != null && spec.callback.isEmpty())
        val redirect: RedirectSource? = if (oob) null else {
            val u = spec.callback.takeIf { it.isNotEmpty() }?.let(::URI)
            if (u != null && u.host?.lowercase() !in setOf("127.0.0.1", "localhost", "[::1]", "::1"))
                throw OAuthException("invalid_config", "OAuth 1.0 callback $u is not loopback; use 'oob' and paste the verifier")
            LoopbackRedirectListener.start(port = u?.port?.takeIf { it > 0 } ?: 0, path = u?.rawPath?.ifEmpty { null } ?: "/callback")
        }
        try {
            val tokens = collectFlow(oauth1Flows.authorize(cfg, redirect, browser, pasteCallback ?: if (oob) ({ throw OAuthException("no_verifier", "OAuth 1.0 out-of-band flow needs a verifier (--oauth-callback-url) ") }) else null))
            store.put(TokenKey(collection, cfg.id), tokens)
            return tokens
        } finally { (redirect as? AutoCloseable)?.close() }
    }

    private suspend fun runGrant(r: OAuthConfigMapper.Resolved): TokenSet {
        val raw = r.raw
        fun need(k: String) = raw[k]?.takeIf(String::isNotEmpty) ?: throw OAuthException("invalid_config", "grant '${r.grant}' needs '$k'")
        return when (r.grant) {
            "client_credentials" -> flows.clientCredentials(r.config).last().tokens()
            "password" -> flows.password(r.config, need("username"), need("password")).last().tokens()
            "refresh_token" -> flows.refresh(r.config, need("refresh_token")).last().tokens()
            "jwt_bearer" -> flows.jwtBearer(r.config, need("assertion")).last().tokens()
            "device_code" -> collectFlow(flows.deviceAuthorization(r.config))
            "authorization_code" -> {
                val redirect: RedirectSource = redirectFor(r)
                // OpenID Connect (the `openid` scope): a nonce goes into the request and the ID token that comes back is validated
                val oidc = "openid" in r.config.scopes
                val nonce = raw["nonce"]?.takeIf(String::isNotEmpty) ?: if (oidc) java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes)) else null
                val check = if (oidc) idTokenCheck(r) else null
                try {
                    collectFlow(flows.authorizationCode(r.config, redirect, browser, r.pkce, nonce = nonce, extraAuthorizeParams = emptyList(), idTokenCheck = check))
                } finally { (redirect as? AutoCloseable)?.close() }
            }
            else -> throw OAuthException("unsupported", "grant ${r.grant}")
        }
    }

    /**
     * The ID token check of an OpenID Connect login: signature against the provider's JWKS, `iss`, `aud`, `exp`, `nonce`, `at_hash`.
     * Needs `issuer` (for the JWKS address and the expected `iss`); without it, or with `validate_id_token: false`, nothing is checked.
     */
    private suspend fun idTokenCheck(r: OAuthConfigMapper.Resolved): IdTokenCheck? {
        val issuer = r.raw["issuer"]?.takeIf(String::isNotEmpty) ?: return null
        if (r.raw["validate_id_token"]?.equals("false", true) == true) return null
        val meta = discovery.discover(issuer)
        return idTokens.checker(meta.issuer, r.config.client.clientId, meta.jwksUri)
    }

    private fun redirectFor(r: OAuthConfigMapper.Resolved): RedirectSource {
        val uri = r.redirectUri
        pasteCallback?.let { return ManualRedirectSource(uri ?: "http://127.0.0.1/callback", it) }
        if (uri == null) return listenerWith(LoopbackRedirectListener.start())
        val u = URI(uri)
        val host = u.host?.lowercase()
        if (host == "127.0.0.1" || host == "localhost" || host == "[::1]" || host == "::1") {
            return listenerWith(LoopbackRedirectListener.start(port = if (u.port > 0) u.port else 0, path = u.rawPath?.ifEmpty { "/callback" } ?: "/callback", host = host))
        }
        manualCallback?.let { return ManualRedirectSource(uri, it) }
        throw OAuthException("invalid_config", "redirect_uri $uri is not loopback; pass the redirected URL with --oauth-callback-url")
    }

    private fun listenerWith(l: LoopbackRedirectListener): RedirectSource = manualCallback?.let { EitherRedirectSource(l, it) } ?: l

    private suspend fun collectFlow(flow: kotlinx.coroutines.flow.Flow<FlowEvent>): TokenSet {
        var tokens: TokenSet? = null
        flow.collect { e ->
            when (e) {
                is FlowEvent.AuthorizeUrl -> prompt("$AUTHORIZE_PROMPT\n  ${e.url}")
                is FlowEvent.AwaitingRedirect -> if (pasteCallback == null) prompt("$WAITING_PROMPT ${e.redirectUri}")
                is FlowEvent.DevicePrompt -> prompt("To sign in, open ${e.verificationUriComplete ?: e.verificationUri} and enter code ${e.userCode}")
                is FlowEvent.Info -> prompt(e.message)
                is FlowEvent.Completed -> tokens = e.tokens
                else -> {}
            }
        }
        return tokens ?: throw OAuthException("no_result", "flow ended without tokens")
    }

    private fun FlowEvent.tokens(): TokenSet = (this as? FlowEvent.Completed)?.tokens ?: throw OAuthException("no_result", "flow ended without tokens")

    companion object {
        /** Start of the prompt that carries the authorization URL (the desktop shows its paste-back field while this is pending). */
        const val AUTHORIZE_PROMPT = "Open this URL to authorize:"
        /** Start of the prompt that names the address the browser is sent back to. */
        const val WAITING_PROMPT = "Waiting for the browser to return to"

        /**
         * Token store for a collection: AES-GCM file store under `.lighthouse/tokens.enc` when a master key is
         * available (`LH_MASTER_KEY`), in-memory otherwise. The per-collection salt lives next to it.
         */
        fun storeFor(collectionRoot: Path, env: Map<String, String> = System.getenv()): TokenStore {
            val master = env["LH_MASTER_KEY"]?.takeIf { it.isNotEmpty() } ?: return InMemoryTokenStore()
            val dir = collectionRoot.resolve(".lighthouse")
            Files.createDirectories(dir)
            val saltFile = dir.resolve("tokens.salt")
            if (!Files.exists(saltFile)) Files.write(saltFile, ByteArray(16).also { SecureRandom().nextBytes(it) })
            return EncryptedFileTokenStore(dir.resolve("tokens.enc"), EncryptedFileTokenStore.passphraseKey(master.toCharArray(), Files.readAllBytes(saltFile)))
        }
    }
}

/**
 * Applies [AuthSpec] to an outgoing request (after interpolation). Everything except OAuth 2.0 token acquisition is
 * [AuthSchemes] (shared with the desktop preview). One applier lives for one run: it keeps the Digest nonce cache.
 */
class AuthApplier(val oauth: OAuthRuntime? = null, private val clock: Clock = Clock.systemUTC()) {
    val digest = DigestSession()

    /**
     * @param interpolate resolves `{{vars}}` in auth fields. Throws [OAuthException] on auth failures.
     * @return a note for the log when something could not be applied as configured.
     */
    suspend fun apply(
        spec: AuthSpec, req: AuthRequest, interpolate: (String) -> String, opaqueBody: Boolean = false, challengeCapable: Boolean = true,
        tls: lh.model.TlsPolicy? = null,
    ): String? {
        if (spec is AuthSpec.OAuth2) {
            val rt = oauth ?: throw OAuthException("no_oauth", "OAuth2 is not configured for this run")
            val a = rt.token(spec.config.mapValues { interpolate(it.value) }, tls)
            val type = a.token.tokenType.takeIf { it.isNotBlank() && !it.equals("bearer", true) }
            when (a.placement) {
                "query" -> req.addQuery(a.queryParam, a.token.accessToken)
                else -> req.setHeader("Authorization", "${type ?: a.headerPrefix} ${a.token.accessToken}")
            }
            return null
        }
        var effective = spec
        if (spec is AuthSpec.OAuth1 && oauth != null && interpolate(spec.token).isEmpty() && spec.accessTokenUrl.isNotEmpty()) {
            // Three-legged: use the stored access token, or run the flow once when there is none.
            val resolved = spec.copy(
                consumerKey = interpolate(spec.consumerKey), consumerSecret = interpolate(spec.consumerSecret), privateKey = interpolate(spec.privateKey),
                requestTokenUrl = interpolate(spec.requestTokenUrl), authorizeUrl = interpolate(spec.authorizeUrl), accessTokenUrl = interpolate(spec.accessTokenUrl),
                callback = interpolate(spec.callback), signatureMethod = interpolate(spec.signatureMethod), realm = interpolate(spec.realm),
            )
            val t = oauth.oauth1Stored(resolved) ?: oauth.oauth1Authorize(resolved)
            effective = spec.copy(token = t.accessToken, tokenSecret = t.tokenSecret.orEmpty(), callback = "", verifier = "")
        }
        return AuthSchemes.apply(effective, req, interpolate, AuthSchemes.Context(clock, digest, opaqueBody, challengeCapable))
    }

    /** Digest/NTLM: true when [req] now answers the server's 401 and should be sent again. */
    fun answerChallenge(spec: AuthSpec, req: AuthRequest, interpolate: (String) -> String, status: Int, headers: List<Pair<String, String>>): Boolean =
        AuthSchemes.answerChallenge(spec, req, interpolate, status, headers, digest)
}
