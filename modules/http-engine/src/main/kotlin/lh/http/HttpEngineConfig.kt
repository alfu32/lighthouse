package lh.http

import java.nio.file.Path

/** Engine-wide options (FR-HTTP-04..07). One config per engine; create a new engine for an isolated run. */
data class HttpEngineConfig(
    val connectTimeoutMs: Long = 30_000,
    val readTimeoutMs: Long = 60_000,
    val writeTimeoutMs: Long = 60_000,
    /** Per-hop total timeout including body download; 0 = none. */
    val callTimeoutMs: Long = 0,
    val followRedirects: Boolean = true,
    val maxRedirects: Int = 10,
    /** When true, 301/302 keep the original method (e.g. POST) instead of switching to GET. 303 always becomes GET. */
    val preserveMethodOnRedirect: Boolean = false,
    val http2: Boolean = true,
    val tls: TlsOptions = TlsOptions(),
    /**
     * Base TLS trust policy (FR-TLS) for requests that do not carry their own ([lh.exec.ResolvedRequest.tls]); null = the default policy
     * (JVM store + OS store) plus [TlsOptions.caCertPem]; [TlsOptions.verify] = false makes "trust everything" the base.
     */
    val trust: lh.model.TlsPolicy? = null,
    val proxy: ProxyOptions = ProxyOptions.Resolved(lh.net.ProxyContext.resolver),
    /** null disables cookies entirely. */
    val cookieStore: CookieStore? = InMemoryCookieStore(),
    /** Decode gzip/deflate/br bodies; when false the engine sends `Accept-Encoding: identity` unless the request sets it. */
    val decompress: Boolean = true,
    /** Bodies larger than this are streamed to [spillDir]; the response then carries only [previewBytes] of them. */
    val spillThresholdBytes: Long = 10L shl 20,
    val previewBytes: Int = 256 shl 10,
    val spillDir: Path = Path.of(System.getProperty("java.io.tmpdir")),
    val userAgent: String = "Lighthouse/0.1",
)

/** TLS settings (FR-HTTP-05). */
data class TlsOptions(
    /** false = trust every certificate and skip hostname verification. */
    val verify: Boolean = true,
    /** Extra trusted CA certificates (PEM, may contain several); added to the system trust store. */
    val caCertPem: List<Path> = emptyList(),
    val clientCerts: List<ClientCertificate> = emptyList(),
    /** Java protocol names, e.g. "TLSv1.2", "TLSv1.3"; null = defaults. */
    val protocols: List<String>? = null,
    /** Java cipher suite names; null = defaults. */
    val cipherSuites: List<String>? = null,
)

/**
 * Client certificate for mTLS. Either [pkcs12] (+[password]) or [certPem] + [keyPem] (PKCS#8, PKCS#1 RSA or SEC1 EC, unencrypted).
 * [host] limits use to that peer host ("api.example.com" or "*.example.com"); null = any host.
 */
data class ClientCertificate(
    val host: String? = null,
    val pkcs12: Path? = null,
    val password: String? = null,
    val certPem: Path? = null,
    val keyPem: Path? = null,
)

enum class ProxyType { HTTP, SOCKS }

/** Proxy settings (FR-HTTP-06). */
sealed interface ProxyOptions {
    /** Use the JVM's default ProxySelector (honours http.proxyHost, https.proxyHost, socksProxyHost, ...). */
    data object System : ProxyOptions
    data object None : ProxyOptions
    /** Routes decided per request by the shared [lh.net.ProxyResolver] (modes none/system/manual/PAC, env vars, no-proxy list; FR-PROXY-*). */
    data class Resolved(val resolver: lh.net.ProxyResolver) : ProxyOptions
    data class Manual(
        val type: ProxyType = ProxyType.HTTP,
        val host: String,
        val port: Int,
        val username: String? = null,
        val password: String? = null,
        /** Hosts bypassing the proxy: "*", "localhost", ".example.com", "*.example.com", "example.com" (and subdomains), IPv4/IPv6 CIDR. */
        val noProxy: List<String> = emptyList(),
    ) : ProxyOptions
}
