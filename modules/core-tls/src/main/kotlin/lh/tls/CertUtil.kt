package lh.tls

import lh.exec.CertInfo
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Base64

/** Small certificate helpers shared by the trust manager, the inspector and the UI. */
object CertUtil {
    /** SHA-256 fingerprint of the DER encoding, upper-case hex with colons (the format browsers and `openssl x509 -fingerprint` print). */
    fun sha256(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(it) }

    /** Normalizes a fingerprint typed or pasted in any common form (colons, spaces, case) to lower-case hex. */
    fun normalizeFingerprint(s: String): String = s.filter { it.isLetterOrDigit() }.lowercase()

    fun toPem(cert: X509Certificate): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(cert.encoded)
        return "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
    }

    fun parsePem(pem: String): List<X509Certificate> {
        val cf = CertificateFactory.getInstance("X.509")
        return PEM_BLOCK.findAll(pem)
            .filter { it.groupValues[1] == "CERTIFICATE" || it.groupValues[1] == "TRUSTED CERTIFICATE" }
            .map { cf.generateCertificate(ByteArrayInputStream(Base64.getMimeDecoder().decode(it.groupValues[2].trim()))) as X509Certificate }
            .toList()
    }

    fun isSelfSigned(cert: X509Certificate): Boolean =
        cert.subjectX500Principal == cert.issuerX500Principal && runCatching { cert.verify(cert.publicKey); true }.getOrDefault(false)

    /** DNS and IP subject alternative names (as text). */
    fun sans(cert: X509Certificate): List<String> = try {
        cert.subjectAlternativeNames.orEmpty().mapNotNull { e ->
            val type = e.getOrNull(0) as? Int
            val value = e.getOrNull(1) as? String
            if ((type == 2 || type == 7) && value != null) value else null
        }
    } catch (_: Exception) { emptyList() }

    fun info(cert: X509Certificate): CertInfo = CertInfo(
        subject = cert.subjectX500Principal.name,
        issuer = cert.issuerX500Principal.name,
        notBefore = cert.notBefore.toInstant(),
        notAfter = cert.notAfter.toInstant(),
        sha256 = sha256(cert),
        sans = sans(cert),
        selfSigned = isSelfSigned(cert),
        pem = toPem(cert),
    )

    /** `<common-name>-<first 8 hex of the fingerprint>`: a stable, readable file stem for a stored certificate. */
    fun fileStem(cert: X509Certificate): String {
        val cn = Regex("(?:^|,)\\s*CN=([^,]+)", RegexOption.IGNORE_CASE).find(cert.subjectX500Principal.name)?.groupValues?.get(1)
            ?: cert.subjectX500Principal.name
        val slug = cn.lowercase().replace(Regex("[^a-z0-9.]+"), "-").trim('-').take(40).ifEmpty { "certificate" }
        return slug + "-" + normalizeFingerprint(sha256(cert)).take(8)
    }

    internal fun isIpLiteral(host: String): Boolean =
        host.contains(':') || Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(host)

    internal fun ipBytes(host: String): ByteArray? = try {
        if (isIpLiteral(host)) InetAddress.getByName(host.removePrefix("[").removeSuffix("]")).address else null
    } catch (_: Exception) { null }

    private val PEM_BLOCK = Regex("-----BEGIN ([A-Z0-9 ]+)-----([\\s\\S]*?)-----END \\1-----")
}

/** Host name matching against a certificate's subject alternative names (RFC 6125: SAN only, wildcard only as the whole left-most label). */
internal object HostMatch {
    fun matches(host: String, cert: X509Certificate): Boolean {
        val h = host.removePrefix("[").removeSuffix("]").lowercase().trimEnd('.')
        val ip = CertUtil.ipBytes(h)
        val entries = try { cert.subjectAlternativeNames.orEmpty() } catch (_: Exception) { return false }
        for (e in entries) {
            val type = e.getOrNull(0) as? Int ?: continue
            val value = (e.getOrNull(1) as? String)?.lowercase()?.trimEnd('.') ?: continue
            if (ip != null) {
                if (type == 7 && CertUtil.ipBytes(value)?.contentEquals(ip) == true) return true
            } else if (type == 2) {
                if (value == h) return true
                if (value.startsWith("*.") && h.endsWith(value.substring(1))) {
                    val prefix = h.removeSuffix(value.substring(1))
                    if (prefix.isNotEmpty() && !prefix.contains('.')) return true
                }
            }
        }
        return false
    }
}
