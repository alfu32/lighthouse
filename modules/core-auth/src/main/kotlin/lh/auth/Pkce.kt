package lh.auth

import java.security.SecureRandom

enum class PkceMethod { S256, PLAIN, NONE }

data class PkcePair(val verifier: String, val challenge: String, val method: PkceMethod)

/** RFC 7636. */
object Pkce {
    fun challenge(verifier: String, method: PkceMethod): String = when (method) {
        PkceMethod.S256 -> Codec.b64url(Codec.digest("SHA-256", verifier.toByteArray(Charsets.US_ASCII)))
        PkceMethod.PLAIN -> verifier
        PkceMethod.NONE -> error("no challenge for PkceMethod.NONE")
    }

    fun generate(method: PkceMethod = PkceMethod.S256, random: SecureRandom = SecureRandom()): PkcePair {
        val verifier = Codec.b64url(ByteArray(32).also(random::nextBytes)) // 43 chars
        return PkcePair(verifier, if (method == PkceMethod.NONE) "" else challenge(verifier, method), method)
    }
}
