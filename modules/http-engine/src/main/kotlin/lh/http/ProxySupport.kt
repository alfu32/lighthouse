package lh.http

import okhttp3.Authenticator
import okhttp3.Credentials
import okhttp3.OkHttpClient
import java.io.IOException
import java.net.Authenticator as JavaAuthenticator
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PasswordAuthentication
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

internal class ConfiguredProxySelector(private val opts: ProxyOptions.Manual) : ProxySelector() {
    private val proxy = Proxy(
        if (opts.type == ProxyType.SOCKS) Proxy.Type.SOCKS else Proxy.Type.HTTP,
        InetSocketAddress.createUnresolved(opts.host, opts.port),
    )

    override fun select(uri: URI?): List<Proxy> {
        val host = uri?.host ?: return listOf(proxy)
        return if (opts.noProxy.any { matchesNoProxy(it, host) }) listOf(Proxy.NO_PROXY) else listOf(proxy)
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
}

internal fun matchesNoProxy(rule: String, hostRaw: String): Boolean {
    val host = hostRaw.trim('[', ']').lowercase()
    val r = rule.trim().lowercase()
    if (r.isEmpty()) return false
    if (r == "*") return true
    if (r.contains('/')) return cidrMatches(r, host)
    if (r.startsWith("*.")) return host.endsWith(r.substring(1))
    if (r.startsWith(".")) return host.endsWith(r) || host == r.substring(1)
    return host == r || host.endsWith(".$r")
}

private fun cidrMatches(cidr: String, host: String): Boolean {
    val (net, bitsStr) = cidr.split('/', limit = 2)
    val bits = bitsStr.toIntOrNull() ?: return false
    // Only literal IP hosts can be matched without a DNS lookup.
    if (!host.matches(Regex("[0-9.]+|[0-9a-f:]+"))) return false
    val a = runCatching { InetAddress.getByName(net).address }.getOrNull() ?: return false
    val b = runCatching { InetAddress.getByName(host).address }.getOrNull() ?: return false
    if (a.size != b.size || bits > a.size * 8) return false
    for (i in 0 until bits) {
        val mask = 0x80 shr (i % 8)
        if ((a[i / 8].toInt() and mask) != (b[i / 8].toInt() and mask)) return false
    }
    return true
}

/**
 * Answers 407 challenges (plain HTTP and CONNECT). NTLM is preferred when the proxy offers it: type 1 on the bare challenge,
 * type 3 on the proxy's type 2 (the proxy authenticates the connection, which OkHttp keeps for the follow-up). Otherwise Basic.
 */
internal fun httpProxyAuthenticator(user: String, pass: String) = Authenticator { _, response ->
    val previous = response.request.header("Proxy-Authorization")
    val ntlm = lh.auth.Ntlm.challengeToken(response.headers("Proxy-Authenticate"))
    if (ntlm != null) {
        val sentType = previous?.takeIf { it.startsWith("NTLM ", true) }?.substring(5)?.trim()
            ?.let { runCatching { java.util.Base64.getDecoder().decode(it) }.getOrNull() }?.getOrNull(8)?.toInt()
        val header = when {
            ntlm.isEmpty() -> if (sentType == null) "NTLM " + lh.auth.Ntlm.type1() else null // a bare challenge after our messages: rejected
            sentType == 1 -> lh.auth.Ntlm.parseType2(ntlm)?.let { "NTLM " + lh.auth.Ntlm.type3(it, user, pass) }
            else -> null
        }
        header?.let { response.request.newBuilder().header("Proxy-Authorization", it).build() }
    } else if (previous != null) null
    else response.request.newBuilder().header("Proxy-Authorization", Credentials.basic(user, pass)).build()
}

/**
 * SOCKS5 username/password auth goes through the JVM-wide java.net.Authenticator. We install one delegating
 * authenticator (chained to any previous default) and register credentials per proxy host:port.
 */
internal object SocksAuth {
    private val creds = ConcurrentHashMap<String, PasswordAuthentication>()
    @Volatile private var installed = false

    fun register(host: String, port: Int, user: String, pass: String) {
        creds["${host.lowercase()}:$port"] = PasswordAuthentication(user, pass.toCharArray())
        install()
    }

    @Synchronized
    private fun install() {
        if (installed) return
        val previous = JavaAuthenticator.getDefault()
        JavaAuthenticator.setDefault(object : JavaAuthenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? {
                if (requestingProtocol?.startsWith("SOCKS", ignoreCase = true) == true) {
                    creds["${requestingHost?.lowercase()}:$requestingPort"]?.let { return it }
                }
                return previous?.requestPasswordAuthenticationInstance(
                    requestingHost, requestingSite, requestingPort, requestingProtocol,
                    requestingPrompt, requestingScheme, requestingURL, requestorType,
                )
            }
        })
        installed = true
    }
}

/**
 * Adapts a [lh.net.ProxyResolver] to OkHttp: route selection per request, the next route on connect failure, and proxy
 * credentials that are only ever offered to the proxy they were configured for.
 */
fun applyResolver(b: OkHttpClient.Builder, resolver: lh.net.ProxyResolver) {
    val selector = lh.net.JavaProxySelector(resolver) { h, p, u, pw -> SocksAuth.register(h, p, u, pw) }
    b.proxySelector(selector)
    // Resolve up front so a PAC/proxy failure is a clean, readable error (an exception from ProxySelector.select makes OkHttp retry).
    b.addInterceptor { chain ->
        val u = chain.request().url
        try { resolver.resolve(lh.net.ProxyTarget(u.scheme, u.host, u.port)) } catch (e: lh.net.ProxyResolutionException) {
            throw IOException("Proxy error: ${e.message}", e)
        }
        chain.proceed(chain.request())
    }
    b.proxyAuthenticator { route, response ->
        val addr = route?.proxy?.address() as? InetSocketAddress ?: return@proxyAuthenticator null
        val c = selector.credentialsFor(addr.hostString, addr.port)
        if (c == null) null else httpProxyAuthenticator(c.first, c.second).authenticate(route, response)
    }
}

/** Routes this client through the process-wide proxy settings ([lh.net.ProxyContext]); call it on every OkHttp client we build. */
fun OkHttpClient.Builder.viaProxyContext(): OkHttpClient.Builder = apply { applyResolver(this, lh.net.ProxyContext.resolver) }
