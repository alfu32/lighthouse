package lh.auth

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** Tokens are stored per (collection, auth config, user) (FR-OAUTH-05). */
data class TokenKey(val collection: String, val configId: String, val user: String = "default") {
    val id: String get() = listOf(collection, configId, user).joinToString("\u0000")
}

class TokenStoreException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

interface TokenStore {
    suspend fun get(key: TokenKey): TokenSet?
    suspend fun put(key: TokenKey, tokens: TokenSet)
    suspend fun delete(key: TokenKey)
    suspend fun keys(): List<String>
}

class InMemoryTokenStore : TokenStore {
    private val map = ConcurrentHashMap<String, TokenSet>()
    override suspend fun get(key: TokenKey) = map[key.id]
    override suspend fun put(key: TokenKey, tokens: TokenSet) { map[key.id] = tokens }
    override suspend fun delete(key: TokenKey) { map.remove(key.id) }
    override suspend fun keys() = map.keys.toList()
}

/**
 * Whole-file AES-256-GCM store. Layout: magic "LHTK1" | 12-byte IV | ciphertext+tag; the magic is the AAD.
 * Writes are atomic (temp file + rename). The 32-byte [key] comes from the OS keystore or [passphraseKey].
 */
class EncryptedFileTokenStore(private val path: Path, key: ByteArray) : TokenStore {
    private val secret = SecretKeySpec(key.also { require(it.size == 32) { "AES-256 key must be 32 bytes" } }, "AES")
    private val mutex = Mutex()
    private val rnd = SecureRandom()
    private val json = Json
    private val ser = MapSerializer(String.serializer(), TokenSet.serializer())

    override suspend fun get(key: TokenKey) = mutex.withLock { load()[key.id] }
    override suspend fun put(key: TokenKey, tokens: TokenSet) = mutex.withLock { save(load() + (key.id to tokens)) }
    override suspend fun delete(key: TokenKey) = mutex.withLock { save(load() - key.id) }
    override suspend fun keys() = mutex.withLock { load().keys.toList() }

    private fun load(): Map<String, TokenSet> {
        if (!Files.exists(path)) return emptyMap()
        val data = Files.readAllBytes(path)
        if (data.size < MAGIC.size + 12 + 16 || !data.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) throw TokenStoreException("Not a token store file: $path")
        val iv = data.copyOfRange(MAGIC.size, MAGIC.size + 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, iv)); updateAAD(MAGIC)
        }
        val plain = try { cipher.doFinal(data, MAGIC.size + 12, data.size - MAGIC.size - 12) } catch (e: GeneralSecurityException) {
            throw TokenStoreException("Cannot decrypt token store (wrong key or tampered file)", e)
        }
        return json.decodeFromString(ser, plain.toString(Charsets.UTF_8))
    }

    private fun save(map: Map<String, TokenSet>) {
        val iv = ByteArray(12).also(rnd::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, secret, GCMParameterSpec(128, iv)); updateAAD(MAGIC)
        }
        val enc = cipher.doFinal(json.encodeToString(ser, map).toByteArray(Charsets.UTF_8))
        path.parent?.let { Files.createDirectories(it) }
        val tmp = Files.createTempFile(path.parent ?: Path.of("."), "tokens", ".tmp")
        Files.write(tmp, MAGIC + iv + enc)
        runCatching { Files.setPosixFilePermissions(tmp, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
        Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    companion object {
        private val MAGIC = "LHTK1".toByteArray()
        /** PBKDF2-HMAC-SHA256 passphrase fallback when no OS keystore is available. */
        fun passphraseKey(passphrase: CharArray, salt: ByteArray, iterations: Int = 210_000): ByteArray =
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(passphrase, salt, iterations, 256)).encoded
    }
}
