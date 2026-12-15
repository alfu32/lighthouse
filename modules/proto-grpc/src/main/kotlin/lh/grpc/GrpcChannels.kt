package lh.grpc

import io.grpc.InsecureChannelCredentials
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.TlsChannelCredentials
import io.grpc.okhttp.NegotiationType
import io.grpc.okhttp.OkHttpChannelBuilder
import java.io.File
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager
import lh.model.GrpcSpec
import lh.model.KeyValue

/**
 * Channel construction. Transport is grpc-okhttp: pure Java, no native libraries (so nothing to extract from the fat JAR),
 * works unchanged on Windows/macOS/Linux. TLS uses the JDK provider (ALPN is built into JDK 9+).
 */
internal object GrpcChannels {

    data class Endpoint(val target: String, val tls: Boolean)

    /** Accepts `host:port`, `dns:///host:port`, `grpc://…`, `http://…` (plaintext) and `grpcs://…`, `https://…` (TLS). */
    fun endpoint(spec: GrpcSpec): Endpoint {
        var t = spec.target.trim()
        var tls = spec.tls
        for ((prefix, secure) in listOf("grpcs://" to true, "https://" to true, "grpc://" to false, "http://" to false)) {
            if (t.startsWith(prefix, ignoreCase = true)) { t = t.substring(prefix.length); tls = tls || secure; break }
        }
        return Endpoint(t.trimEnd('/'), tls)
    }

    fun open(spec: GrpcSpec): ManagedChannel {
        val ep = endpoint(spec)
        require(ep.target.isNotEmpty()) { "gRPC target is empty" }
        if (ep.tls) require((spec.clientCertFile == null) == (spec.clientKeyFile == null)) {
            "mTLS needs both clientCertFile and clientKeyFile"
        }
        val skipVerify = ep.tls && spec.insecureSkipVerify
        val cb = if (!ep.tls) OkHttpChannelBuilder.forTarget(ep.target, InsecureChannelCredentials.create())
        else if (skipVerify) {
            // Credentials-based channels freeze hostname verification, so build the SSLContext ourselves.
            val ctx = SSLContext.getInstance("TLS")
            val km = if (spec.clientCertFile != null) Pem.keyManagers(File(spec.clientCertFile!!), File(spec.clientKeyFile!!)) else null
            ctx.init(km, arrayOf(TrustAll), null)
            OkHttpChannelBuilder.forTarget(ep.target).negotiationType(NegotiationType.TLS)
                .sslSocketFactory(ctx.socketFactory).hostnameVerifier { _, _ -> true }
        } else {
            val b = TlsChannelCredentials.newBuilder()
            spec.caCertFile?.let { b.trustManager(File(it)) }
            if (spec.clientCertFile != null) b.keyManager(File(spec.clientCertFile!!), File(spec.clientKeyFile!!))
            OkHttpChannelBuilder.forTarget(ep.target, b.build())
        }
        cb.userAgent("lighthouse")
            .maxInboundMessageSize(64 * 1024 * 1024)
            .disableRetry()
        spec.authority?.takeIf { it.isNotBlank() }?.let { cb.overrideAuthority(it) }
        return cb.build()
    }

    fun metadata(kvs: List<KeyValue>): Metadata {
        val md = Metadata()
        for (kv in kvs) {
            if (!kv.enabled || kv.key.isBlank()) continue
            val key = kv.key.trim().lowercase()
            if (key.endsWith("-bin")) {
                md.put(Metadata.Key.of(key, Metadata.BINARY_BYTE_MARSHALLER), Base64.getDecoder().decode(kv.value.trim()))
            } else {
                md.put(Metadata.Key.of(key, Metadata.ASCII_STRING_MARSHALLER), kv.value)
            }
        }
        return md
    }

    fun shutdown(c: ManagedChannel) {
        c.shutdownNow()
    }

    fun awaitQuietly(c: ManagedChannel, ms: Long) {
        runCatching { c.awaitTermination(ms, TimeUnit.MILLISECONDS) }
    }

    private object TrustAll : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}
