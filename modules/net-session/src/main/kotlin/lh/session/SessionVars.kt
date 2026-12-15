package lh.session

import lh.net.ByteCodec
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Base64

class SessionException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

/**
 * Session variables and the `${name|filter|...}` substitution (FR-NEG).
 *
 * Values are text. Binary values travel as hex (`as: hex` captures) and are turned back into bytes with the `unhex` filter.
 * Filters, applied left to right on the value's bytes: `hex`, `unhex`, `base64`, `unbase64`, `len` (byte count as decimal),
 * `upper`, `lower`, `trim`, `urlencode`, `json` (JSON string escaping, without the quotes), `raw` (payloads only: insert the
 * text verbatim instead of byte-escaped, e.g. a number inside an `@{...}` expression).
 * `${name:-fallback}` uses the fallback when the variable is unset or empty. An unknown variable expands to nothing.
 */
class SessionVars(initial: Map<String, String> = emptyMap()) {
    private val map = LinkedHashMap<String, String>(initial)

    operator fun get(name: String): String? = synchronized(map) { map[name] }
    operator fun set(name: String, value: String) { synchronized(map) { map[name] = value } }
    fun remove(name: String) { synchronized(map) { map.remove(name) } }
    fun defined(name: String): Boolean = synchronized(map) { map.containsKey(name) }
    fun snapshot(): Map<String, String> = synchronized(map) { LinkedHashMap(map) }

    private class Piece(val bytes: ByteArray, val raw: Boolean)

    private fun resolve(expr: String): Piece {
        val parts = expr.split('|').map { it.trim() }
        var head = parts[0]
        var fallback: String? = null
        val fb = head.indexOf(":-")
        if (fb >= 0) { fallback = head.substring(fb + 2); head = head.substring(0, fb).trim() }
        val value = this[head]?.takeIf { it.isNotEmpty() || fallback == null } ?: fallback ?: ""
        var bytes = value.toByteArray(StandardCharsets.UTF_8)
        var raw = false
        for (f in parts.drop(1)) {
            fun text() = String(bytes, StandardCharsets.UTF_8)
            bytes = when (f.lowercase()) {
                "hex" -> ByteCodec.bytesToHex(bytes).toByteArray()
                "unhex" -> try { ByteCodec.hexToBytes(text()) } catch (e: Exception) { throw SessionException("\${$expr}: value is not hex") }
                "base64" -> Base64.getEncoder().encode(bytes)
                "unbase64" -> try { Base64.getMimeDecoder().decode(text().trim()) } catch (e: Exception) { throw SessionException("\${$expr}: value is not base64") }
                "len" -> bytes.size.toString().toByteArray()
                "upper" -> text().uppercase().toByteArray()
                "lower" -> text().lowercase().toByteArray()
                "trim" -> text().trim().toByteArray()
                "urlencode" -> URLEncoder.encode(text(), StandardCharsets.UTF_8).toByteArray()
                "json" -> jsonEscape(text()).toByteArray()
                "raw" -> { raw = true; bytes }
                else -> throw SessionException("unknown filter '$f' in \${$expr}")
            }
        }
        return Piece(bytes, raw)
    }

    private inline fun replace(text: String, f: (Piece) -> String): String {
        if (!text.contains("\${")) return text
        val sb = StringBuilder(text.length + 16)
        var i = 0
        while (i < text.length) {
            val open = text.indexOf("\${", i)
            if (open < 0) { sb.append(text, i, text.length); break }
            // `$${` is an escaped literal `${`
            if (open > 0 && text[open - 1] == '$') { sb.append(text, i, open - 1).append("\${"); i = open + 2; continue }
            val close = text.indexOf('}', open + 2)
            if (close < 0) { sb.append(text, i, text.length); break }
            sb.append(text, i, open).append(f(resolve(text.substring(open + 2, close))))
            i = close + 1
        }
        return sb.toString()
    }

    /** Plain text contexts (conditions, `set` values, hosts, messages): variables are inserted as text. */
    fun text(s: String): String = replace(s) { String(it.bytes, StandardCharsets.UTF_8) }

    /**
     * Payload contexts where escapes are decoded afterwards (`text` and `template` encodings): every byte of a variable is
     * inserted as `\xHH`, so a value can never be mistaken for an escape, a quote or template syntax (no injection through values).
     */
    fun escaped(s: String): String = replace(s) { p ->
        if (p.raw) String(p.bytes, StandardCharsets.UTF_8)
        else buildString(p.bytes.size * 4) { for (b in p.bytes) append("\\x").append(HEX[(b.toInt() shr 4) and 0xF]).append(HEX[b.toInt() and 0xF]) }
    }

