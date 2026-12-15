package lh.grpc

import io.grpc.InsecureChannelCredentials
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.okhttp.NegotiationType
import io.grpc.okhttp.OkHttpChannelBuilder
import java.io.File
import java.util.Base64
import java.util.concurrent.TimeUnit
import lh.model.GrpcSpec
import lh.model.KeyValue
import lh.model.TlsPolicy
import lh.tls.TlsTrust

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

    /** The policy a spec asks for on its own (direct engine use): `insecureSkipVerify` and `caCertFile` on top of the default policy. */
    fun specPolicy(spec: GrpcSpec): TlsPolicy = TlsPolicy(
        verify = !spec.insecureSkipVerify,
        trustedCerts = listOfNotNull(spec.caCertFile?.takeIf { it.isNotBlank() }?.let { File(it).absoluteFile.normalize().path }),
    )

    /** Host and port the TLS peer is checked against (the authority override when set). */
    fun peer(spec: GrpcSpec): Pair<String, Int> {
        val target = endpoint(spec).target.substringAfterLast('/')
        val authority = spec.authority?.takeIf { it.isNotBlank() }
        val port = target.substringAfterLast(':', "").toIntOrNull() ?: 443
        val hostPart = (authority ?: target).let { if (it.startsWith("[")) it.substringBefore(']').removePrefix("[") else it.substringBeforeLast(':', it) }
        return hostPart to port
    }

    /**
     * Opens the channel. Server trust follows [policy] (the runner's resolved policy, FR-TLS) or, without one, [specPolicy]:
     * the same decision as every other engine, so the SSLContext is always ours (credentials-based channels would use the JVM store only).
     */
    fun open(spec: GrpcSpec, policy: TlsPolicy? = null): ManagedChannel {
        val ep = endpoint(spec)
        require(ep.target.isNotEmpty()) { "gRPC target is empty" }
        if (ep.tls) require((spec.clientCertFile == null) == (spec.clientKeyFile == null)) {
            "mTLS needs both clientCertFile and clientKeyFile"
        }
        val cb = if (!ep.tls) OkHttpChannelBuilder.forTarget(ep.target, InsecureChannelCredentials.create())
        else {
            val km = if (spec.clientCertFile != null) Pem.keyManagers(File(spec.clientCertFile!!), File(spec.clientKeyFile!!)) else null
            val p = policy ?: specPolicy(spec)
            val ctx = if (km == null) TlsTrust.cached(p) else TlsTrust.context(p, km)
            OkHttpChannelBuilder.forTarget(ep.target).negotiationType(NegotiationType.TLS)
                .sslSocketFactory(ctx.socketFactory).hostnameVerifier(ctx.hostnameVerifier)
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
}
