package lh.net

enum class ProxyMode { NONE, SYSTEM, MANUAL, PAC }

/** Protocol spoken to the proxy server. */
enum class ProxyKind { HTTP, SOCKS5, SOCKS4 }

/** A proxy server plus optional credentials. [toString] never shows the password. */
data class ProxyEndpoint(
    val kind: ProxyKind,
    val host: String,
    val port: Int,
    val user: String? = null,
    val password: String? = null,
    /** SOCKS only: let the proxy resolve the target name (socks5h / socks4a). HTTP proxies always do. */
    val remoteDns: Boolean = true,
) {
    override fun toString(): String = "${kind.name.lowercase()}://${if (user != null) "$user:***@" else ""}${hostForUrl(host)}:$port"
    val display: String get() = "${hostForUrl(host)}:$port"
    private fun hostForUrl(h: String) = if (':' in h && !h.startsWith("[")) "[$h]" else h
}

/** Where one connection attempt goes. */
sealed interface ProxyRoute {
    data object Direct : ProxyRoute
    data class Via(val proxy: ProxyEndpoint) : ProxyRoute

    /** "direct" or "HTTP proxy host:port" / "SOCKS5 proxy host:port"; never contains credentials. */
    val label: String
        get() = when (this) {
            Direct -> "direct"
            is Via -> "${when (proxy.kind) { ProxyKind.HTTP -> "HTTP"; ProxyKind.SOCKS5 -> "SOCKS5"; ProxyKind.SOCKS4 -> "SOCKS4" }} proxy ${proxy.display}"
        }
}

/**
 * User-level proxy configuration (FR-PROXY-01). [password]/[pacPassword] are secrets: callers persist them in the secret
 * store, not in plain settings, and [toString] masks them.
 */
data class ProxySettings(
    val mode: ProxyMode = ProxyMode.SYSTEM,
    val kind: ProxyKind = ProxyKind.HTTP,
    val host: String = "",
    val port: Int = 0,
    val user: String? = null,
    val password: String? = null,
    /** Bypass list, applied before the proxy / PAC in MANUAL and PAC modes. Syntax: see [NoProxyMatcher]. */
    val noProxy: List<String> = emptyList(),
    /** PAC script location: http(s) URL or a local file path. */
    val pacSource: String? = null,
    /** Credentials for the proxies a PAC script returns. */
    val pacUser: String? = null,
    val pacPassword: String? = null,
    /** When the PAC script fails: false = the request fails with a proxy error; true = connect directly. */
    val pacDirectOnFailure: Boolean = false,
    val pacRefreshMinutes: Int = 60,
) {
    override fun toString(): String =
        "ProxySettings(mode=$mode, kind=$kind, host=$host, port=$port, user=$user, password=${if (password != null) "***" else null}, " +
            "noProxy=$noProxy, pacSource=$pacSource, pacUser=$pacUser, pacPassword=${if (pacPassword != null) "***" else null}, " +
            "pacDirectOnFailure=$pacDirectOnFailure, pacRefreshMinutes=$pacRefreshMinutes)"

    companion object {
        val NONE = ProxySettings(mode = ProxyMode.NONE)
        val SYSTEM = ProxySettings(mode = ProxyMode.SYSTEM)
    }
}

/** Connection target a route is needed for. [scheme] is the URL scheme (http, https, ws, wss, tcp, mqtt, grpc, ...). */
data class ProxyTarget(val scheme: String, val host: String, val port: Int) {
    /** URL as given to PAC scripts / OS selectors. */
    fun toUri(): java.net.URI {
        val h = if (':' in host && !host.startsWith("[")) "[$host]" else host
        return java.net.URI("${scheme.lowercase()}://$h${if (port > 0) ":$port" else ""}/")
    }
    companion object {
        fun parse(url: String): ProxyTarget {
            val u = java.net.URI(if ("://" in url) url else "http://$url")
            val scheme = (u.scheme ?: "http").lowercase()
            val host = u.host ?: throw IllegalArgumentException("No host in: $url")
            val port = if (u.port > 0) u.port else defaultPort(scheme)
            return ProxyTarget(scheme, host.trim('[', ']'), port)
        }
        fun defaultPort(scheme: String) = when (scheme.lowercase()) {
            "http", "ws" -> 80; "https", "wss" -> 443; "mqtt", "tcp" -> 1883; "mqtts", "ssl" -> 8883; "grpc" -> 80; "grpcs" -> 443
            else -> -1
        }
    }
}

/** Why a route list was chosen; shown by the Test tool and the request view. */
data class RouteDecision(val routes: List<ProxyRoute>, val reason: String) {
    val first: ProxyRoute get() = routes.firstOrNull() ?: ProxyRoute.Direct
}

/** The proxy could not be determined (bad PAC script ...). The request must fail unless the user opted into direct fallback. */
class ProxyResolutionException(message: String, cause: Throwable? = null) : Exception(message, cause)
