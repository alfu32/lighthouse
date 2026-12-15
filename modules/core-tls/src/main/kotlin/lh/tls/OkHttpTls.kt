package lh.tls

import lh.model.TlsPolicy
import okhttp3.OkHttpClient
import javax.net.ssl.KeyManager

/** One-call TLS setup for OkHttp-based engines (OkHttp is a compile-only dependency of this module). */
object OkHttpTls {
    /** Installs the trust material of [policy] (and optional client-certificate [keyManagers]) on [builder]. */
    fun apply(builder: OkHttpClient.Builder, policy: TlsPolicy, keyManagers: Array<KeyManager>? = null): OkHttpClient.Builder {
        val ctx = if (keyManagers == null) TlsTrust.cached(policy) else TlsTrust.context(policy, keyManagers)
        builder.sslSocketFactory(ctx.socketFactory, ctx.trustManager)
        builder.hostnameVerifier(ctx.hostnameVerifier)
        return builder
    }
}
