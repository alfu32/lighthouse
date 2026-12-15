package lh.tls

import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/** Loads trusted certificates from files and directories: PEM bundles, DER/CRT/CER, PKCS#7, PKCS#12 and JKS stores. */
object CertFiles {
    private val EXTENSIONS = setOf("pem", "crt", "cer", "der", "p7b", "p7c", "p12", "pfx", "jks")
    private val STORE_PASSWORDS = listOf("", "changeit")

    /** Certificates of every entry of [paths]; a missing path or an entry without certificates is an error that names the file. */
    fun load(paths: List<String>): List<X509Certificate> = paths.flatMap { loadEntry(Path.of(it)) }

    fun loadEntry(path: Path): List<X509Certificate> {
        require(Files.exists(path)) { "Trusted certificate not found: $path" }
        if (Files.isDirectory(path)) {
            val files = Files.list(path).use { s -> s.filter { Files.isRegularFile(it) && it.fileName.toString().substringAfterLast('.', "").lowercase() in EXTENSIONS }.sorted().toList() }
            val certs = files.flatMap { runCatching { loadFile(it) }.getOrDefault(emptyList()) }
            require(certs.isNotEmpty()) { "No certificates found in directory: $path" }
            return certs
        }
        return loadFile(path)
    }

    fun loadFile(path: Path): List<X509Certificate> {
        val bytes = Files.readAllBytes(path)
        val text = String(bytes, Charsets.ISO_8859_1)
        if (text.contains("-----BEGIN CERTIFICATE-----") || text.contains("-----BEGIN TRUSTED CERTIFICATE-----")) {
            val certs = CertUtil.parsePem(text)
            require(certs.isNotEmpty()) { "No certificate found in $path" }
            return certs
        }
        val cf = CertificateFactory.getInstance("X.509")
        val direct = runCatching { cf.generateCertificates(ByteArrayInputStream(bytes)).filterIsInstance<X509Certificate>() }.getOrDefault(emptyList())
        if (direct.isNotEmpty()) return direct
        for (type in listOf("PKCS12", "JKS")) for (pw in STORE_PASSWORDS) {
            val ks = runCatching { KeyStore.getInstance(type).also { it.load(ByteArrayInputStream(bytes), pw.toCharArray()) } }.getOrNull() ?: continue
            val certs = ks.aliases().toList().flatMap { a ->
                (ks.getCertificateChain(a)?.toList() ?: listOfNotNull(ks.getCertificate(a))).filterIsInstance<X509Certificate>()
            }.distinctBy { CertUtil.sha256(it) }
            if (certs.isNotEmpty()) return certs
        }
        throw IllegalArgumentException("Not a certificate file (expected PEM, DER, PKCS#7, PKCS#12 or JKS): $path")
    }
}
