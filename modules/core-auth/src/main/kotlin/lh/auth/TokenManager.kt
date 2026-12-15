package lh.auth

import java.time.Clock
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

fun interface TokenRefresher { suspend fun refresh(config: OAuthConfig, tokens: TokenSet): TokenSet }

/** Refreshes via the `refresh_token` grant. */
class FlowTokenRefresher(private val flows: OAuthFlows) : TokenRefresher {
    override suspend fun refresh(config: OAuthConfig, tokens: TokenSet): TokenSet {
        val rt = tokens.refreshToken ?: throw OAuthException("invalid_grant", "No refresh token")
        return flows.refresh(config, rt).awaitTokens()
    }
}

/**
 * Hands out valid access tokens, refreshing shortly before expiry (FR-OAUTH-05).
 * Concurrent callers for one key share a single refresh (per-key mutex + re-check).
 */
class TokenManager(
    private val store: TokenStore,
    private val refresher: TokenRefresher,
    private val clock: Clock = Clock.systemUTC(),
    private val skew: Duration = Duration.ofSeconds(60),
) {
    private val locks = ConcurrentHashMap<String, Mutex>()

    /**
     * Returns usable tokens, or null if none and [reauth] is absent. [reauth] runs a full interactive/unattended flow
     * when nothing is stored or refresh is impossible.
     */
    suspend fun validTokens(key: TokenKey, config: OAuthConfig, reauth: (suspend () -> TokenSet)? = null): TokenSet? {
        store.get(key)?.takeIf { !it.expiresWithin(clock.instant(), skew) }?.let { return it }
        return locks.getOrPut(key.id) { Mutex() }.withLock {
            val current = store.get(key)
            if (current != null && !current.expiresWithin(clock.instant(), skew)) return current // someone else refreshed
            if (current?.refreshToken != null) {
                try { return persist(key, merge(current, refresher.refresh(config, current))) }
                catch (e: OAuthException) {
                    if (e.error != "invalid_grant" && e.error != "invalid_token") throw e
                    store.delete(key) // refresh token revoked/expired
                }
            }
            reauth?.let { persist(key, it()) }
        }
    }

    suspend fun forceRefresh(key: TokenKey, config: OAuthConfig): TokenSet = locks.getOrPut(key.id) { Mutex() }.withLock {
        val current = store.get(key) ?: throw OAuthException("invalid_grant", "No stored tokens")
        persist(key, merge(current, refresher.refresh(config, current)))
    }

    suspend fun store(key: TokenKey, tokens: TokenSet) = store.put(key, tokens)
    suspend fun clear(key: TokenKey) = store.delete(key)

    private fun merge(old: TokenSet, new: TokenSet) = new.copy(
        refreshToken = new.refreshToken ?: old.refreshToken,
        idToken = new.idToken ?: old.idToken, // refresh responses may omit the ID token
    )

    private suspend fun persist(key: TokenKey, t: TokenSet): TokenSet = t.also { store.put(key, it) }
}
