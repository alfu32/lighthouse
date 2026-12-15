package lh.ws

import lh.http.ClientCertificate
import lh.http.ProxyOptions
import lh.http.ProxyType
import lh.http.TlsOptions
import okhttp3.Authenticator
import okhttp3.ConnectionSpec
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Protocol
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import java.net.Socket

/**
 * Engine-wide WebSocket options. TLS and proxy reuse http-engine's public option types, with a deliberate subset of its
 * behaviour (see [buildWsClient]).
 */
data class WsEngineConfig(
    val connectTimeoutMs: Long = 30_000,
    val writeTimeoutMs: Long = 30_000,
    val tls: TlsOptions = TlsOptions(),
    val proxy: ProxyOptions = ProxyOptions.System,
    val userAgent: String = "Lighthouse/0.1",
)

/**
 * Builds the OkHttp client for one connection to [host].
 *
 * Supported: verify on/off, extra CA PEM files, client certificates (PKCS#12, or PEM chain + PKCS#8 / PKCS#1-RSA key; the first
 * entry whose `host` pattern matches [host]), TLS protocol/cipher restrictions, system / none / manual HTTP and SOCKS proxy
 * (HTTP proxy auth supported; no-proxy list supports exact, `.suffix`, `*.suffix`, `*`, no CIDR).
 * Not supported (unlike http-engine): SOCKS credentials, CIDR no-proxy rules, SEC1 EC and encrypted PEM keys.
 */
fun buildWsClient(cfg: WsEngineConfig, host: String = "", pingIntervalMs: Long = 0): OkHttpClient {
    val b = OkHttpClient.Builder()
        .connectTimeout(cfg.connectTimeoutMs, TimeUnit.MILLISECONDS)
        .writeTimeout(cfg.writeTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // long-lived connection: no read timeout
        .pingInterval(pingIntervalMs, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .protocols(listOf(Protocol.HTTP_1_1))
    applyProxy(b, cfg.proxy)
    val t = cfg.tls
    val customTls = !t.verify || t.caCertPem.isNotEmpty() || t.clientCerts.isNotEmpty()
    if (customTls) {
        val trust: X509TrustManager = if (!t.verify) TrustAll else composeTrust(t.caCertPem)
        val kms = keyManagers(t.clientCerts.firstOrNull { hostMatches(it.host, host) })
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kms, arrayOf<TrustManager>(trust), null)
        b.sslSocketFactory(ctx.socketFactory, trust)
        if (!t.verify) b.hostnameVerifier { _, _ -> true }
    }
    if (t.protocols != null || t.cipherSuites != null) {
        val spec = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS).apply {
            t.protocols?.let { tlsVersions(*it.toTypedArray()) }
            t.cipherSuites?.let { cipherSuites(*it.toTypedArray()) }
        }.build()
        b.connectionSpecs(listOf(spec, ConnectionSpec.CLEARTEXT))
    }
    return b.build()
}

internal fun hostMatches(pattern: String?, host: String): Boolean {
    if (pattern == null) return true
    val p = pattern.lowercase(); val h = host.lowercase()
    return if (p.startsWith("*.")) h.endsWith(p.substring(1)) else p == h
}

// ---- proxy -------------------------------------------------------------------------------------------------------------------

private fun applyProxy(b: OkHttpClient.Builder, proxy: ProxyOptions) {
    when (proxy) {
        ProxyOptions.None -> b.proxy(Proxy.NO_PROXY)
        ProxyOptions.System -> b.proxySelector(ProxySelector.getDefault() ?: NoProxySelector)
        is ProxyOptions.Manual -> {
            b.proxySelector(ManualProxySelector(proxy))
            if (proxy.username != null && proxy.password != null && proxy.type == ProxyType.HTTP) {
                b.proxyAuthenticator(Authenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null
                    else response.request.newBuilder().header("Proxy-Authorization", Credentials.basic(proxy.username!!, proxy.password!!)).build()
                })
            }
        }
    }
}

private object NoProxySelector : ProxySelector() {
    override fun select(uri: URI?) = listOf(Proxy.NO_PROXY)
    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
}

private class ManualProxySelector(private val p: ProxyOptions.Manual) : ProxySelector() {
    private val proxy = Proxy(if (p.type == ProxyType.SOCKS) Proxy.Type.SOCKS else Proxy.Type.HTTP, InetSocketAddress.createUnresolved(p.host, p.port))
    override fun select(uri: URI?): List<Proxy> {
        val host = uri?.host ?: return listOf(proxy)
        return if (p.noProxy.any { bypass(it, host) }) listOf(Proxy.NO_PROXY) else listOf(proxy)
    }
    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
    private fun bypass(rule: String, host: String): Boolean {
        val r = rule.trim().lowercase(); val h = host.lowercase()
        return when {
            r == "*" -> true
            r.startsWith("*.") -> h.endsWith(r.substring(1))
            r.startsWith(".") -> h.endsWith(r)
            else -> h == r || h.endsWith(".$r")
        }
    }
}

