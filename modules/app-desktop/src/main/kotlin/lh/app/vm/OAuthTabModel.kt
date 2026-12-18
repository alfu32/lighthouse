package lh.app.vm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import lh.auth.InspectedToken
import lh.auth.TimeStatus
import lh.auth.TokenInspector
import lh.auth.TokenSet
import lh.editor.Formatters
import lh.model.AuthSpec
import java.time.Duration
import java.time.Instant

/** Decoded view of one token for the inspector (FR-OAUTH-06). Decoding never implies the signature was checked. */
data class TokenView(
    val label: String,
    val raw: String,
    val isJwt: Boolean,
    val header: String?,
    val claims: String?,
    val times: List<Triple<String, String, String>>,
    val timeStatus: TimeStatus,
    /** What was checked on the signature and claims, when it has been; null while the check runs or when there is nothing to check. */
    val check: OAuthService.TokenCheck? = null,
)

sealed interface OAuthStatus {
    data object Idle : OAuthStatus
    data class Working(val what: String) : OAuthStatus
    data class Ok(val message: String) : OAuthStatus
    data class Error(val message: String, /** Set when the token or discovery call failed on certificate trust. */ val tls: lh.exec.TlsFailure? = null) : OAuthStatus
}

data class OAuthUiState(
    val status: OAuthStatus = OAuthStatus.Idle,
    val tokens: TokenSet? = null,
    val views: List<TokenView> = emptyList(),
    /** What the user has to do right now (authorize URL, device code). */
    val prompt: String? = null,
    /** Redacted exchange log of the last flow. */
    val trace: String = "",
    val configured: Boolean = false,
    /** Signature/claims checks of the JWTs in [tokens], by token label ("Access token", "ID token"). */
    val checks: Map<String, OAuthService.TokenCheck> = emptyMap(),
    /** A browser login is waiting for the redirect: "paste the redirected URL" is possible. */
    val awaitingRedirect: Boolean = false,
) {
    /** The readable result of a login: type, expiry, scopes, refresh, who signed in and what was verified. */
    val details: String
        get() = tokens?.let { t ->
            buildList {
                add("Token type: ${t.tokenType}")
                add("Expires: " + (t.expiresAt?.let { e -> summaryExpiry(e) } ?: "no expiry reported"))
                add("Scopes: " + (t.scope ?: "not reported by the provider (it grants what was requested)"))
                add("Refresh token: " + if (t.refreshToken != null) "yes, used automatically shortly before the access token expires" else "no, a new login is needed after expiry")
                t.idToken?.let { id ->
                    val c = TokenInspector.inspect(id).claims
                    fun claim(k: String) = (c?.get(k) as? kotlinx.serialization.json.JsonPrimitive)?.content
                    val who = claim("name") ?: claim("preferred_username") ?: claim("email") ?: claim("sub")
                    if (who != null) add("Signed in as: $who" + (claim("sub")?.takeIf { it != who }?.let { " (sub $it)" } ?: ""))
                }
                checks["ID token"]?.let { add("ID token: " + it.text) }
                checks["Access token"]?.let { add("Access token: " + it.text) }
            }.joinToString("\n")
        }.orEmpty()

    private fun summaryExpiry(epochMs: Long): String {
        val d = Duration.between(Instant.now(), Instant.ofEpochMilli(epochMs))
        val rel = if (d.isNegative) "expired ${formatDuration(d.negated())} ago" else "in ${formatDuration(d)}"
        return "$rel (${Instant.ofEpochMilli(epochMs)})"
    }

    val summary: String
        get() = tokens?.let { t ->
            val exp = t.expiresAt?.let { e ->
                val d = Duration.between(Instant.now(), Instant.ofEpochMilli(e))
                if (d.isNegative) "expired ${formatDuration(d.negated())} ago" else "expires in ${formatDuration(d)}"
            } ?: "no expiry reported"
            "${t.tokenType} token · $exp" + (if (t.refreshToken != null) " · refreshable" else "")
        } ?: "No token yet."

    private fun formatDuration(d: Duration): String = when {
        d.toDays() > 0 -> "${d.toDays()}d ${d.toHours() % 24}h"
        d.toHours() > 0 -> "${d.toHours()}h ${d.toMinutes() % 60}m"
        d.toMinutes() > 0 -> "${d.toMinutes()}m ${d.seconds % 60}s"
        else -> "${d.seconds}s"
    }
}

/**
 * The OAuth 2.0 / OIDC side of a request tab: fetch, refresh, forget and inspect tokens for the tab's *effective* auth
 * (so an OAuth config inherited from a folder or collection works too), and show the redacted flow trace.
 */
class OAuthTabModel(private val controller: AppController, private val tab: RequestTabModel) {
    /** The request this model serves (the trust card of a failed token call offers "for this request / collection"). */
    val requestTab: RequestTabModel get() = tab
    private val _state = MutableStateFlow(OAuthUiState())
    val state: StateFlow<OAuthUiState> = _state
    @Volatile private var job: Job? = null

    private val promptJob = controller.scope.launch { controller.oauth.prompt.collect { p -> _state.update { it.copy(prompt = p) } } }
    private val awaitingJob = controller.scope.launch { controller.oauth.awaitingRedirect.collect { a -> _state.update { it.copy(awaitingRedirect = a) } } }

    fun close() { promptJob.cancel(); awaitingJob.cancel(); job?.cancel() }

    /** Hands the redirected URL (or its query) pasted by the user to the waiting login. */
    fun pasteRedirect(url: String): Boolean = controller.oauth.pasteRedirect(url)

