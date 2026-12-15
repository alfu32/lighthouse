package lh.auth

import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TokenManagerTest {
    private val clock = MutableClock()
    private val key = TokenKey("col", "cfg", "alice")
    private val cfg = OAuthConfig("cfg", "https://as.example/token", ClientCredentials("c", "s"))
    private fun tokens(n: Int, expiresInSec: Long = 3600, refresh: String? = "rt-$n") =
        TokenSet("at-$n", expiresAt = clock.millis() + expiresInSec * 1000, refreshToken = refresh, obtainedAt = clock.millis())

    private class CountingRefresher(val clock: MutableClock, val behaviour: suspend (Int) -> TokenSet) : TokenRefresher {
        val count = AtomicInteger()
        override suspend fun refresh(config: OAuthConfig, tokens: TokenSet) = behaviour(count.incrementAndGet())
    }

    @Test fun `valid tokens are returned without refresh`() = runBlocking {
        val store = InMemoryTokenStore().apply { put(key, tokens(1)) }
        val r = CountingRefresher(clock) { error("must not refresh") }
        assertEquals("at-1", TokenManager(store, r, clock).validTokens(key, cfg)!!.accessToken)
        assertEquals(0, r.count.get())
    }

    @Test fun `refreshes inside the skew window and keeps the refresh token`() = runBlocking {
        val store = InMemoryTokenStore().apply { put(key, tokens(1, expiresInSec = 3600)) }
        val r = CountingRefresher(clock) { tokens(2, refresh = null) }
        val m = TokenManager(store, r, clock, skew = Duration.ofSeconds(60))
        clock.advanceSeconds(3600 - 61); assertEquals("at-1", m.validTokens(key, cfg)!!.accessToken) // still outside skew
        clock.advanceSeconds(2)
        val t = m.validTokens(key, cfg)!!
        assertEquals("at-2", t.accessToken); assertEquals("rt-1", t.refreshToken, "old refresh token retained")
        assertEquals("at-2", store.get(key)!!.accessToken); assertEquals(1, r.count.get())
    }

    @Test fun `concurrent callers share a single refresh`() = runBlocking {
        val store = InMemoryTokenStore().apply { put(key, tokens(1, expiresInSec = 10)) }
        val r = CountingRefresher(clock) { delay(100); tokens(2) }
        val m = TokenManager(store, r, clock)
        val results = (1..25).map { async(Dispatchers.Default) { m.validTokens(key, cfg)!!.accessToken } }.awaitAll()
        assertTrue(results.all { it == "at-2" }, results.toString())
        assertEquals(1, r.count.get())
    }

    @Test fun `revoked refresh token falls back to reauth and clears the store`() = runBlocking {
        val store = InMemoryTokenStore().apply { put(key, tokens(1, expiresInSec = 1)) }
        val r = CountingRefresher(clock) { throw OAuthException("invalid_grant", "revoked") }
        val m = TokenManager(store, r, clock)
        assertNull(m.validTokens(key, cfg), "no reauth supplied")
        assertNull(store.get(key))
        store.put(key, tokens(1, expiresInSec = 1))
        val t = m.validTokens(key, cfg) { tokens(9) }
        assertEquals("at-9", t!!.accessToken); assertEquals("at-9", store.get(key)!!.accessToken)
    }

    @Test fun `transient refresh errors propagate and keep the tokens`() = runBlocking {
        val store = InMemoryTokenStore().apply { put(key, tokens(1, expiresInSec = 1)) }
        val m = TokenManager(store, CountingRefresher(clock) { throw OAuthException("server_error") }, clock)
        assertEquals("server_error", assertFailsWith<OAuthException> { m.validTokens(key, cfg) }.error)
        assertNotNull(store.get(key))
    }

    @Test fun `nothing stored runs reauth, tokens without expiry never refresh, forceRefresh works`() = runBlocking {
        val store = InMemoryTokenStore()
        val r = CountingRefresher(clock) { tokens(5) }
        val m = TokenManager(store, r, clock)
        assertNull(m.validTokens(key, cfg))
        assertEquals("at-3", m.validTokens(key, cfg) { tokens(3) }!!.accessToken)
        store.put(key, TokenSet("forever", expiresAt = null)); clock.advanceSeconds(10_000_000)
        assertEquals("forever", m.validTokens(key, cfg)!!.accessToken)
        assertEquals("at-5", m.forceRefresh(key, cfg).accessToken)
        m.clear(key); assertNull(store.get(key))
        assertFailsWith<OAuthException> { m.forceRefresh(key, cfg) }
    }

    @Test fun `end to end refresh against the fake server`() = runBlocking {
        FakeOAuthServer(clock).use { s ->
            val flows = OAuthFlows(JdkTokenHttp(), clock)
            val c = config(s)
            val first = flows.password(c, "alice", "pw").awaitTokens()
            val store = InMemoryTokenStore().apply { put(key, first) }
            val m = TokenManager(store, FlowTokenRefresher(flows), clock)
            clock.advanceSeconds(3590)
            val refreshed = m.validTokens(key, c)!!
            assertTrue(refreshed.accessToken != first.accessToken)
            s.refreshError = "invalid_grant"; clock.advanceSeconds(3590)
            assertNull(m.validTokens(key, c), "revoked refresh token => needs login")
        }
    }

    // ---- encrypted store ------------------------------------------------------

    private val aesKey = ByteArray(32) { (it * 3).toByte() }

    @Test fun `encrypted file store round trips and hides plaintext`() = runBlocking {
        val dir = Files.createTempDirectory("lh-tokens"); val file = dir.resolve("tokens.enc")
        val s1 = EncryptedFileTokenStore(file, aesKey)
        s1.put(key, TokenSet("ACCESS-SECRET-VALUE", refreshToken = "REFRESH-SECRET-VALUE", idToken = "a.b.c"))
        s1.put(TokenKey("col", "other"), tokens(2))
        val raw = Files.readAllBytes(file).toString(Charsets.ISO_8859_1)
        assertFalse("ACCESS-SECRET-VALUE" in raw || "REFRESH-SECRET-VALUE" in raw || "alice" in raw)
        val s2 = EncryptedFileTokenStore(file, aesKey) // new instance, same file
        assertEquals("ACCESS-SECRET-VALUE", s2.get(key)!!.accessToken)
        assertEquals(2, s2.keys().size)
        s2.delete(key); assertNull(s2.get(key)); assertEquals(1, s2.keys().size)
        assertEquals(emptyList(), Files.list(dir).filter { it.fileName.toString().endsWith(".tmp") }.toList(), "no temp files left behind")
    }

    @Test fun `encrypted file store rejects wrong key tampering and foreign files`() = runBlocking {
        val dir = Files.createTempDirectory("lh-tokens"); val file = dir.resolve("tokens.enc")
        EncryptedFileTokenStore(file, aesKey).put(key, tokens(1))
        assertFailsWith<TokenStoreException> { EncryptedFileTokenStore(file, ByteArray(32) { 9 }).get(key) }
        val bytes = Files.readAllBytes(file); bytes[bytes.size - 5] = (bytes[bytes.size - 5].toInt() xor 1).toByte(); Files.write(file, bytes)
        assertFailsWith<TokenStoreException> { EncryptedFileTokenStore(file, aesKey).get(key) }
        Files.writeString(file, "plain text, not a store")
        assertFailsWith<TokenStoreException> { EncryptedFileTokenStore(file, aesKey).get(key) }
        assertFailsWith<IllegalArgumentException> { EncryptedFileTokenStore(file, ByteArray(16)) }
        if (java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
            assertTrue(Files.getPosixFilePermissions(Files.createTempFile(dir, "x", "y")).isNotEmpty())
    }

    @Test fun `encrypted store file is owner-only on posix and iv is fresh per write`() = runBlocking {
        val dir = Files.createTempDirectory("lh-tokens"); val file = dir.resolve("t.enc")
        val s = EncryptedFileTokenStore(file, aesKey); s.put(key, tokens(1))
        val a = Files.readAllBytes(file); s.put(key, tokens(1)); val b = Files.readAllBytes(file)
        assertTrue(a.copyOfRange(5, 17).toList() != b.copyOfRange(5, 17).toList(), "unique IV per write")
        if (java.nio.file.FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test fun `passphrase key derivation is deterministic and salted`() {
        val a = EncryptedFileTokenStore.passphraseKey("pw".toCharArray(), ByteArray(16) { 1 }, iterations = 1000)
        assertEquals(32, a.size)
        assertEquals(a.toList(), EncryptedFileTokenStore.passphraseKey("pw".toCharArray(), ByteArray(16) { 1 }, iterations = 1000).toList())
        assertTrue(a.toList() != EncryptedFileTokenStore.passphraseKey("pw".toCharArray(), ByteArray(16) { 2 }, iterations = 1000).toList())
        assertTrue(a.toList() != EncryptedFileTokenStore.passphraseKey("pW".toCharArray(), ByteArray(16) { 1 }, iterations = 1000).toList())
    }
}