// ---- TLS ---------------------------------------------------------------------------------------------------------------------

private object TrustAll : X509ExtendedTrustManager() {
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

/** System roots plus the given PEM CA files. */
private fun composeTrust(caFiles: List<Path>): X509TrustManager {
    val system = systemTrust()
    if (caFiles.isEmpty()) return system
    val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    var n = 0
    for (f in caFiles) for (c in readCertificates(f)) ks.setCertificateEntry("lh-ca-${n++}", c)
    val tf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
    val custom = tf.trustManagers.filterIsInstance<X509TrustManager>().first()
    return object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            try { system.checkServerTrusted(chain, authType) } catch (e: java.security.cert.CertificateException) { custom.checkServerTrusted(chain, authType) }
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers + custom.acceptedIssuers
    }
}

internal fun readCertificates(file: Path): List<X509Certificate> =
    Files.newInputStream(file).use { CertificateFactory.getInstance("X.509").generateCertificates(it) }.filterIsInstance<X509Certificate>()

private fun keyManagers(cc: ClientCertificate?): Array<KeyManager>? {
    if (cc == null) return null
    val password = (cc.password ?: "").toCharArray()
    val ks = KeyStore.getInstance("PKCS12")
    if (cc.pkcs12 != null) {
        Files.newInputStream(cc.pkcs12!!).use { ks.load(it, password) }
    } else {
        val certFile = requireNotNull(cc.certPem) { "client certificate needs pkcs12 or certPem+keyPem" }
        val keyFile = requireNotNull(cc.keyPem) { "client certificate needs keyPem" }
        ks.load(null, null)
        val chain: Array<Certificate> = readCertificates(certFile).toTypedArray()
        require(chain.isNotEmpty()) { "no certificate found in $certFile" }
        ks.setKeyEntry("lh-client", readPrivateKey(keyFile), password, chain)
    }
    val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, password) }
    return kmf.keyManagers
}

/** PKCS#8 ("PRIVATE KEY") or PKCS#1 RSA ("RSA PRIVATE KEY"), unencrypted. */
private fun readPrivateKey(file: Path): PrivateKey {
    val text = Files.readString(file)
    val m = Regex("-----BEGIN ([A-Z ]+)-----([^-]+)-----END \\1-----").find(text) ?: throw IllegalArgumentException("no PEM block in $file")
    val der = Base64.getMimeDecoder().decode(m.groupValues[2])
    return when (m.groupValues[1]) {
        "PRIVATE KEY" -> pkcs8(der)
        "RSA PRIVATE KEY" -> pkcs8(wrapPkcs1Rsa(der))
        "ENCRYPTED PRIVATE KEY" -> throw IllegalArgumentException("encrypted private keys are not supported; use PKCS#12")
        else -> throw IllegalArgumentException("unsupported key type '${m.groupValues[1]}' (use PKCS#8 or PKCS#12)")
    }
}

private fun pkcs8(der: ByteArray): PrivateKey {
    val spec = PKCS8EncodedKeySpec(der)
    for (alg in listOf("RSA", "EC", "Ed25519")) try { return KeyFactory.getInstance(alg).generatePrivate(spec) } catch (_: Exception) {}
    throw IllegalArgumentException("unsupported PKCS#8 key algorithm")
}

/** Wraps a PKCS#1 RSAPrivateKey in a PKCS#8 PrivateKeyInfo (rsaEncryption, NULL params). */
private fun wrapPkcs1Rsa(pkcs1: ByteArray): ByteArray {
    val algId = byteArrayOf(0x30, 0x0d, 0x06, 0x09, 0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00)
    val octet = der(0x04, pkcs1)
    return der(0x30, byteArrayOf(0x02, 0x01, 0x00) + algId + octet)
}

private fun der(tag: Int, content: ByteArray): ByteArray {
    val len = content.size
    val lenBytes = when {
        len < 0x80 -> byteArrayOf(len.toByte())
        len < 0x100 -> byteArrayOf(0x81.toByte(), len.toByte())
        len < 0x10000 -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), len.toByte())
        else -> byteArrayOf(0x83.toByte(), (len shr 16).toByte(), (len shr 8).toByte(), len.toByte())
    }
    return byteArrayOf(tag.toByte()) + lenBytes + content
}
