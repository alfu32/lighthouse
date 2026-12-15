package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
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
import lh.auth.SystemBrowserLauncher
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
    private val browser: BrowserLauncher = SystemBrowserLauncher,
) {
    /** All HTTP exchanges of token flows, with secrets masked (FR-OAUTH-11). Cleared at the start of each manual flow. */
    @Volatile var trace: FlowTrace = FlowTrace()
        private set

    private val _prompt = MutableStateFlow<String?>(null)
    /** What the user must do right now (open this URL, enter this device code). Null when nothing is pending. */
    val prompt: StateFlow<String?> = _prompt

    private val lastTlsFailure = java.util.concurrent.atomic.AtomicReference<lh.exec.TlsFailure?>()

    /**
     * The certificate failure of the most recent token or discovery call, handed out once. The runner reports a failed token
     * acquisition as plain text ("auth failed: ..."); the response panel asks here so it can still offer the trust card.
     */
    fun takeTlsFailure(): lh.exec.TlsFailure? = lastTlsFailure.getAndSet(null)

    /**
     * Trust policy for token and discovery calls of a collection (key as in [runtime]): the app's and the collection's certificate
     * handling, so a certificate trusted from the card also makes the identity provider reachable. Null = the engine's default.
     */
    @Volatile var tlsPolicy: (collection: String) -> lh.model.TlsPolicy? = { null }

    private fun http(collection: String): lh.auth.TokenHttp {
        val inner = TracingHttp(EngineTokenHttp(engine, tls = runCatching { tlsPolicy(collection) }.getOrNull()), trace)
        return lh.auth.TokenHttp { request ->
            try { inner.send(request).also { lastTlsFailure.set(null) } } catch (e: OAuthException) { e.tlsFailure?.let(lastTlsFailure::set); throw e }
        }
    }

    /** Runtime used by the runner for requests: shares store, trace and prompt with the auth tab. */
    fun runtime(collection: String): OAuthRuntime = OAuthRuntime(http(collection), collection, store, browser, prompt = { _prompt.value = it })

    fun newTrace() { trace = FlowTrace(); _prompt.value = null }

    fun clearPrompt() { _prompt.value = null }

    data class Resolved(val key: TokenKey, val config: OAuthConfig, val grant: String)

    /** Maps the raw auth-tab settings to a token key (may call OIDC discovery when only an issuer is configured). */
    suspend fun resolve(collection: String, raw: Map<String, String>): Resolved {
        val r = OAuthConfigMapper.resolve(raw, OidcDiscovery(http(collection)), collection)
        return Resolved(TokenKey(collection, r.config.id, r.user), r.config, r.grant)
    }

    suspend fun stored(collection: String, raw: Map<String, String>): TokenSet? =
        if (OAuthConfigMapper.staticToken(raw) != null) TokenSet(OAuthConfigMapper.staticToken(raw)!!)
        else runCatching { store.get(resolve(collection, raw).key) }.getOrNull()

    /** Gets a valid token: stored if still good, refreshed if expired, otherwise a fresh flow. */
    suspend fun acquire(collection: String, raw: Map<String, String>): TokenSet = runtime(collection).token(raw).token

    /** Discards the stored token and runs the whole flow again. */
    suspend fun reauthorize(collection: String, raw: Map<String, String>): TokenSet {
        newTrace()
        runCatching { store.delete(resolve(collection, raw).key) }
        return acquire(collection, raw)
    }

    suspend fun refresh(collection: String, raw: Map<String, String>): TokenSet {
        newTrace()
        val r = resolve(collection, raw)
        val manager = TokenManager(store, FlowTokenRefresher(OAuthFlows(http(collection))))
        return manager.forceRefresh(r.key, r.config)
    }

    suspend fun forget(collection: String, raw: Map<String, String>) {
        runCatching { store.delete(resolve(collection, raw).key) }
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
