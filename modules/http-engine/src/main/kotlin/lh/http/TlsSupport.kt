package lh.http

import okhttp3.ConnectionSpec
import okhttp3.TlsVersion
import java.io.ByteArrayInputStream
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

internal class TlsMaterial(val sslContext: SSLContext, val trustManager: X509TrustManager, val verifyHostnames: Boolean)

internal fun TlsOptions.isDefault(): Boolean =
    verify && caCertPem.isEmpty() && clientCerts.isEmpty()

internal fun buildTls(opts: TlsOptions): TlsMaterial {
    val trust: X509TrustManager = if (!opts.verify) TrustAll else composeTrust(opts.caCertPem)
    val keyManagers = if (opts.clientCerts.isEmpty()) null else arrayOf(HostKeyManager(opts.clientCerts.map(::loadClientCert)))
    val ctx = SSLContext.getInstance("TLS")
    ctx.init(keyManagers, arrayOf<TrustManager>(trust), null)
    return TlsMaterial(ctx, trust, opts.verify)
}

internal fun connectionSpecs(opts: TlsOptions): List<ConnectionSpec> {
    if (opts.protocols == null && opts.cipherSuites == null) return listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT)
    val tls = ConnectionSpec.Builder(ConnectionSpec.COMPATIBLE_TLS).apply {
        opts.protocols?.let { p -> tlsVersions(*p.map { TlsVersion.forJavaName(it) }.toTypedArray()) }
        opts.cipherSuites?.let { c -> cipherSuites(*c.toTypedArray()) }
    }.build()
    return listOf(tls, ConnectionSpec.CLEARTEXT)
}

/** Accepts anything; extends X509ExtendedTrustManager so the JDK does not add its own algorithm-constraint wrapper. */
internal object TrustAll : X509ExtendedTrustManager() {
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {}
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {}
    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {}
    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {}
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

private fun systemTrust(): X509TrustManager {
    val f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    f.init(null as KeyStore?)
    return f.trustManagers.filterIsInstance<X509TrustManager>().first()
}

private fun composeTrust(caFiles: List<Path>): X509TrustManager {
    val system = systemTrust()
    if (caFiles.isEmpty()) return system
    val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    var n = 0
    for (file in caFiles) for (cert in readCertificates(file)) ks.setCertificateEntry("lh-ca-${n++}", cert)
    require(n > 0) { "No certificates found in CA bundle(s): $caFiles" }
    val f = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
    val custom = f.trustManagers.filterIsInstance<X509TrustManager>().first()
    return object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            try {
                custom.checkServerTrusted(chain, authType)
            } catch (e: java.security.cert.CertificateException) {
                try {
                    system.checkServerTrusted(chain, authType)
                } catch (_: java.security.cert.CertificateException) {
                    throw e
                }
            }
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + custom.acceptedIssuers
    }
}

// ---- PEM / PKCS12 loading ----------------------------------------------------------------------------------------

private val PEM_BLOCK = Regex("-----BEGIN ([A-Z0-9 ]+)-----([\\s\\S]*?)-----END \\1-----")

private fun pemBlocks(text: String): List<Pair<String, ByteArray>> =
    PEM_BLOCK.findAll(text).map { it.groupValues[1] to Base64.getMimeDecoder().decode(it.groupValues[2].trim()) }.toList()

internal fun readCertificates(file: Path): List<X509Certificate> {
    val cf = CertificateFactory.getInstance("X.509")
    return pemBlocks(Files.readString(file)).filter { it.first == "CERTIFICATE" || it.first == "TRUSTED CERTIFICATE" }
        .map { cf.generateCertificate(ByteArrayInputStream(it.second)) as X509Certificate }
}

internal class ClientIdentity(val host: String?, val key: PrivateKey, val chain: Array<X509Certificate>)

internal fun loadClientCert(c: ClientCertificate): ClientIdentity {
    if (c.pkcs12 != null) {
        val ks = KeyStore.getInstance("PKCS12")
        Files.newInputStream(c.pkcs12).use { ks.load(it, c.password?.toCharArray()) }
        val alias = ks.aliases().toList().firstOrNull { ks.isKeyEntry(it) }
            ?: throw IllegalArgumentException("No private key entry in ${c.pkcs12}")
        val key = ks.getKey(alias, c.password?.toCharArray()) as PrivateKey
        val chain = ks.getCertificateChain(alias).map { it as X509Certificate }.toTypedArray()
        return ClientIdentity(c.host, key, chain)
    }
    val certFile = requireNotNull(c.certPem) { "Client certificate needs pkcs12 or certPem+keyPem" }
    val keyFile = requireNotNull(c.keyPem) { "Client certificate needs keyPem" }
    val chain = readCertificates(certFile).toTypedArray()
    require(chain.isNotEmpty()) { "No certificate in $certFile" }
    return ClientIdentity(c.host, parsePrivateKey(Files.readString(keyFile)), chain)
}

