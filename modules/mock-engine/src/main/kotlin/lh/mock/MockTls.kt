package lh.mock

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** TLS material of one HTTPS mock: the server context and the certificate chain clients have to trust (leaf first). */
class MockTlsMaterial(val context: SSLContext, val chain: List<X509Certificate>, val generated: Boolean) {
    /** Leaf certificate as PEM: add it to the trusted certificates of a collection (`lh tls add`) to call the mock with verification on. */
    val certificatePem: String get() = MockTls.pem(chain.first())
    val sha256: String get() = java.security.MessageDigest.getInstance("SHA-256").digest(chain.first().encoded).joinToString(":") { "%02X".format(it) }
}

/**
 * HTTPS for the hand-written mock server (FR-MOCK-07): either a provided PEM certificate (chain) + PKCS#8 private key, or a
 * self-signed certificate generated in memory with the JDK only (the X.509 structure is DER-encoded here; no internal
 * `sun.security.x509` API, no extra library, no external tool).
 */
object MockTls {
    fun material(tls: MockTlsDef, host: String, baseDir: Path): MockTlsMaterial {
        val certFile = tls.cert?.takeIf { it.isNotBlank() }
        val keyFile = tls.key?.takeIf { it.isNotBlank() }
        if ((certFile == null) != (keyFile == null)) throw IllegalArgumentException("tls needs both 'cert' and 'key' (or neither, for a generated self-signed certificate)")
        if (certFile == null || keyFile == null) {
            val names = LinkedHashSet<String>()
            names += listOf("localhost", "127.0.0.1", "::1")
            if (host != "0.0.0.0" && host != "::") names += host
            names += tls.hosts
            return selfSigned(names.toList())
        }
        val certPath = baseDir.resolve(certFile).normalize(); val keyPath = baseDir.resolve(keyFile).normalize()
        if (!Files.isRegularFile(certPath)) throw IllegalArgumentException("tls.cert not found: $certPath")
        if (!Files.isRegularFile(keyPath)) throw IllegalArgumentException("tls.key not found: $keyPath")
        val chain = try {
            CertificateFactory.getInstance("X.509").generateCertificates(ByteArrayInputStream(Files.readAllBytes(certPath))).map { it as X509Certificate }
        } catch (e: Exception) { throw IllegalArgumentException("tls.cert is not a PEM/DER certificate: ${e.message}") }
        if (chain.isEmpty()) throw IllegalArgumentException("tls.cert contains no certificate: $certPath")
        val key = privateKey(Files.readString(keyPath), keyPath.toString())
        return MockTlsMaterial(context(key, chain), chain, generated = false)
    }

    /** A fresh RSA-2048 key with a self-signed certificate valid for [names] (DNS names and IP literals), 1 year. */
    fun selfSigned(names: List<String>, commonName: String = "Lighthouse mock"): MockTlsMaterial {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val now = Instant.now()
        val der = Der.certificate(commonName, pair.public.encoded, pair.private, names, now.minusSeconds(3600), now.plusSeconds(365L * 24 * 3600))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        cert.verify(pair.public)
        return MockTlsMaterial(context(pair.private, listOf(cert)), listOf(cert), generated = true)
    }

    /** A self-signed certificate and its PKCS#8 key as PEM texts (to keep as files and serve with `tls: { cert, key }`). */
    fun selfSignedPem(names: List<String>, commonName: String = "Lighthouse mock"): Pair<String, String> {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val now = Instant.now()
        val der = Der.certificate(commonName, pair.public.encoded, pair.private, names, now.minusSeconds(3600), now.plusSeconds(365L * 24 * 3600))
        val enc = Base64.getMimeEncoder(64, "\n".toByteArray())
        return "-----BEGIN CERTIFICATE-----\n${enc.encodeToString(der)}\n-----END CERTIFICATE-----\n" to
            "-----BEGIN PRIVATE KEY-----\n${enc.encodeToString(pair.private.encoded)}\n-----END PRIVATE KEY-----\n"
    }

    fun pem(cert: X509Certificate): String =
        "-----BEGIN CERTIFICATE-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(cert.encoded) + "\n-----END CERTIFICATE-----\n"

