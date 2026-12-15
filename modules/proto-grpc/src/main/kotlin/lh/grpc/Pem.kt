package lh.grpc

import java.io.File
import java.io.FileInputStream
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory

/** Minimal PEM loading (X.509 chain + PKCS#8 key) for the skip-verify path, which cannot use grpc's credentials API. */
internal object Pem {
    fun keyManagers(certFile: File, keyFile: File): Array<KeyManager> {
        val chain = FileInputStream(certFile).use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
            .map { it as X509Certificate }
        require(chain.isNotEmpty()) { "no certificate in ${certFile.name}" }
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null) }
        val pass = CharArray(0)
        ks.setKeyEntry("client", privateKey(keyFile), pass, chain.toTypedArray())
        return KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pass) }.keyManagers
    }

    private fun privateKey(f: File): PrivateKey {
        val text = f.readText()
        val m = Regex("-----BEGIN PRIVATE KEY-----(.*?)-----END PRIVATE KEY-----", RegexOption.DOT_MATCHES_ALL).find(text)
            ?: throw IllegalArgumentException("${f.name} must be an unencrypted PKCS#8 PEM (BEGIN PRIVATE KEY)")
        val der = Base64.getMimeDecoder().decode(m.groupValues[1])
        for (alg in listOf("RSA", "EC", "Ed25519", "RSASSA-PSS")) {
            try { return KeyFactory.getInstance(alg).generatePrivate(PKCS8EncodedKeySpec(der)) } catch (_: Exception) {}
        }
        throw IllegalArgumentException("unsupported private key type in ${f.name}")
    }
}
