package lh.mock

import java.io.ByteArrayOutputStream

/** URL path pattern: `/users/{id}`, `{rest*}`, `*` (one segment), `**` (anything). Trailing slashes are ignored. */
class PathPattern private constructor(val source: String, private val regex: Regex, val names: List<String>) {
    /** Returns percent-decoded path parameters, or null when [path] does not match. */
    fun match(path: String): Map<String, String>? {
        val m = regex.matchEntire(normalize(path)) ?: return null
        if (names.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        names.forEachIndexed { i, n -> out[n] = percentDecode(m.groupValues[i + 1]) }
        return out
    }

    companion object {
        fun normalize(path: String): String {
            var p = path.ifEmpty { "/" }
            if (!p.startsWith("/")) p = "/$p"
            while (p.length > 1 && p.endsWith("/")) p = p.dropLast(1)
            return p
        }

        fun compile(pattern: String): PathPattern {
            var p = normalize(pattern.trim())
            val tail = p == "/**" || p.endsWith("/**")
            if (tail) p = if (p == "/**") "" else p.dropLast(3)
            val sb = StringBuilder("^")
            val names = ArrayList<String>()
            var i = 0
            while (i < p.length) {
                val c = p[i]
                when {
                    c == '{' -> {
                        val end = p.indexOf('}', i)
                        require(end > i + 1) { "unclosed or empty '{' at position $i" }
                        val raw = p.substring(i + 1, end)
                        val rest = raw.endsWith("*")
                        val name = raw.removeSuffix("*")
                        require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_-]*"))) { "bad parameter name '$name'" }
                        require(name !in names) { "duplicate parameter '$name'" }
                        names += name
                        sb.append(if (rest) "(.*)" else "([^/]+)")
                        i = end + 1
                    }
                    c == '*' && i + 1 < p.length && p[i + 1] == '*' -> { sb.append(".*"); i += 2 }
                    c == '*' -> { sb.append("[^/]+"); i++ }
                    else -> { if (c in "\\.[](){}+-?^$|") sb.append('\\'); sb.append(c); i++ }
                }
            }
            if (tail) sb.append("(?:/.*)?")
            sb.append('$')
            return PathPattern(pattern, Regex(sb.toString()), names)
        }

        fun percentDecode(s: String): String {
            if ('%' !in s) return s
            val out = ByteArrayOutputStream(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '%' && i + 2 < s.length) {
                    val h = s.substring(i + 1, i + 3).toIntOrNull(16)
                    if (h != null) { out.write(h); i += 3; continue }
                }
                if (Character.isHighSurrogate(c) && i + 1 < s.length) {
                    out.write(s.substring(i, i + 2).toByteArray(Charsets.UTF_8)); i += 2; continue
                }
                out.write(c.toString().toByteArray(Charsets.UTF_8))
                i++
            }
            return out.toString(Charsets.UTF_8)
        }
    }
}