    private fun context(key: PrivateKey, chain: List<X509Certificate>): SSLContext {
        val pass = CharArray(0)
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null); setKeyEntry("mock", key, pass, chain.toTypedArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pass) }
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, SecureRandom()) }
    }

    private fun privateKey(pemText: String, source: String): PrivateKey {
        if (pemText.contains("BEGIN ENCRYPTED PRIVATE KEY")) throw IllegalArgumentException("tls.key is encrypted; provide an unencrypted PKCS#8 key ($source)")
        if (pemText.contains("BEGIN RSA PRIVATE KEY") || pemText.contains("BEGIN EC PRIVATE KEY"))
            throw IllegalArgumentException("tls.key is in the legacy PKCS#1/SEC1 format; convert it to PKCS#8 ('BEGIN PRIVATE KEY') ($source)")
        val m = Regex("-----BEGIN PRIVATE KEY-----(.*?)-----END PRIVATE KEY-----", RegexOption.DOT_MATCHES_ALL).find(pemText)
            ?: throw IllegalArgumentException("tls.key has no 'BEGIN PRIVATE KEY' block ($source)")
        val bytes = try { Base64.getMimeDecoder().decode(m.groupValues[1]) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("tls.key is not valid base64 ($source)") }
        for (alg in listOf("RSA", "EC", "Ed25519")) runCatching { return KeyFactory.getInstance(alg).generatePrivate(PKCS8EncodedKeySpec(bytes)) }
        throw IllegalArgumentException("tls.key is not an RSA, EC or Ed25519 PKCS#8 key ($source)")
    }

    /** Just enough DER to write an X.509 v3 certificate. */
    private object Der {
        fun tlv(tag: Int, content: ByteArray): ByteArray {
            val o = ByteArrayOutputStream()
            o.write(tag)
            val n = content.size
            when {
                n < 0x80 -> o.write(n)
                n < 0x100 -> { o.write(0x81); o.write(n) }
                n < 0x10000 -> { o.write(0x82); o.write(n ushr 8); o.write(n and 0xFF) }
                else -> { o.write(0x83); o.write(n ushr 16); o.write((n ushr 8) and 0xFF); o.write(n and 0xFF) }
            }
            o.write(content)
            return o.toByteArray()
        }
        fun cat(vararg parts: ByteArray): ByteArray = ByteArrayOutputStream().also { o -> parts.forEach(o::write) }.toByteArray()
        fun seq(vararg parts: ByteArray) = tlv(0x30, cat(*parts))
        fun set(vararg parts: ByteArray) = tlv(0x31, cat(*parts))
        fun int(v: BigInteger) = tlv(0x02, v.toByteArray())
        fun octets(b: ByteArray) = tlv(0x04, b)
        fun bits(b: ByteArray) = tlv(0x03, byteArrayOf(0) + b)
        fun utf8(s: String) = tlv(0x0C, s.toByteArray(Charsets.UTF_8))
        val NULL = byteArrayOf(0x05, 0x00)
        val TRUE = byteArrayOf(0x01, 0x01, 0xFF.toByte())
        fun oid(dotted: String): ByteArray {
            val p = dotted.split('.').map { it.toLong() }
            val o = ByteArrayOutputStream()
            o.write((p[0] * 40 + p[1]).toInt())
            for (v in p.drop(2)) {
                val stack = ArrayList<Int>()
                var x = v
                stack += (x and 0x7F).toInt(); x = x ushr 7
                while (x > 0) { stack += ((x and 0x7F) or 0x80).toInt(); x = x ushr 7 }
                stack.reversed().forEach(o::write)
            }
            return tlv(0x06, o.toByteArray())
        }
        private val UTC = DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC)
        fun time(t: Instant) = tlv(0x17, UTC.format(t).toByteArray(Charsets.US_ASCII))

        private fun isIpLiteral(s: String) = s.contains(':') || Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(s)

        fun certificate(cn: String, spki: ByteArray, signer: PrivateKey, names: List<String>, notBefore: Instant, notAfter: Instant): ByteArray {
            val sha256Rsa = seq(oid("1.2.840.113549.1.1.11"), NULL)
            val name = seq(set(seq(oid("2.5.4.3"), utf8(cn))))
            val serial = BigInteger(159, SecureRandom()).setBit(0)
            val san = seq(*names.map { n ->
                // literals only: InetAddress.getByName never resolves an IP literal
                if (isIpLiteral(n)) tlv(0x87, InetAddress.getByName(n).address) else tlv(0x82, n.toByteArray(Charsets.US_ASCII))
            }.toTypedArray())
            val extensions = seq(
                seq(oid("2.5.29.19"), TRUE, octets(seq())),                                   // basicConstraints: critical, not a CA
                seq(oid("2.5.29.15"), TRUE, octets(tlv(0x03, byteArrayOf(5, 0xA0.toByte())))), // keyUsage: digitalSignature, keyEncipherment
                seq(oid("2.5.29.37"), octets(seq(oid("1.3.6.1.5.5.7.3.1")))),                  // extKeyUsage: serverAuth
                seq(oid("2.5.29.17"), octets(san)),                                            // subjectAltName
            )
            val tbs = seq(
                tlv(0xA0, int(BigInteger.TWO)), int(serial), sha256Rsa, name, seq(time(notBefore), time(notAfter)), name, spki, tlv(0xA3, extensions),
            )
            val signature = Signature.getInstance("SHA256withRSA").run { initSign(signer); update(tbs); sign() }
            return seq(tbs, sha256Rsa, bits(signature))
        }
    }
}