    companion object {
        private const val HEX = "0123456789abcdef"

        fun jsonEscape(s: String): String = buildString(s.length + 8) {
            for (c in s) when (c) {
                '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }
}

/** Integer expressions for offsets, lengths and `incr`: decimal and 0x literals, + - * / %, parentheses, unary minus. */
object IntExpr {
    fun eval(src: String): Long {
        val p = Parser(src)
        val v = p.expr()
        p.ws()
        if (p.i != src.length) throw SessionException("unexpected '${src[p.i]}' in integer expression '$src'")
        return v
    }

    private class Parser(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun expr(): Long {
            var v = term()
            while (true) { ws(); if (i < s.length && (s[i] == '+' || s[i] == '-')) { val op = s[i++]; val r = term(); v = if (op == '+') v + r else v - r } else return v }
        }
        fun term(): Long {
            var v = factor()
            while (true) {
                ws()
                if (i < s.length && (s[i] == '*' || s[i] == '/' || s[i] == '%')) {
                    val op = s[i++]; val r = factor()
                    if (op != '*' && r == 0L) throw SessionException("division by zero in '$s'")
                    v = when (op) { '*' -> v * r; '/' -> v / r; else -> v % r }
                } else return v
            }
        }
        fun factor(): Long {
            ws()
            if (i >= s.length) throw SessionException("incomplete integer expression '$s'")
            if (s[i] == '-') { i++; return -factor() }
            if (s[i] == '(') { i++; val v = expr(); ws(); if (i >= s.length || s[i] != ')') throw SessionException("missing ')' in '$s'"); i++; return v }
            val st = i
            if (s.startsWith("0x", i) || s.startsWith("0X", i)) {
                i += 2; while (i < s.length && Character.digit(s[i], 16) >= 0) i++
                return s.substring(st + 2, i).toLongOrNull(16) ?: throw SessionException("bad hex number in '$s'")
            }
            while (i < s.length && s[i].isDigit()) i++
            if (st == i) throw SessionException("expected a number at '${s.substring(st)}' in integer expression '$s'")
            return s.substring(st, i).toLong()
        }
    }
}

/**
 * Conditions for `branch`, `assert`: `a == b`, `!=`, `<`, `<=`, `>`, `>=` (numeric when both sides are integers, text otherwise),
 * `a contains b`, `a startsWith b`, `a endsWith b`, `a matches regex` (find), `defined name`, `not cond` / `!cond`,
 * `c1 && c2`, `c1 || c2` (|| binds weaker), a bare value (true unless empty, `0` or `false`). Operands may be quoted.
 * Variables are substituted per operand, so a value containing an operator cannot change the condition's shape.
 */
object Condition {
    private val BIN = Regex("^(.*?)\\s+(==|!=|<=|>=|<|>|contains|startsWith|endsWith|matches)\\s+(.*)$", RegexOption.DOT_MATCHES_ALL)

    fun eval(cond: String, vars: SessionVars): Boolean = or(cond.trim(), vars)

    private fun or(c: String, v: SessionVars): Boolean = split(c, "||").any { and(it, v) }
    private fun and(c: String, v: SessionVars): Boolean = split(c, "&&").all { atom(it.trim(), v) }

    private fun split(c: String, op: String): List<String> {
        val out = ArrayList<String>(); var depth = 0; var quote = 0.toChar(); var st = 0; var i = 0
        while (i < c.length) {
            val ch = c[i]
            when {
                quote != 0.toChar() -> if (ch == quote) quote = 0.toChar()
                ch == '"' || ch == '\'' -> quote = ch
                ch == '{' -> depth++
                ch == '}' -> depth--
                depth == 0 && c.startsWith(op, i) -> { out += c.substring(st, i); i += op.length; st = i; continue }
            }
            i++
        }
        out += c.substring(st)
        return out
    }

    private fun operand(s: String, v: SessionVars): String {
        val t = s.trim()
        val unq = if (t.length >= 2 && (t[0] == '"' || t[0] == '\'') && t.last() == t[0]) t.substring(1, t.length - 1) else t
        return v.text(unq)
    }

    private fun atom(c: String, v: SessionVars): Boolean {
        if (c.isEmpty() || c == "else" || c == "true") return true
        if (c == "false") return false
        if (c.startsWith("not ")) return !atom(c.substring(4).trim(), v)
        if (c.startsWith("!") && !c.startsWith("!=")) return !atom(c.substring(1).trim(), v)
        if (c.startsWith("defined ")) return v.defined(c.substring(8).trim())
        val m = BIN.find(c)
        if (m == null) { val x = operand(c, v); return x.isNotEmpty() && x != "0" && !x.equals("false", true) }
        val l = operand(m.groupValues[1], v); val r = operand(m.groupValues[3], v)
        val ln = l.trim().toLongOrNull(); val rn = r.trim().toLongOrNull()
        fun cmp(): Int = if (ln != null && rn != null) ln.compareTo(rn) else l.compareTo(r)
        return when (m.groupValues[2]) {
            "==" -> if (ln != null && rn != null) ln == rn else l == r
            "!=" -> if (ln != null && rn != null) ln != rn else l != r
            "<" -> cmp() < 0; "<=" -> cmp() <= 0; ">" -> cmp() > 0; ">=" -> cmp() >= 0
            "contains" -> l.contains(r)
            "startsWith" -> l.startsWith(r)
            "endsWith" -> l.endsWith(r)
            "matches" -> try { Regex(r).containsMatchIn(l) } catch (e: Exception) { throw SessionException("bad regex in condition '$c': ${e.message}") }
            else -> false
        }
    }
}