    /** OIDC discovery for the issuer in the form: the endpoints and supported scopes, or the reason it failed. */
    suspend fun discover(issuer: String): lh.auth.ProviderMetadata = controller.oauth.discover(collection(), issuer, policy())

    /** The effective OAuth settings with variables resolved; null when the tab does not use OAuth 2.0. */
    fun rawConfig(): Map<String, String>? {
        val eff = controller.effective(tab)
        val auth = eff.auth as? AuthSpec.OAuth2 ?: return null
        // the shared builder (environment, globals, runtime, script overlays, .env/process.env) plus the vault providers,
        // evaluated once so every field of the OAuth config sees the same values
        val ctx = controller.variableContext(tab, withSecrets = true).freeze()
        return auth.config.mapValues { ctx.interpolate(it.value).text }
    }

    private fun collection() = controller.oauthKey(tab.collectionRoot)

    /** Trust policy of the request this tab belongs to: token and discovery calls judge certificates exactly as the request itself would. */
    private fun policy(): lh.model.TlsPolicy? = runCatching { controller.tls.requestPolicy(tab) }.getOrNull()

    /** Loads the stored token (if any) without contacting the server. */
    fun load(): Job = launch("Looking up the stored token", quiet = true) { raw ->
        val t = controller.oauth.stored(collection(), raw, policy())
        _state.update { it.copy(tokens = t, views = t?.let(::views).orEmpty(), checks = emptyMap(), status = if (t != null) OAuthStatus.Ok("Stored token found.") else OAuthStatus.Idle) }
        if (t != null) checked(t, raw)
    }

    /** Uses the stored token when valid, refreshes it when expired, and otherwise runs the full flow (browser, device code, ...). */
    fun getToken(): Job = launch("Getting a token") { raw ->
        controller.oauth.newTrace()
        val t = controller.oauth.acquire(collection(), raw, policy())
        done(t, "Token ready.", raw)
    }

    /** Throws the stored token away and runs the full flow again. */
    fun newToken(): Job = launch("Requesting a new token") { raw -> done(controller.oauth.reauthorize(collection(), raw, policy()), "New token obtained.", raw) }

    fun refresh(): Job = launch("Refreshing the token") { raw -> done(controller.oauth.refresh(collection(), raw, policy()), "Token refreshed.", raw) }

    fun clear(): Job = launch("Removing the stored token") { raw ->
        controller.oauth.forget(collection(), raw, policy())
        _state.update { it.copy(tokens = null, views = emptyList(), checks = emptyMap(), status = OAuthStatus.Ok("Stored token removed.")) }
    }

    fun cancel() { job?.cancel(); controller.oauth.clearPrompt(); _state.update { it.copy(status = OAuthStatus.Idle, prompt = null) } }

    private suspend fun done(t: TokenSet, message: String, raw: Map<String, String>) {
        controller.oauth.clearPrompt()
        _state.update { it.copy(tokens = t, views = views(t), checks = emptyMap(), status = OAuthStatus.Ok(message), prompt = null, trace = controller.oauth.trace.toText()) }
        checked(t, raw)
    }

    /** Verifies the JWTs of [t] against the provider's keys and shows the outcome; a failing check never hides the token. */
    private suspend fun checked(t: TokenSet, raw: Map<String, String>) {
        val checks = runCatching { controller.oauth.checkTokens(collection(), raw, t, policy()) }.getOrDefault(emptyMap())
        _state.update { st ->
            if (st.tokens !== t) st else st.copy(checks = checks, views = st.views.map { v -> v.copy(check = checks[v.label]) }, trace = controller.oauth.trace.toText())
        }
    }

    private fun launch(what: String, quiet: Boolean = false, block: suspend (Map<String, String>) -> Unit): Job {
        job?.cancel()
        val raw = try { rawConfig() } catch (e: Exception) { null }
        if (raw == null) {
            _state.update { it.copy(configured = false, status = if (quiet) OAuthStatus.Idle else OAuthStatus.Error("This request does not use OAuth 2.0 authentication.")) }
            return controller.scope.launch { }
        }
        if (raw.values.any { it.contains("{{kp:", true) } && controller.secrets.session(tab.collectionRoot)?.isLocked == true) {
            _state.update { it.copy(configured = true, status = OAuthStatus.Error("The KeePass database is locked; unlock it to resolve {{kp:…}} values.")) }
            tab.collectionRoot?.let { controller.requestUnlock(it) }
            return controller.scope.launch { }
        }
        if (!quiet) _state.update { it.copy(configured = true, status = OAuthStatus.Working(what), prompt = null) }
        val j = controller.scope.launch {
            try { block(raw) } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                _state.update { it.copy(status = OAuthStatus.Error(e.oauthMessage(), controller.tls.failureOf(e)), prompt = null, trace = controller.oauth.trace.toText()) }
            }
        }
        job = j
        return j
    }

    private fun views(t: TokenSet): List<TokenView> = buildList {
        add(view("Access token", t.accessToken))
        t.idToken?.let { add(view("ID token", it)) }
        t.refreshToken?.let { add(TokenView("Refresh token", it, false, null, null, emptyList(), TimeStatus.NO_EXPIRY)) }
    }

    private fun view(label: String, token: String): TokenView {
        val i: InspectedToken = TokenInspector.inspect(token)
        fun pretty(o: JsonObject?): String? = o?.toString()?.let { Formatters.prettyJson(it) ?: it }
        return TokenView(label, token, i.isJwt, pretty(i.header), pretty(i.claims), i.times.map { Triple(it.name, it.iso, it.relative) }, i.timeStatus)
    }
}
