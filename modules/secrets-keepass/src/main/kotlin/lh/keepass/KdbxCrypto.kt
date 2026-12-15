package lh.keepass

import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.engines.ChaCha7539Engine
import org.bouncycastle.crypto.engines.Salsa20Engine
import org.bouncycastle.crypto.engines.TwofishEngine
import org.bouncycastle.crypto.modes.CBCBlockCipher
import org.bouncycastle.crypto.paddings.PaddedBufferedBlockCipher
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import java.security.GeneralSecurityException
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Base class of every error raised by this module. Messages never contain secrets. */
open class KdbxException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/** Not a KeePass 2.x database, or a format version/parameter we do not support. */
class UnsupportedKdbxException(message: String) : KdbxException(message)

/** The password and/or key file are wrong (header HMAC or stream-start check failed). */
class WrongCredentialsException(message: String = "Invalid password or key file") : KdbxException(message)

/** Integrity check failed after the key was accepted: the file is damaged or was tampered with. */
class CorruptDatabaseException(message: String, cause: Throwable? = null) : KdbxException(message, cause)

/** The database is locked (explicitly, or by the idle timer). */
class DatabaseLockedException(message: String = "KeePass database is locked") : KdbxException(message)

/** The file changed on disk since it was opened; saving would overwrite someone else's changes. */
class ExternalModificationException(message: String = "The database file was modified by another program since it was opened") : KdbxException(message)

internal object Crypto {
    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    fun sha512(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    fun hmacSha256(key: ByteArray, vararg parts: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        parts.forEach { mac.update(it) }
        return mac.doFinal()
    }

    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    /** KDBX AES-KDF: AES-256-ECB over the 32-byte key [rounds] times with [seed], then SHA-256. */
    fun aesKdf(composite: ByteArray, seed: ByteArray, rounds: Long): ByteArray {
        require(seed.size == 32) { "AES-KDF seed must be 32 bytes" }
        if (rounds < 1) throw UnsupportedKdbxException("Invalid key transformation rounds: $rounds")
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(seed, "AES"))
        val buf = composite.copyOf()
        try {
            for (i in 0 until rounds) cipher.update(buf, 0, 32, buf, 0)
            return sha256(buf)
        } finally {
            buf.fill(0)
        }
    }

    /** Argon2 type: 0 = d, 2 = id. Output 32 bytes. */
    fun argon2(
        type: Int, password: ByteArray, salt: ByteArray, parallelism: Int, memoryBytes: Long,
        iterations: Long, version: Int, secret: ByteArray?, additional: ByteArray?,
    ): ByteArray {
        val memKiB = memoryBytes / 1024
        if (parallelism < 1 || iterations < 1 || memKiB < 8L * parallelism) throw UnsupportedKdbxException("Invalid Argon2 parameters")
        if (memKiB > MAX_ARGON2_KIB) throw UnsupportedKdbxException("Argon2 memory ${memoryBytes shr 20} MiB exceeds the supported maximum (${MAX_ARGON2_KIB shr 10} MiB)")
        if (iterations > Int.MAX_VALUE) throw UnsupportedKdbxException("Argon2 iterations too large")
        val b = Argon2Parameters.Builder(type)
            .withVersion(version)
            .withIterations(iterations.toInt())
            .withMemoryAsKB(memKiB.toInt())
            .withParallelism(parallelism)
            .withSalt(salt)
        if (secret != null && secret.isNotEmpty()) b.withSecret(secret)
        if (additional != null && additional.isNotEmpty()) b.withAdditional(additional)
        val gen = Argon2BytesGenerator()
        gen.init(b.build())
        val out = ByteArray(32)
        gen.generateBytes(password, out)
        return out
    }

    private const val MAX_ARGON2_KIB = 2L * 1024 * 1024 // 2 GiB

    /** Outer payload cipher. AES and Twofish use CBC with PKCS#7 padding; ChaCha20 is a plain stream. */
    fun decrypt(cipher: KdbxCipher, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = when (cipher) {
        KdbxCipher.AES256 -> aes(Cipher.DECRYPT_MODE, key, iv, data)
        KdbxCipher.TWOFISH -> twofish(false, key, iv, data)
        KdbxCipher.CHACHA20 -> chacha(key, iv, data)
    }

    fun encrypt(cipher: KdbxCipher, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray = when (cipher) {
        KdbxCipher.AES256 -> aes(Cipher.ENCRYPT_MODE, key, iv, data)
        KdbxCipher.TWOFISH -> twofish(true, key, iv, data)
        KdbxCipher.CHACHA20 -> chacha(key, iv, data)
    }

    private fun aes(mode: Int, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(mode, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return c.doFinal(data)
    }

    private fun twofish(encrypt: Boolean, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val c = PaddedBufferedBlockCipher(CBCBlockCipher(TwofishEngine()))
        c.init(encrypt, ParametersWithIV(KeyParameter(key), iv))
        val out = ByteArray(c.getOutputSize(data.size))
        var n = c.processBytes(data, 0, data.size, out, 0)
        n += c.doFinal(out, n)
        return out.copyOf(n)
    }

    private fun chacha(key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        require(iv.size == 12) { "ChaCha20 needs a 12-byte IV" }
        val e = ChaCha7539Engine()
        e.init(true, ParametersWithIV(KeyParameter(key), iv))
        val out = ByteArray(data.size)
        e.processBytes(data, 0, data.size, out, 0)
        return out
    }

    /** True when [e] is a JCE/BC symptom of a wrong key rather than a bug (bad padding etc.). */
    fun isWrongKeySymptom(e: Exception): Boolean =
        e is GeneralSecurityException || e is org.bouncycastle.crypto.InvalidCipherTextException
}

/** The inner random stream that masks protected values inside the XML (Salsa20 for 3.x, ChaCha20 for 4.x). */
internal class InnerStream(id: Int, key: ByteArray) {
    private val engine: org.bouncycastle.crypto.StreamCipher = when (id) {
        ID_SALSA20 -> Salsa20Engine().also {
            it.init(true, ParametersWithIV(KeyParameter(Crypto.sha256(key)), SALSA_IV))
        }
        ID_CHACHA20 -> {
            val h = Crypto.sha512(key)
            ChaCha7539Engine().also {
                it.init(true, ParametersWithIV(KeyParameter(h.copyOfRange(0, 32)), h.copyOfRange(32, 44)))
            }
        }
        else -> throw UnsupportedKdbxException("Unsupported inner random stream id $id")
    }

    /** XOR [data] with the next bytes of the keystream. Order of calls must match document order. */
    fun xor(data: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        if (data.isNotEmpty()) engine.processBytes(data, 0, data.size, out, 0)
        return out
    }

    companion object {
        const val ID_SALSA20 = 2
        const val ID_CHACHA20 = 3
        private val SALSA_IV = byteArrayOf(0xE8.toByte(), 0x30, 0x09, 0x4B, 0x97.toByte(), 0x20, 0x5D, 0x2A)
    }
}
