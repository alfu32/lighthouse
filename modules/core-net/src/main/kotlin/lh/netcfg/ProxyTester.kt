package lh.netcfg

import lh.net.*
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket

enum class ProxyOutcome { OK, PROXY_AUTH_REQUIRED, PROXY_REFUSED, PROXY_UNREACHABLE, TLS_FAILED, UNREACHABLE, DECISION_FAILED, CANCELLED }

/** What the Test tool / `lh proxy test` shows. [via] never contains credentials. */
data class ProxyTestResult(
    val url: String,
    val decision: RouteDecision?,
    val outcome: ProxyOutcome,
    val message: String,
    val via: String?,
    val latencyMs: Long,
) {
    val ok: Boolean get() = outcome == ProxyOutcome.OK
    fun render(): String = buildString {
        append("target: ").append(url).append('\n')
        append("decision: ").append(decision?.routes?.joinToString(" -> ") { it.label } ?: "none").append('\n')
        decision?.let { append("because: ").append(it.reason).append('\n') }
        append("result: ").append(outcome.name).append(" - ").append(message)
        if (via != null) append(" (via ").append(via).append(", ").append(latencyMs).append(" ms)")
    }
}

/** Decides and then really connects (TCP, and a TLS handshake for https/wss) through the decision. Blocking; run it off the UI thread. */
object ProxyTester {
    fun test(resolver: ProxyResolver, url: String, timeoutMs: Int = 10_000, cancel: AtomicBoolean = AtomicBoolean(false), tlsPolicy: lh.model.TlsPolicy = lh.model.TlsPolicy.DEFAULT): ProxyTestResult {
        val target = try { ProxyTarget.parse(url) } catch (e: Exception) {
            return ProxyTestResult(url, null, ProxyOutcome.DECISION_FAILED, "not a valid URL: ${e.message}", null, 0)
        }
        val decision = try { resolver.resolve(target) } catch (e: ProxyResolutionException) {
            return ProxyTestResult(url, null, ProxyOutcome.DECISION_FAILED, e.message ?: "proxy decision failed", null, 0)
        }
        var last: ProxyTestResult? = null
        for (route in decision.routes.take(4)) {
            if (cancel.get()) return ProxyTestResult(url, decision, ProxyOutcome.CANCELLED, "cancelled", null, 0)
            val t0 = System.nanoTime()
            fun ms() = (System.nanoTime() - t0) / 1_000_000
            try {
                ProxyTunnel.connectVia(route, target.host, target.port, timeoutMs).use { s ->
                    if (target.scheme == "https" || target.scheme == "wss") {
                        try {
                            val ctx = lh.tls.TlsTrust.cached(tlsPolicy)
                            (ctx.socketFactory.createSocket(s, target.host, target.port, true) as SSLSocket).let { ssl ->
                                ctx.applyTo(ssl); ssl.soTimeout = timeoutMs; ssl.startHandshake()
                            }
                        } catch (e: IOException) {
                            return ProxyTestResult(url, decision, ProxyOutcome.TLS_FAILED, "the tunnel works but the TLS handshake with ${target.host} failed: ${e.message}", route.label, ms())
                        }
                    }
                }
                return ProxyTestResult(url, decision, ProxyOutcome.OK, if (target.scheme == "https" || target.scheme == "wss") "connected and TLS handshake completed" else "connected", route.label, ms())
            } catch (e: ProxyException) {
                last = ProxyTestResult(url, decision, when (e.kind) {
                    ProxyException.Kind.AUTH_REQUIRED -> ProxyOutcome.PROXY_AUTH_REQUIRED
                    ProxyException.Kind.REFUSED -> ProxyOutcome.PROXY_REFUSED
                    else -> ProxyOutcome.PROXY_UNREACHABLE
                }, e.message ?: "proxy error", route.label, ms())
            } catch (e: IOException) {
                last = ProxyTestResult(url, decision, ProxyOutcome.UNREACHABLE, "cannot connect to ${target.host}:${target.port}: ${e.message}", route.label, ms())
            }
        }
        return last ?: ProxyTestResult(url, decision, ProxyOutcome.UNREACHABLE, "no route", null, 0)
    }
}
