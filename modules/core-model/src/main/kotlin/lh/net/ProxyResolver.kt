package lh.net

import java.net.ProxySelector
import java.net.URI

/** Environment variable lookup; injected so tests never read the real environment. */
fun interface EnvLookup { fun get(name: String): String? }

/** The OS/JVM proxy selection (`java.net.ProxySelector` with `java.net.useSystemProxies=true`). Injected for tests. */
fun interface OsProxyLookup { fun select(uri: URI): List<java.net.Proxy> }

/** Evaluates a PAC script (FR-PROXY-04). Returns the raw `FindProxyForURL` result string or fails. */
fun interface PacEvaluator { fun findProxyForUrl(url: String, host: String): Result<String> }

/** A PAC script named by the operating system's proxy settings: [url] is for display (no credentials), [origin] says where it was read. */
class SystemPacScript(val url: String, val origin: String, val evaluator: PacEvaluator)

/** The system's PAC script right now, or null when the system names none. Must not throw; may block (detection, download). */
fun interface SystemPacSource { fun current(): SystemPacScript? }

object RealEnv : EnvLookup { override fun get(name: String): String? = System.getenv(name) }

object JvmOsProxy : OsProxyLookup {
    override fun select(uri: URI): List<java.net.Proxy> = (JvmProxy.original ?: ProxySelector.getDefault())?.select(uri).orEmpty()
}

/**
 * Pure proxy decision: target -> ordered routes. No AWT, no network (PAC evaluation and OS lookup are injected).
 *
 * Precedence per mode:
 *  - NONE: direct.
 *  - MANUAL: no-proxy list, else the configured proxy.
 *  - PAC: no-proxy list, else the PAC result (credentials from the settings).
 *  - SYSTEM: 0. the PAC script named by the system settings, if any (a usable answer decides; a script that cannot be loaded or
 *    gives no usable answer is noted in the reason and the steps below apply), 1. OS/JVM selector (non-direct answer wins),
 *    2. environment variables (`NO_PROXY` first, then scheme variable, then `ALL_PROXY`; lower case wins over upper case), 3. direct.
 */