internal fun parsePrivateKey(pem: String): PrivateKey {
    val (type, der) = pemBlocks(pem).firstOrNull { it.first.endsWith("PRIVATE KEY") }
        ?: throw IllegalArgumentException("No PEM private key block found")
    val pkcs8 = when (type) {
        "PRIVATE KEY" -> der
        "RSA PRIVATE KEY" -> Der.rsaPkcs1ToPkcs8(der)
        "EC PRIVATE KEY" -> Der.sec1ToPkcs8(der)
        "ENCRYPTED PRIVATE KEY" -> throw IllegalArgumentException("Encrypted private keys are not supported; use a PKCS#12 file or decrypt the key")
        else -> throw IllegalArgumentException("Unsupported PEM key type: $type")
    }
    val spec = PKCS8EncodedKeySpec(pkcs8)
    for (alg in listOf("RSA", "EC", "Ed25519", "RSASSA-PSS")) {
        try {
            return KeyFactory.getInstance(alg).generatePrivate(spec)
        } catch (_: java.security.spec.InvalidKeySpecException) {
        }
    }
    throw IllegalArgumentException("Unsupported private key algorithm")
}

/** Picks a client identity by peer host during the handshake. */
internal class HostKeyManager(private val ids: List<ClientIdentity>) : X509ExtendedKeyManager() {
    private fun alias(i: Int) = "lh-client-$i"

    private fun peerHost(socket: Socket?): String? = when (socket) {
        is SSLSocket -> socket.handshakeSession?.peerHost ?: socket.inetAddress?.hostName
        else -> socket?.inetAddress?.hostName
    }

    private fun hostMatches(pattern: String?, host: String?): Boolean = when {
        pattern == null -> true
        host == null -> false
        pattern.startsWith("*.") -> host.endsWith(pattern.substring(1), ignoreCase = true)
        else -> pattern.equals(host, ignoreCase = true)
    }

    private fun keyTypeOk(id: ClientIdentity, types: Array<String>?): Boolean =
        types.isNullOrEmpty() || types.any { it.startsWith(id.key.algorithm, ignoreCase = true) || (id.key.algorithm == "EC" && it.startsWith("EC")) || (id.key.algorithm == "RSA" && it == "RSASSA-PSS") }

    private fun choose(types: Array<String>?, host: String?): String? {
        val candidates = ids.withIndex().filter { keyTypeOk(it.value, types) }
        val exact = candidates.firstOrNull { it.value.host != null && hostMatches(it.value.host, host) }
        val any = candidates.firstOrNull { it.value.host == null }
        return (exact ?: any)?.let { alias(it.index) }
    }

    override fun chooseClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, socket: Socket?) = choose(keyType, peerHost(socket))
    override fun chooseEngineClientAlias(keyType: Array<String>?, issuers: Array<Principal>?, engine: SSLEngine?) = choose(keyType, engine?.peerHost)
    override fun getClientAliases(keyType: String?, issuers: Array<Principal>?): Array<String> = ids.indices.map(::alias).toTypedArray()
    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = ids.getOrNull(aliasIndex(alias))?.chain
    override fun getPrivateKey(alias: String?): PrivateKey? = ids.getOrNull(aliasIndex(alias))?.key
    override fun getServerAliases(keyType: String?, issuers: Array<Principal>?): Array<String>? = null
    override fun chooseServerAlias(keyType: String?, issuers: Array<Principal>?, socket: Socket?): String? = null
    private fun aliasIndex(alias: String?) = alias?.removePrefix("lh-client-")?.toIntOrNull() ?: -1
}

/** Minimal DER helpers to convert legacy PEM key formats to PKCS#8. */
internal object Der {
    private fun len(n: Int): ByteArray = when {
        n < 0x80 -> byteArrayOf(n.toByte())
        n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
        n < 0x10000 -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        else -> byteArrayOf(0x83.toByte(), (n shr 16).toByte(), (n shr 8).toByte(), n.toByte())
    }

    fun tlv(tag: Int, content: ByteArray): ByteArray = byteArrayOf(tag.toByte()) + len(content.size) + content

    private val RSA_ALG_ID = tlv(0x30, tlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01)) + byteArrayOf(0x05, 0x00))
    private val EC_PUBLIC_KEY_OID = tlv(0x06, byteArrayOf(0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01))

    fun rsaPkcs1ToPkcs8(pkcs1: ByteArray): ByteArray =
        tlv(0x30, tlv(0x02, byteArrayOf(0)) + RSA_ALG_ID + tlv(0x04, pkcs1))

    /** SEC1 ECPrivateKey (with [0] curve parameters) -> PKCS#8. */
    fun sec1ToPkcs8(sec1: ByteArray): ByteArray {
        var p = 0
        fun readLen(): Int {
            val b = sec1[p++].toInt() and 0xFF
            if (b < 0x80) return b
            var n = 0
            repeat(b and 0x7F) { n = (n shl 8) or (sec1[p++].toInt() and 0xFF) }
            return n
        }
        require(sec1[p++].toInt() == 0x30) { "Bad SEC1 key" }
        readLen()
        require(sec1[p++].toInt() == 0x02) { "Bad SEC1 key" }
        val versionLen = readLen()
        p += versionLen
        require(sec1[p++].toInt() == 0x04) { "Bad SEC1 key" }
        val keyLen = readLen()
        p += keyLen
        require(p < sec1.size && (sec1[p++].toInt() and 0xFF) == 0xA0) { "EC key has no curve parameters; convert with: openssl pkcs8 -topk8 -nocrypt" }
        val l = readLen()
        val curveOid = sec1.copyOfRange(p, p + l)
        return tlv(0x30, tlv(0x02, byteArrayOf(0)) + tlv(0x30, EC_PUBLIC_KEY_OID + curveOid) + tlv(0x04, sec1))
    }
}
