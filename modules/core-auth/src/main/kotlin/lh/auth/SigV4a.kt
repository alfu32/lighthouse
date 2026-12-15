package lh.auth

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import java.security.spec.ECPoint

/**
 * Key derivation and signing of AWS Signature Version 4A (`AWS4-ECDSA-P256-SHA256`). The private key is derived from the
 * secret access key with the NIST SP 800-108 counter-mode HMAC-SHA256 KDF, exactly as the AWS SDKs do (checked against the
 * aws-sdk-go-v2 test vector in the tests).
 */
object SigV4a {
    private val params: ECParameterSpec = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    private val nMinusTwo: BigInteger = params.order.subtract(BigInteger.TWO)

    /** The P-256 private scalar for an access key pair. */
    fun deriveScalar(accessKey: String, secretKey: String): BigInteger {
        val inputKey = ("AWS4A$secretKey").toByteArray(Charsets.UTF_8)
        for (counter in 1..255) {
            val fixed = ByteArrayOutputStream().apply {
                write(ALG.toByteArray()); write(0)
                write(accessKey.toByteArray(Charsets.UTF_8)); write(counter)
                write(byteArrayOf(0, 0, 1, 0)) // 256 bits, big endian
            }.toByteArray()
            // one HMAC block is 256 bits: counter i = 1
            val block = Codec.hmac("HmacSHA256", inputKey, byteArrayOf(0, 0, 0, 1) + fixed)
            val c = BigInteger(1, block)
            if (c < nMinusTwo) return c.add(BigInteger.ONE) // c <= n-2 is required; equality is excluded as in the SDKs
        }
        throw IllegalStateException("SigV4a key derivation exhausted its counter")
    }

    fun deriveKey(accessKey: String, secretKey: String): PrivateKey =
        KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(deriveScalar(accessKey, secretKey), params))

    /** The public point of the derived key (for verification and tests). */
    fun publicPoint(d: BigInteger): ECPoint {
        // d*G via the JDK: derive the public key from the private scalar by signing/verifying is not possible, so multiply directly.
        return multiply(d)
    }

    fun sign(key: PrivateKey, data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").apply { initSign(key); update(data) }.sign()

    fun verify(x: BigInteger, y: BigInteger, data: ByteArray, derSignature: ByteArray): Boolean {
        val pub = KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params))
        return Signature.getInstance("SHA256withECDSA").apply { initVerify(pub); update(data) }.verify(derSignature)
    }

    // --- minimal affine P-256 arithmetic for the public point (the JDK has no scalar-multiplication API) ---
    private val p: BigInteger = (params.curve.field as java.security.spec.ECFieldFp).p
    private val a: BigInteger = params.curve.a

    private fun add(p1: ECPoint?, p2: ECPoint?): ECPoint? {
        if (p1 == null) return p2
        if (p2 == null) return p1
        val lambda = if (p1.affineX == p2.affineX) {
            if ((p1.affineY + p2.affineY).mod(p) == BigInteger.ZERO) return null
            (p1.affineX.pow(2) * BigInteger.valueOf(3) + a) * (p1.affineY * BigInteger.TWO).modInverse(p)
        } else (p2.affineY - p1.affineY) * (p2.affineX - p1.affineX).mod(p).modInverse(p)
        val l = lambda.mod(p)
        val x = (l.pow(2) - p1.affineX - p2.affineX).mod(p)
        val y = (l * (p1.affineX - x) - p1.affineY).mod(p)
        return ECPoint(x, y)
    }

    private fun multiply(k: BigInteger): ECPoint {
        var result: ECPoint? = null
        var addend: ECPoint? = params.generator
        var n = k
        while (n.signum() > 0) {
            if (n.testBit(0)) result = add(result, addend)
            addend = add(addend, addend)
            n = n.shiftRight(1)
        }
        return result!!
    }

    const val ALG = "AWS4-ECDSA-P256-SHA256"
}