open class ProxyResolver(
    val settings: ProxySettings = ProxySettings.SYSTEM,
    private val env: EnvLookup = RealEnv,
    private val os: OsProxyLookup = JvmOsProxy,
    private val pac: PacEvaluator? = null,
    private val systemPac: SystemPacSource? = null,
) {
    val pacEvaluator: PacEvaluator? get() = pac
    private val noProxy = NoProxyMatcher(settings.noProxy)

    open fun resolve(target: ProxyTarget): RouteDecision = when (settings.mode) {
        ProxyMode.NONE -> RouteDecision(listOf(ProxyRoute.Direct), "proxy disabled")
        ProxyMode.MANUAL -> {
            if (noProxy.matches(target.host, target.port)) RouteDecision(listOf(ProxyRoute.Direct), "no-proxy list matches ${target.host}")
            else if (settings.host.isBlank() || settings.port !in 1..65535) throw ProxyResolutionException("Manual proxy is not configured (host/port)")
            else RouteDecision(
                listOf(ProxyRoute.Via(ProxyEndpoint(settings.kind, settings.host.trim(), settings.port, settings.user, settings.password))),
                "manual proxy",
            )
        }
        ProxyMode.PAC -> resolvePac(target)
        ProxyMode.SYSTEM -> resolveSystem(target)
    }

    private fun resolvePac(t: ProxyTarget): RouteDecision {
        if (noProxy.matches(t.host, t.port)) return RouteDecision(listOf(ProxyRoute.Direct), "no-proxy list matches ${t.host}")
        val evaluator = pac ?: throw ProxyResolutionException("No PAC script is loaded")
        // Browsers hide path and query of https URLs from the script; we do it for every scheme (secrets travel in paths).
        val url = t.toUri().toString()
        val raw = evaluator.findProxyForUrl(url, t.host).getOrElse {
            if (settings.pacDirectOnFailure) return RouteDecision(listOf(ProxyRoute.Direct), "PAC failed (${it.message}); connecting directly as configured")
            throw ProxyResolutionException("PAC script failed: ${it.message}", it)
        }
        val routes = try { parsePacResult(raw, settings.pacUser, settings.pacPassword) } catch (e: IllegalArgumentException) {
            if (settings.pacDirectOnFailure) return RouteDecision(listOf(ProxyRoute.Direct), "PAC result unusable (${e.message}); connecting directly as configured")
            throw ProxyResolutionException("PAC script returned an unusable result: ${e.message}", e)
        }
        return RouteDecision(routes, "PAC result \"${raw.trim()}\"")
    }

    private fun resolveSystem(t: ProxyTarget): RouteDecision {
        if (noProxy.matches(t.host, t.port)) return RouteDecision(listOf(ProxyRoute.Direct), "no-proxy list matches ${t.host}")
        // like browsers and the JDK's default nonProxyHosts: loopback is not sent to a system-configured proxy
        if (LOOPBACK.matches(t.host)) return RouteDecision(listOf(ProxyRoute.Direct), "loopback address (never proxied in system mode)")
        var note = ""
        val script = try { systemPac?.current() } catch (e: Exception) { note = "system PAC script failed (${e.message}); "; null }
        if (script != null) {
            // the same URL form as in PAC mode (see resolvePac)
            val raw = script.evaluator.findProxyForUrl(t.toUri().toString(), t.host)
            val answer = raw.fold({ r ->
                try { parsePacResult(r) to r } catch (e: IllegalArgumentException) { note = "system PAC script ${script.url} returned an unusable result (${e.message}); "; null }
            }, { note = "system PAC script failed (${it.message}); "; null })
            if (answer != null) return RouteDecision(answer.first, "system PAC script ${script.url} (${script.origin}): result \"${answer.second.trim()}\"")
        }
        val d = resolveSystemFallback(t)
        return if (note.isEmpty()) d else d.copy(reason = note + d.reason)
    }

    private fun resolveSystemFallback(t: ProxyTarget): RouteDecision {
        val osAnswer = runCatching { os.select(t.toUri()) }.getOrDefault(emptyList())
        val osRoutes = osAnswer.mapNotNull { p ->
            val a = p.address() as? java.net.InetSocketAddress
            when {
                p.type() == java.net.Proxy.Type.DIRECT || a == null -> null
                p.type() == java.net.Proxy.Type.SOCKS -> ProxyRoute.Via(ProxyEndpoint(ProxyKind.SOCKS5, a.hostString, a.port))
                else -> ProxyRoute.Via(ProxyEndpoint(ProxyKind.HTTP, a.hostString, a.port))
            }
        }
        if (osRoutes.isNotEmpty()) return RouteDecision(osRoutes, "operating-system proxy settings")
        return resolveEnv(t)
    }

    private fun envVar(vararg names: String): Pair<String, String>? =
        names.firstNotNullOfOrNull { n -> env.get(n)?.trim()?.takeIf { it.isNotEmpty() }?.let { n to it } }

    private fun resolveEnv(t: ProxyTarget): RouteDecision {
        val direct = RouteDecision(listOf(ProxyRoute.Direct), "no proxy configured (system)")
        val (varName, value) = when (t.scheme) {
            "https", "wss" -> envVar("https_proxy", "HTTPS_PROXY", "all_proxy", "ALL_PROXY")
            "http", "ws" -> envVar("http_proxy", "HTTP_PROXY", "all_proxy", "ALL_PROXY")
            else -> envVar("all_proxy", "ALL_PROXY")
        } ?: return direct
        val np = envVar("no_proxy", "NO_PROXY")
        if (np != null && NoProxyMatcher(listOf(np.second)).matches(t.host, t.port)) {
            return RouteDecision(listOf(ProxyRoute.Direct), "${np.first} matches ${t.host}")
        }
        val ep = try { parseProxyUrl(value) } catch (e: IllegalArgumentException) {
            throw ProxyResolutionException("Environment variable $varName is not a valid proxy URL: ${e.message}", e)
        }
        return RouteDecision(listOf(ProxyRoute.Via(ep)), "environment variable $varName")
    }

    companion object {
        private val LOOPBACK = NoProxyMatcher(listOf("localhost"))

        /**
         * Parses `[scheme://][user:pass@]host[:port]`. Schemes: http/https (an HTTP proxy), socks5/socks5h, socks4/socks4a, socks (=socks5).
         * `socks5` resolves names locally, `socks5h`/`socks4a` remotely (curl semantics). Messages never echo the password.
         */
        fun parseProxyUrl(raw: String): ProxyEndpoint {
            val t = raw.trim()
            val scheme = if ("://" in t) t.substringBefore("://").lowercase() else "http"
            val rest = if ("://" in t) t.substringAfter("://") else t
            val kind: ProxyKind; val remote: Boolean
            when (scheme) {
                "http", "https" -> { kind = ProxyKind.HTTP; remote = true }
                "socks", "socks5" -> { kind = ProxyKind.SOCKS5; remote = false }
                "socks5h" -> { kind = ProxyKind.SOCKS5; remote = true }
                "socks4" -> { kind = ProxyKind.SOCKS4; remote = false }
                "socks4a" -> { kind = ProxyKind.SOCKS4; remote = true }
                else -> throw IllegalArgumentException("unsupported proxy scheme '$scheme'")
            }
            val authority = rest.substringBefore('/').substringBefore('?')
            val at = authority.lastIndexOf('@')
            var user: String? = null; var pass: String? = null
            if (at >= 0) {
                val ui = authority.substring(0, at)
                user = decode(ui.substringBefore(':')).takeIf { it.isNotEmpty() }
                pass = if (':' in ui) decode(ui.substringAfter(':')) else null
            }
            val hp = authority.substring(at + 1)
            val host: String; val port: Int
            if (hp.startsWith("[")) {
                val c = hp.indexOf(']')
                require(c > 0) { "bad IPv6 literal" }
                host = hp.substring(1, c)
                port = hp.substring(c + 1).removePrefix(":").toIntOrNull() ?: defaultProxyPort(kind)
            } else {
                host = hp.substringBeforeLast(':', hp)
                port = if (':' in hp) hp.substringAfterLast(':').toIntOrNull() ?: throw IllegalArgumentException("bad port") else defaultProxyPort(kind)
            }
            require(host.isNotBlank()) { "no host" }
            require(port in 1..65535) { "bad port" }
            return ProxyEndpoint(kind, host, port, user, pass, remote)
        }

        private fun defaultProxyPort(k: ProxyKind) = if (k == ProxyKind.HTTP) 8080 else 1080
        private fun decode(s: String) = try { java.net.URLDecoder.decode(s.replace("+", "%2B"), Charsets.UTF_8) } catch (_: Exception) { s }

        /**
         * Parses a PAC `FindProxyForURL` result: `;`-separated entries `DIRECT`, `PROXY h:p`, `HTTP h:p`, `HTTPS h:p`
         * (TLS to the proxy itself is not supported and is skipped), `SOCKS h:p` (= SOCKS5), `SOCKS4`, `SOCKS5`.
         * Unknown entries are ignored; if nothing usable remains the result is rejected.
         */
        fun parsePacResult(raw: String, user: String? = null, password: String? = null): List<ProxyRoute> {
            val routes = ArrayList<ProxyRoute>()
            var sawAny = false
            for (entry in raw.split(';')) {
                val e = entry.trim()
                if (e.isEmpty()) continue
                sawAny = true
                val kw = e.substringBefore(' ').uppercase()
                val arg = e.substringAfter(' ', "").trim()
                if (kw == "DIRECT") { routes += ProxyRoute.Direct; continue }
                val kind = when (kw) {
                    "PROXY", "HTTP" -> ProxyKind.HTTP
                    "SOCKS", "SOCKS5" -> ProxyKind.SOCKS5
                    "SOCKS4" -> ProxyKind.SOCKS4
                    else -> null // HTTPS (TLS to proxy) and unknown keywords
                } ?: continue
                val ep = try { parseProxyUrl(arg) } catch (_: IllegalArgumentException) { continue }
                routes += ProxyRoute.Via(ep.copy(kind = kind, user = user, password = password, remoteDns = true))
            }
            require(sawAny) { "empty result" }
            require(routes.isNotEmpty()) { "no usable proxy entry in \"${raw.trim().take(120)}\"" }
            return routes
        }
    }
}
