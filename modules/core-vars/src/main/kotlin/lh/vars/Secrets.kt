package lh.vars

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class SecretsException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Supplies the 256-bit key that protects a secrets file (FR-ENV-03). */
interface MasterKeyProvider {
    /** `"pbkdf2"` (key derived from a passphrase and the file's salt) or `"raw"` (key used as is). Recorded in the file. */
    val kdf: String

    /** False when no key material is configured (e.g. `LH_MASTER_KEY` unset). */
    fun isAvailable(): Boolean

    fun deriveKey(salt: ByteArray, iterations: Int): ByteArray
}

private fun pbkdf2(secret: CharArray, salt: ByteArray, iterations: Int): ByteArray {
    val spec = PBEKeySpec(secret, salt, iterations, 256)
    try {
        return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    } finally {
        spec.clearPassword()
    }
}

class PassphraseKeyProvider(private val passphrase: CharArray) : MasterKeyProvider {
    override val kdf = "pbkdf2"
    override fun isAvailable() = passphrase.isNotEmpty()
    override fun deriveKey(salt: ByteArray, iterations: Int) = pbkdf2(passphrase, salt, iterations)
}

/** Key from the `LH_MASTER_KEY` environment variable (treated as a passphrase; CI friendly). */
class EnvKeyProvider(
    private val env: Map<String, String> = System.getenv(),
    private val variable: String = "LH_MASTER_KEY",
) : MasterKeyProvider {
    override val kdf = "pbkdf2"
    override fun isAvailable() = !env[variable].isNullOrEmpty()
    override fun deriveKey(salt: ByteArray, iterations: Int): ByteArray {
        val v = env[variable] ?: throw SecretsException("$variable is not set")
        return pbkdf2(v.toCharArray(), salt, iterations)
    }
}

/** Adapter for OS credential stores (DPAPI/Keychain/Secret Service); implementations arrive in a later task. */
interface OsKeystore {
    fun load(account: String): ByteArray?
    fun store(account: String, key: ByteArray)
}

class InMemoryKeystore : OsKeystore {
    private val map = HashMap<String, ByteArray>()
    override fun load(account: String) = map[account]?.copyOf()
    override fun store(account: String, key: ByteArray) { map[account] = key.copyOf() }
}

/** A random 256-bit key kept in an [OsKeystore] (created on first use when [createIfMissing]). */
class KeystoreKeyProvider(
    private val keystore: OsKeystore,
    private val account: String = "lighthouse-master-key",
    private val createIfMissing: Boolean = true,
) : MasterKeyProvider {
    override val kdf = "raw"
    override fun isAvailable() = createIfMissing || keystore.load(account) != null
    override fun deriveKey(salt: ByteArray, iterations: Int): ByteArray {
        keystore.load(account)?.let { return it }
        if (!createIfMissing) throw SecretsException("no key stored for $account")
        return ByteArray(32).also { SecureRandom().nextBytes(it); keystore.store(account, it) }
    }
}

@Serializable
internal data class SecretFile(
    val v: Int = 1,
    val kdf: String,
    val iter: Int,
    val salt: String,
    val nonce: String,
    val ct: String,
)

/** AES-256-GCM encryption of a `name -> value` map (FR-ENV-03). */
class SecretCipher(
    private val providers: List<MasterKeyProvider>,
    private val iterations: Int = 210_000,
    private val random: SecureRandom = SecureRandom(),
) {
    constructor(provider: MasterKeyProvider, iterations: Int = 210_000) : this(listOf(provider), iterations)

    private val json = Json { prettyPrint = true; encodeDefaults = true }
    private val b64 = Base64.getEncoder()
    private val unb64 = Base64.getDecoder()

    fun isAvailable(): Boolean = providers.any { it.isAvailable() }

    fun encrypt(secrets: Map<String, String>): String {
        val provider = providers.firstOrNull { it.isAvailable() } ?: throw SecretsException("no master key available")
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val key = provider.deriveKey(salt, iterations)
        val plain = Json.encodeToString<Map<String, String>>(secrets.toSortedMap()).toByteArray(Charsets.UTF_8)
        val ct = cipher(Cipher.ENCRYPT_MODE, key, nonce).doFinal(plain)
        return json.encodeToString(SecretFile(1, provider.kdf, iterations, b64.encodeToString(salt), b64.encodeToString(nonce), b64.encodeToString(ct))) + "\n"
    }

    fun decrypt(text: String): Map<String, String> {
        val file = try { Json.decodeFromString<SecretFile>(text) } catch (e: Exception) { throw SecretsException("corrupt secrets file", e) }
        if (file.v != 1) throw SecretsException("unsupported secrets version ${file.v}")
        val provider = providers.firstOrNull { it.kdf == file.kdf && it.isAvailable() }
            ?: throw SecretsException("no available master key for kdf '${file.kdf}'")
        try {
            val key = provider.deriveKey(unb64.decode(file.salt), file.iter)
            val plain = cipher(Cipher.DECRYPT_MODE, key, unb64.decode(file.nonce)).doFinal(unb64.decode(file.ct))
            return Json.decodeFromString<Map<String, String>>(String(plain, Charsets.UTF_8))
        } catch (e: SecretsException) {
            throw e
        } catch (e: Exception) {
            throw SecretsException("cannot decrypt secrets (wrong key or tampered file)", e)
        }
    }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(AAD)
        }

    private companion object { val AAD = "lh-secrets-v1".toByteArray() }
}
