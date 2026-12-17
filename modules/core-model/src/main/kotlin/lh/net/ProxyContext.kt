package lh.net

/**
 * The process-wide proxy decision every engine consults (desktop: Preferences > Proxy; CLI: flags and environment).
 * [resolver] is a stable object whose behaviour changes when [install] is called, so engines built earlier follow the new settings.
 *
 * Until something calls [install], behaviour is the JVM default (OS/JVM selector only, environment variables NOT read), which
 * keeps library users and tests independent of the machine's environment.
 */
object ProxyContext {
    @Volatile private var current: ProxyResolver = ProxyResolver(ProxySettings.SYSTEM, env = { null })

    val resolver: ProxyResolver = object : ProxyResolver(ProxySettings.SYSTEM, env = { null }) {
        override fun resolve(target: ProxyTarget): RouteDecision = current.resolve(target)
    }

    /** `java.net.ProxySelector` + authenticator over [resolver], for `HttpClient.newBuilder().proxy(..).authenticator(..)`. */
    val javaSelector: JavaProxySelector by lazy { JavaProxySelector(resolver) }

    /** Applies the proxy settings to a `java.net.http.HttpClient` builder. */
    fun configure(b: java.net.http.HttpClient.Builder): java.net.http.HttpClient.Builder {
        b.proxy(javaSelector)
        // A client-wide Authenticator also makes the JDK insist on a WWW-Authenticate header for origin 401s, so only install it when a proxy login exists.
        if (settings.user != null || settings.pacUser != null || settings.mode == ProxyMode.PAC) b.authenticator(javaSelector.authenticator)
        return b
    }

    /**
     * `java.net.http.HttpClient` can only use HTTP proxies. Call before a request on such a client: a SOCKS (or unresolvable) decision
     * then fails with a clear proxy error instead of a bare ConnectException (or, worse, a direct connection).
     */
    fun requireHttpProxySupport(url: String) {
        val d = try { resolver.resolve(ProxyTarget.parse(url)) } catch (e: ProxyResolutionException) { throw ProxyException(ProxyException.Kind.RESOLUTION, "Proxy error: ${e.message}", e) }
        val first = d.first
        if (first is ProxyRoute.Via && first.proxy.kind != ProxyKind.HTTP) throw ProxyException(ProxyException.Kind.PROTOCOL, "Proxy error: this call (OAuth/OIDC, remote schema loading) can only use HTTP proxies; ${first.label} is not supported")
    }

    val settings: ProxySettings get() = current.settings

    fun install(r: ProxyResolver) { JavaProxySelector.allowBasicTunnelAuth(); current = r }

    /** Also routes the JVM defaults (JGit, HttpURLConnection, gRPC, later-built OkHttp clients) through [resolver]. Call once at startup. */
    fun installJvmDefaults() { enableSystemProxies(); JavaProxySelector.allowBasicTunnelAuth(); JvmProxy.install(resolver) }

    /**
     * Makes the JDK's default ProxySelector read the operating-system proxy configuration. Must run before the first network use
     * in the process (the selector reads the property once). Honours a value already set explicitly.
     */
    fun enableSystemProxies() {
        if (System.getProperty("java.net.useSystemProxies") == null) System.setProperty("java.net.useSystemProxies", "true")
    }

    /** Short description for logs and `lh doctor`: mode and server, never credentials. */
    fun describe(s: ProxySettings = settings): String = when (s.mode) {
        ProxyMode.NONE -> "none (direct connections)"
        ProxyMode.SYSTEM -> "system (OS settings, then HTTPS_PROXY/HTTP_PROXY/ALL_PROXY/NO_PROXY)"
        ProxyMode.MANUAL -> "manual ${s.kind.name.lowercase()} ${s.host}:${s.port}${if (s.user != null) " (user ${s.user})" else ""}${if (s.noProxy.isNotEmpty()) ", no-proxy: ${s.noProxy.joinToString(",")}" else ""}"
        ProxyMode.PAC -> "pac ${s.pacSource}${if (s.pacDirectOnFailure) " (direct when the script fails)" else ""}"
    }
}
