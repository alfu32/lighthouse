package lh.netcfg

import lh.net.*

/** Turns command line flags and environment into [ProxySettings] (FR-PROXY-06). Pure: the environment is passed in. */
object ProxyCli {
    class ConfigException(message: String) : IllegalArgumentException(message)

    /**
     * @param proxy `--proxy URL` (http://, https://, socks5://, socks5h://, socks4://, socks4a://; optional `user:pass@`)
     * @param mode `--proxy-mode none|system|manual|pac`; default: manual when [proxy] is given, pac when [pac] is given, else `LH_PROXY_MODE`, else system
     * @param userEnv `--proxy-user-env NAME`: the variable holds `user:password` (or just `user` with `LH_PROXY_PASSWORD`)
     */
    fun settings(proxy: String?, noProxy: String?, pac: String?, mode: String?, userEnv: String?, env: Map<String, String>): ProxySettings {
        val p = proxy?.takeIf { it.isNotBlank() } ?: env["LH_PROXY"]?.takeIf { it.isNotBlank() }
        val pacSrc = pac?.takeIf { it.isNotBlank() } ?: env["LH_PROXY_PAC"]?.takeIf { it.isNotBlank() }
        val m = (mode?.takeIf { it.isNotBlank() } ?: (if (proxy != null) "manual" else if (pac != null) "pac" else env["LH_PROXY_MODE"]?.takeIf { it.isNotBlank() }
            ?: if (p != null) "manual" else if (pacSrc != null) "pac" else "system")).lowercase()
        val parsedMode = runCatching { ProxyMode.valueOf(m.uppercase()) }.getOrElse { throw ConfigException("--proxy-mode must be none, system, manual or pac (got '$m')") }
        val np = (noProxy ?: env["LH_NO_PROXY"]).orEmpty().split(',', ';').map { it.trim() }.filter { it.isNotEmpty() }
        var user: String? = env["LH_PROXY_USER"]?.takeIf { it.isNotEmpty() }
        var pass: String? = env["LH_PROXY_PASSWORD"]?.takeIf { it.isNotEmpty() }
        userEnv?.let { name ->
            val v = env[name] ?: throw ConfigException("--proxy-user-env: environment variable $name is not set")
            if (':' in v) { user = v.substringBefore(':'); pass = v.substringAfter(':') } else user = v
        }
        return when (parsedMode) {
            ProxyMode.NONE -> ProxySettings(ProxyMode.NONE)
            ProxyMode.SYSTEM -> ProxySettings(ProxyMode.SYSTEM, noProxy = np)
            ProxyMode.MANUAL -> {
                val url = p ?: throw ConfigException("--proxy-mode manual needs --proxy URL (or LH_PROXY)")
                val ep = try { ProxyResolver.parseProxyUrl(url) } catch (e: IllegalArgumentException) { throw ConfigException("--proxy: ${e.message}") }
                ProxySettings(ProxyMode.MANUAL, ep.kind, ep.host, ep.port, ep.user ?: user, ep.password ?: pass, np)
            }
            ProxyMode.PAC -> ProxySettings(ProxyMode.PAC, noProxy = np, pacSource = pacSrc ?: throw ConfigException("--proxy-mode pac needs --proxy-pac URL-or-file (or LH_PROXY_PAC)"), pacUser = user, pacPassword = pass)
        }
    }

    /** The URL with `user:pass@` masked, for logs and doctor output. */
    fun mask(s: String): String = s.replace(Regex("(?<=://)([^/@\\s:]+):[^/@\\s]*@"), "$1:***@")
}
