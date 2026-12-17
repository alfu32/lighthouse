package lh.netcfg

/** Recognises failures that came from the proxy (not the origin) in an engine's error text, and words them for people. */
object ProxyFailure {
    enum class Kind { AUTH_REQUIRED, REFUSED, UNREACHABLE, DECISION }
    data class Classified(val kind: Kind, val text: String)

    fun classify(message: String?): Classified? {
        val m = message ?: return null
        val l = m.lowercase()
        return when {
            l.contains("proxy error:") -> Classified(Kind.DECISION, m.substringAfter("Proxy error:").trim().let { "Proxy error: $it" })
            l.contains("proxy authentication required") || l.contains("failed to authenticate with proxy") || l.contains("(407)") ->
                Classified(Kind.AUTH_REQUIRED, "The proxy requires authentication (407) and refused the configured credentials, or none are set.")
            l.contains("unexpected response code for connect") || (l.contains("the proxy") && l.contains("refused")) || l.contains("proxy refused") ->
                Classified(Kind.REFUSED, "The proxy refused the connection: ${m.lines().first().take(200)}")
            l.contains("cannot reach the proxy") || l.contains("did not answer in time") ->
                Classified(Kind.UNREACHABLE, m.lines().first().take(200))
            else -> null
        }
    }
}
