package lh.net

import java.net.InetAddress

/**
 * No-proxy list matcher (FR-PROXY-02). Pure: never resolves names.
 *
 * Rule syntax (case-insensitive, an optional `:port` suffix restricts the rule to that port; IPv6 literals in brackets):
 *  - `*`                      every host
 *  - `<local>`                hosts without a dot (plain host names, not IP literals)
 *  - `localhost`              localhost, `*.localhost`, 127.0.0.0/8 and ::1
 *  - `example.com`            that host and every subdomain
 *  - `.example.com`           the domain and every subdomain
 *  - `*.example.com`          subdomains only
 *  - `10.0.0.0/8`, `fd00::/8` CIDR; only matches IP-literal hosts (no DNS lookups are made)
 *  - `10.1.2.3`, `[::1]`      one IP literal
 */
class NoProxyMatcher(rules: List<String>) {
    private val parsed: List<Rule> = rules.flatMap { it.split(',', ';', ' ', '\n') }.mapNotNull { parseRule(it) }

    fun matches(host: String, port: Int = -1): Boolean {
        val h = normalizeHost(host)
        if (h.isEmpty()) return false
        val ip = ipLiteral(h)
        return parsed.any { it.matches(h, ip, port) }
    }

    private sealed interface Body
    private data object All : Body
    private data object Local : Body
    private data object Loopback : Body
    private data class Exact(val h: String) : Body
    private data class Suffix(val dot: String, val includeBare: Boolean, val bare: String) : Body
    private data class Cidr(val net: ByteArray, val bits: Int) : Body
    private data class Ip(val addr: ByteArray) : Body

    private class Rule(val body: Body, val port: Int) {
        fun matches(h: String, ip: ByteArray?, p: Int): Boolean {
            if (port != -1 && port != p) return false
            return when (body) {
                All -> true
                Local -> ip == null && !h.contains('.')
                Loopback -> h == "localhost" || h.endsWith(".localhost") ||
                    (ip != null && ((ip.size == 4 && ip[0].toInt() == 127) || (ip.size == 16 && ip.copyOf(15).all { it.toInt() == 0 } && ip[15].toInt() == 1)))
                is Exact -> h == body.h
                is Suffix -> h.endsWith(body.dot) || (body.includeBare && h == body.bare)
                is Cidr -> ip != null && ip.size == body.net.size && prefixMatches(body.net, ip, body.bits)
                is Ip -> ip != null && ip.contentEquals(body.addr)
            }
        }
    }

    private fun parseRule(raw: String): Rule? {
        var r = raw.trim().lowercase()
        if (r.isEmpty()) return null
        if (r == "*") return Rule(All, -1)
        if (r == "<local>") return Rule(Local, -1)
        var port = -1
        if (r.startsWith("[")) {
            val close = r.indexOf(']')
            if (close < 0) return null
            val rest = r.substring(close + 1)
            if (rest.startsWith(":")) port = rest.substring(1).toIntOrNull() ?: return null
            else if (rest.isNotEmpty() && !rest.startsWith("/")) return null
            r = r.substring(1, close) + (if (rest.startsWith("/")) rest else "")
        } else if (r.count { it == ':' } == 1) {
            port = r.substringAfter(':').toIntOrNull() ?: return null
            r = r.substringBefore(':')
        }
        if (r.isEmpty()) return null
        if (r == "localhost") return Rule(Loopback, port)
        if ('/' in r) {
            val net = ipLiteral(r.substringBefore('/')) ?: return null
            val bits = r.substringAfter('/').toIntOrNull() ?: return null
            if (bits < 0 || bits > net.size * 8) return null
            return Rule(Cidr(net, bits), port)
        }
        ipLiteral(r)?.let { return Rule(Ip(it), port) }
        return when {
            r.startsWith("*.") -> Rule(Suffix(r.substring(1), false, r.substring(2)), port)
            r.startsWith(".") -> Rule(Suffix(r, true, r.substring(1)), port)
            else -> Rule(Suffix(".$r", true, r), port)
        }
    }

    companion object {
        internal fun normalizeHost(host: String): String =
            host.trim().trim('[', ']').lowercase().trimEnd('.')

        internal fun prefixMatches(a: ByteArray, b: ByteArray, bits: Int): Boolean {
            for (i in 0 until bits) {
                val mask = 0x80 shr (i % 8)
                if ((a[i / 8].toInt() and mask) != (b[i / 8].toInt() and mask)) return false
            }
            return true
        }

        /** Parses an IPv4/IPv6 literal without any DNS lookup; null when [s] is not a literal. */
        internal fun ipLiteral(s: String): ByteArray? {
            if (s.isEmpty()) return null
            val v6 = ':' in s
            if (!v6) {
                val parts = s.split('.')
                if (parts.size != 4) return null
                val out = ByteArray(4)
                for ((i, p) in parts.withIndex()) {
                    if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
                    val n = p.toInt()
                    if (n > 255) return null
                    out[i] = n.toByte()
                }
                return out
            }
            if (!s.all { it in '0'..'9' || it in 'a'..'f' || it == ':' || it == '.' }) return null
            return try { InetAddress.getByName("[${s}]").address.takeIf { it.size == 16 || it.size == 4 } } catch (_: Exception) { null }
        }
    }
}
