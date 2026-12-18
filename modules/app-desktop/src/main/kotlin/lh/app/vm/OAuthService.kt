package lh.app.vm

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.StateFlow
import lh.auth.BrowserLauncher
import lh.auth.EncryptedFileTokenStore
import lh.auth.FlowTrace
import lh.auth.InMemoryTokenStore
import lh.auth.OAuthConfig
import lh.auth.OAuthException
import lh.auth.OAuthFlows
import lh.auth.FlowTokenRefresher
import lh.auth.OidcDiscovery
import lh.auth.TokenKey
import lh.auth.TokenManager
import lh.auth.TokenSet
import lh.auth.TokenStore
import lh.auth.TracingHttp
import lh.exec.ProtocolEngine
import lh.runner.EngineTokenHttp
import lh.runner.OAuthConfigMapper
import lh.runner.OAuthRuntime
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom

/**
 * OAuth 2.0 / OIDC for the desktop: token acquisition through the runner's [OAuthRuntime] (system browser + loopback listener,
 * device code, client credentials, ...), a persistent encrypted token store, and a redacted flow trace for the inspector.
 * The runner and the auth tab share the same store, so a token fetched in the tab is used by the next Send and by runs.
 */
class OAuthService(
    private val engine: ProtocolEngine,
    val store: TokenStore = defaultStore(),
    private val browser: BrowserLauncher = AwtBrowserLauncher,
) {
    /** All HTTP exchanges of token flows, with secrets masked (FR-OAUTH-11). Cleared at the start of each manual flow. */
    @Volatile var trace: FlowTrace = FlowTrace()
        private set

    private val _prompt = MutableStateFlow<String?>(null)
    private val _awaitingRedirect = MutableStateFlow(false)
    /** True while a browser login waits for the redirect: the panel then offers "paste the redirected URL". */
    val awaitingRedirect: StateFlow<Boolean> = _awaitingRedirect
    @Volatile private var pasted = CompletableDeferred<String>()

    /** What the user must do right now (open this URL, enter this device code). Null when nothing is pending. */
    val prompt: StateFlow<String?> = _prompt

    /**
     * Trust policy for token and discovery calls of a collection (key as in [runtime]): the app's and the collection's certificate
     * handling, so a certificate trusted from the card also makes the identity provider reachable. Null = the engine's default.
     */
    @Volatile var tlsPolicy: (collection: String) -> lh.model.TlsPolicy? = { null }

    /** [tls] is the policy of the request the call is for (app + collection + folders + request); without it the collection's policy applies. */
    private fun http(collection: String, tls: lh.model.TlsPolicy? = null): lh.auth.TokenHttp =
        TracingHttp(EngineTokenHttp(engine, tls = tls ?: runCatching { tlsPolicy(collection) }.getOrNull()), trace)

    /** Runtime used by the runner for requests: shares store, trace and prompt with the auth tab. */
    fun runtime(collection: String): OAuthRuntime {
        val paste = CompletableDeferred<String>().also { pasted = it }
        return OAuthRuntime(http(collection), collection, store, browser, prompt = ::show, manualCallback = { paste.await() })
    }

    private fun show(text: String) {
        when {
            // the "waiting" line follows the authorization URL: keep both
            text.startsWith(OAuthRuntime.WAITING_PROMPT) -> _prompt.update { (it ?: "") + "\n" + text }
            else -> { _prompt.value = text; _awaitingRedirect.value = text.startsWith(OAuthRuntime.AUTHORIZE_PROMPT) }
        }
    }

    /** The redirected URL (or only its query) copied from the browser, for a provider that sends the browser somewhere this machine does not listen. */
    fun pasteRedirect(url: String): Boolean = url.isNotBlank() && pasted.complete(url.trim())

    fun newTrace() { trace = FlowTrace(); clearPrompt() }

    fun clearPrompt() { _prompt.value = null; _awaitingRedirect.value = false }

    /** OIDC discovery for the form's Discover button; the call appears in the flow trace like any other. */
    suspend fun discover(collection: String, issuer: String, tls: lh.model.TlsPolicy? = null): lh.auth.ProviderMetadata =
        OidcDiscovery(http(collection, tls)).discover(issuer.trim(), forceRefresh = true)

    /** What was checked on a token: [ok] null = not checked. */
    data class TokenCheck(val ok: Boolean?, val text: String)

    /**
     * Checks the signature (and, for the ID token, issuer, audience, expiry and `at_hash`) of the JWTs in [t] against the provider's JWKS.
     * The `nonce` is checked during the login itself, not here. Keys: "Access token", "ID token".
     */
    suspend fun checkTokens(collection: String, raw: Map<String, String>, t: TokenSet, tls: lh.model.TlsPolicy? = null): Map<String, TokenCheck> {
        val out = linkedMapOf<String, TokenCheck>()
        fun isJwt(s: String) = s.count { it == '.' } == 2
        val jwts = listOf("Access token" to t.accessToken, "ID token" to t.idToken).filter { (_, v) -> v != null && isJwt(v) }
        if (jwts.isEmpty()) return out
        val issuer = raw["issuer"]?.takeIf(String::isNotEmpty)
        if (issuer == null) {
            jwts.forEach { (l, _) -> out[l] = TokenCheck(null, "Signature not checked: set the Issuer so the provider's signing keys (JWKS) can be fetched.") }
            return out
        }
        val h = http(collection, tls)
        val meta = try { OidcDiscovery(h).discover(issuer) } catch (e: Exception) {
            jwts.forEach { (l, _) -> out[l] = TokenCheck(null, "Signature not checked: discovery of $issuer failed (${e.oauthMessage()}).") }
            return out
        }
        val validator = lh.auth.IdTokenValidator(lh.auth.JwksCache(h))
        for ((label, token) in jwts) {
            token!!
            out[label] = try {
                if (label == "ID token") {
                    val r = validator.validate(token, lh.auth.IdTokenParams(meta.issuer, raw["client_id"].orEmpty(), meta.jwksUri, accessToken = t.accessToken))
                    val kid = r.header?.get("kid")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                    val alg = r.header?.get("alg")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                    val sig = if (r.signatureVerified) "Signature verified against the provider's JWKS ($alg${kid?.let { ", key id $it" }.orEmpty()})."
                        else "Signature NOT verified: ${r.errors.firstOrNull { "signature" in it || "key" in it || "jwks" in it || "algorithm" in it } ?: "unknown reason"}."
                    val others = r.errors.filterNot { "signature" in it || "no matching signing key" in it || "jwks" in it || "algorithm" in it }
                    if (r.valid) TokenCheck(true, "$sig Issuer, audience and expiry are as expected; the nonce was checked at login.")
                    else TokenCheck(false, (listOf(sig) + others.map { "FAILED: $it." }).joinToString(" "))
                } else {
                    val r = validator.verifySignatureOnly(token, meta.jwksUri)
                    val kid = r.header?.get("kid")?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                    if (r.valid) TokenCheck(true, "Signature verified against the provider's JWKS (${(r.header?.get("alg") as? kotlinx.serialization.json.JsonPrimitive)?.content}${kid?.let { ", key id $it" }.orEmpty()}). Claims such as audience and expiry are for the API to enforce.")
                    else TokenCheck(false, "Signature NOT verified: ${r.errors.joinToString("; ")}.")
                }
            } catch (e: Exception) { TokenCheck(null, "Signature not checked: ${e.oauthMessage()}.") }
        }
        return out
    }

    data class Resolved(val key: TokenKey, val config: OAuthConfig, val grant: String)

    /** Maps the raw auth-tab settings to a token key (may call OIDC discovery when only an issuer is configured). */
    suspend fun resolve(collection: String, raw: Map<String, String>, tls: lh.model.TlsPolicy? = null): Resolved {
        val r = OAuthConfigMapper.resolve(raw, OidcDiscovery(http(collection, tls)), collection)
        return Resolved(TokenKey(collection, r.config.id, r.user), r.config, r.grant)
    }

    suspend fun stored(collection: String, raw: Map<String, String>, tls: lh.model.TlsPolicy? = null): TokenSet? =
        if (OAuthConfigMapper.staticToken(raw) != null) TokenSet(OAuthConfigMapper.staticToken(raw)!!)
        else runCatching { store.get(resolve(collection, raw, tls).key) }.getOrNull()

    /** Gets a valid token: stored if still good, refreshed if expired, otherwise a fresh flow. */
    suspend fun acquire(collection: String, raw: Map<String, String>, tls: lh.model.TlsPolicy? = null): TokenSet = runtime(collection).token(raw, tls).token

    /** Discards the stored token and runs the whole flow again. */
    suspend fun reauthorize(collection: String, raw: Map<String, String>, tls: lh.model.TlsPolicy? = null): TokenSet {
        newTrace()
        runCatching { store.delete(resolve(collection, raw, tls).key) }
        return acquire(collection, raw, tls)
    }

    /** OAuth 1.0a three-legged flow for an interpolated [spec] (system browser + loopback callback, or `oob`); the token is stored for later sends. */
    suspend fun oauth1Authorize(collection: String, spec: lh.model.AuthSpec.OAuth1, tls: lh.model.TlsPolicy? = null): TokenSet {
        newTrace()
        return runtime(collection).oauth1Authorize(spec)
    }

    suspend fun refresh(collection: String, raw: Map<String, String>, tls: lh.model.TlsPolicy? = null): TokenSet {
        newTrace()
        val r = resolve(collection, raw, tls)
        val manager = TokenManager(store, FlowTokenRefresher(OAuthFlows(http(collection, tls))))
        return manager.forceRefresh(r.key, r.config)
    }

    suspend fun forget(collection: String, raw: Map<String, String>, tls: lh.model.TlsPolicy? = null) {
        runCatching { store.delete(resolve(collection, raw, tls).key) }
    }

    companion object {
        /** AES-GCM file under `~/.lighthouse` keyed from the local key store; in-memory when the key store is unusable. */
        fun defaultStore(file: Path = AppDirs.tokensFile, keystore: LocalFileKeystore = LocalFileKeystore()): TokenStore = try {
            val account = "oauth-tokens"
            val key = keystore.load(account) ?: ByteArray(32).also { SecureRandom().nextBytes(it); keystore.store(account, it) }
            Files.createDirectories(file.parent)
            EncryptedFileTokenStore(file, key)
        } catch (e: Exception) { InMemoryTokenStore() }
    }
}

/** OAuth failures with the technical code, for display without stack traces. */
fun Throwable.oauthMessage(): String = when (this) {
    is OAuthException -> "${this.message}"
    else -> message ?: toString()
}
