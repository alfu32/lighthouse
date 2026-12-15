package lh.net

import lh.model.NetSpec

/**
 * Payload templates (FR-NET-05): literal text with `@{expr}` computed segments and `@[name]...@[/name]` regions.
 * `{{var}}` placeholders are interpolated earlier by the runner; this layer is pure and deterministic.
 *
 * Literal text understands the escapes `\r \n \t \0 \\ \xHH`; write `@@` for a literal `@`.
 *
 * Expressions:
 *  - literals: `"text"` / `'text'` (escapes as above) -> bytes; `123`, `-4`, `0xFF` -> number
 *  - references: `$prev` (all segments before this one), `$next` (all after), `$name` (the region `@[name]...@[/name]`)
 *  - calls (nesting allowed):
 *      len(bytes)->num, u8|u16|u24|u32|u64 [be|le] (num)->bytes (default big endian, e.g. `u16le(len($next))`), varint(num)
 *      crc16(bytes) [= CRC-16/MODBUS], crc16ccitt, crc16xmodem, crc32, adler32, xor, lrc (bytes)->num
 *      md5|sha1|sha224|sha256|sha384|sha512(bytes)->bytes, hmac(alg, key, data)->bytes
 *      hex(bytes), base64(bytes) -> ASCII bytes of the encoding; unhex(text), unbase64(text) -> bytes; h("0a 0b") = unhex
 *      concat(a, b, ...), repeat(bytes, n), str(num) -> decimal ASCII
 *
 * Segments are evaluated lazily, so `$next`/`$prev`/regions may depend on one another as long as there is no cycle
 * (e.g. a length that covers a checksum that covers a header that does not contain the length).
 */
object PayloadTemplate {
    fun render(template: String): ByteArray = Renderer(parse(template)).render()

    // ---- parsing ----
    internal sealed interface Node
    internal class Lit(val bytes: ByteArray) : Node
    internal class Expr(val ast: Ast, val source: String) : Node
    internal class Open(val name: String) : Node
    internal class Close(val name: String) : Node

    internal sealed interface Ast
    internal class Str(val bytes: ByteArray) : Ast
    internal class Num(val v: Long) : Ast
    internal class Ref(val name: String) : Ast
    internal class Call(val name: String, val args: List<Ast>) : Ast

    internal fun parse(t: String): List<Node> {
        val nodes = ArrayList<Node>()
        val lit = StringBuilder()
        fun flush() { if (lit.isNotEmpty()) { nodes += Lit(Escapes.decode(lit.toString())); lit.setLength(0) } }
        var i = 0
        while (i < t.length) {
            val c = t[i]
            if (c != '@') { lit.append(c); i++; continue }
            when {
                t.startsWith("@@", i) -> { lit.append("@"); i += 2 } // after Escapes.decode '@' is unchanged
                t.startsWith("@{", i) -> {
                    flush()
                    val end = findExprEnd(t, i + 2)
                    val src = t.substring(i + 2, end)
                    nodes += Expr(ExprParser(src).parseTop(), src.trim())
                    i = end + 1
                }
                t.startsWith("@[/", i) -> {
                    flush()
                    val end = t.indexOf(']', i)
                    require(end > 0) { "unterminated region close at offset $i" }
                    nodes += Close(t.substring(i + 3, end).trim()); i = end + 1
                }
                t.startsWith("@[", i) -> {
                    flush()
                    val end = t.indexOf(']', i)
                    require(end > 0) { "unterminated region open at offset $i" }
                    nodes += Open(t.substring(i + 2, end).trim()); i = end + 1
                }
                else -> { lit.append(c); i++ }
            }
        }
        flush()
        return nodes
    }

    /** Index of the `}` closing an expression, skipping over quoted strings. */
    private fun findExprEnd(t: String, from: Int): Int {
        var i = from
        var quote = '\u0000'
        while (i < t.length) {
            val c = t[i]
            when {
                quote != '\u0000' -> if (c == '\\') i++ else if (c == quote) quote = '\u0000'
                c == '"' || c == '\'' -> quote = c
                c == '}' -> return i
            }
            i++
        }
        throw IllegalArgumentException("unterminated @{ expression starting at offset ${from - 2}")
    }

    internal class ExprParser(private val s: String) {
        private var p = 0
        fun parseTop(): Ast { val e = parseExpr(); skipWs(); require(p == s.length) { "unexpected '${s[p]}' in expression '$s'" }; return e }
        private fun skipWs() { while (p < s.length && s[p].isWhitespace()) p++ }
        private fun parseExpr(): Ast {
            skipWs()
            require(p < s.length) { "empty expression in '$s'" }
            val c = s[p]
            return when {
                c == '"' || c == '\'' -> parseString(c)
                c == '$' -> { p++; Ref(ident()) }
                c == '-' || c.isDigit() -> parseNumber()
                c.isLetter() -> {
                    val name = ident()
                    skipWs()
                    require(p < s.length && s[p] == '(') { "expected '(' after '$name' in '$s'" }
                    p++
                    val args = ArrayList<Ast>()
                    skipWs()
                    if (p < s.length && s[p] == ')') p++ else {
                        while (true) {
                            args += parseExpr(); skipWs()
                            require(p < s.length) { "missing ')' in '$s'" }
                            if (s[p] == ',') { p++; continue }
                            require(s[p] == ')') { "expected ',' or ')' at offset $p in '$s'" }
                            p++; break
                        }
                    }
                    Call(name.lowercase(), args)
                }
                else -> throw IllegalArgumentException("unexpected '$c' in expression '$s'")
            }
        }
        private fun ident(): String { val st = p; while (p < s.length && (s[p].isLetterOrDigit() || s[p] == '_' || s[p] == '-')) p++; require(p > st) { "identifier expected at offset $st in '$s'" }; return s.substring(st, p) }
        private fun parseString(q: Char): Ast {
            p++
            val sb = StringBuilder()
            while (p < s.length && s[p] != q) { if (s[p] == '\\' && p + 1 < s.length) { sb.append(s[p]).append(s[p + 1]); p += 2 } else sb.append(s[p++]) }
            require(p < s.length) { "unterminated string in '$s'" }
            p++
            return Str(Escapes.decode(sb.toString()))
        }
        private fun parseNumber(): Ast {
            val st = p
            if (s[p] == '-') p++
            while (p < s.length && (s[p].isLetterOrDigit())) p++
            val txt = s.substring(st, p)
            val neg = txt.startsWith("-")
            val body = txt.removePrefix("-")
            val v = if (body.startsWith("0x") || body.startsWith("0X")) java.lang.Long.parseUnsignedLong(body.substring(2), 16) else body.toLongOrNull() ?: throw IllegalArgumentException("bad number '$txt'")
            return Num(if (neg) -v else v)
        }
    }

    // ---- evaluation ----
    private class Renderer(val nodes: List<Node>) {
        private val memo = arrayOfNulls<ByteArray>(nodes.size)
        private val busy = BooleanArray(nodes.size)
        private val regions = HashMap<String, Pair<Int, Int>>()

        init {
            val open = HashMap<String, Int>()
            nodes.forEachIndexed { i, n ->
                when (n) {
                    is Open -> { require(n.name !in open && n.name !in regions) { "region '${n.name}' defined twice" }; open[n.name] = i }
                    is Close -> { val st = open.remove(n.name) ?: throw IllegalArgumentException("closing unopened region '${n.name}'"); regions[n.name] = st to i }
                    else -> {}
                }
            }
            require(open.isEmpty()) { "unclosed region(s): ${open.keys}" }
        }

        fun render(): ByteArray = concat(0, nodes.size)

        private fun concat(from: Int, to: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            for (i in from until to) out.write(node(i))
            return out.toByteArray()
        }

        private fun node(i: Int): ByteArray {
            memo[i]?.let { return it }
            val n = nodes[i]
            check(!busy[i]) { "template cycle: segment @{${(n as? Expr)?.source}} depends on itself" }
            busy[i] = true
            try {
                val r = when (n) {
                    is Lit -> n.bytes
                    is Open, is Close -> ByteArray(0)
                    is Expr -> when (val v = eval(n.ast, i)) {
                        is ByteArray -> v
                        else -> throw IllegalArgumentException("@{${n.source}} yields a number; wrap it in u8/u16/u32/u64/varint/str")
                    }
                }
                memo[i] = r
                return r
            } finally { busy[i] = false }
        }

        /** Returns ByteArray or Long. */
        private fun eval(a: Ast, at: Int): Any = when (a) {
            is Str -> a.bytes
            is Num -> a.v
            is Ref -> when (a.name.lowercase()) {
                "prev" -> concat(0, at)
                "next" -> concat(at + 1, nodes.size)
                else -> regions[a.name]?.let { (s, e) -> concat(s + 1, e) } ?: throw IllegalArgumentException("unknown reference \$${a.name}")
            }
            is Call -> Functions.call(a.name, a.args.map { eval(it, at) })
        }
    }
}

/** The template function library as a plain Kotlin API; arguments are `ByteArray` or `Long`. */
object Functions {
    private val UINT = Regex("u(8|16|24|32|64)(be|le)?")

    fun call(name: String, args: List<Any>): Any {
        UINT.matchEntire(name)?.let { m ->
            val size = m.groupValues[1].toInt() / 8
            val order = if (m.groupValues[2] == "le") Endian.LITTLE else Endian.BIG
            return Pack.uint(num(name, args, 0), size, order)
        }
        return when (name) {
            "len" -> bytes(name, args, 0).size.toLong()
            "varint" -> Pack.varint(num(name, args, 0))
            "crc16", "crc16modbus", "crc16-modbus" -> Checksums.crc16Modbus(bytes(name, args, 0)).toLong()
            "crc16ccitt" -> Checksums.crc16CcittFalse(bytes(name, args, 0)).toLong()
            "crc16xmodem" -> Checksums.crc16Xmodem(bytes(name, args, 0)).toLong()
            "crc32" -> Checksums.crc32(bytes(name, args, 0))
            "adler32", "adler" -> Checksums.adler32(bytes(name, args, 0))
            "xor" -> Checksums.xor(bytes(name, args, 0)).toLong()
            "lrc" -> Checksums.lrc(bytes(name, args, 0)).toLong()
            "md5", "sha1", "sha224", "sha256", "sha384", "sha512" -> Checksums.digest(name, bytes(name, args, 0))
            "hmac" -> Checksums.hmac(String(bytes(name, args, 0), Charsets.UTF_8), bytes(name, args, 1), bytes(name, args, 2))
            "hex" -> ByteCodec.bytesToHex(bytes(name, args, 0)).toByteArray(Charsets.US_ASCII)
            "base64" -> ByteCodec.bytesToBase64(bytes(name, args, 0)).toByteArray(Charsets.US_ASCII)
            "unhex", "h" -> ByteCodec.hexToBytes(String(bytes(name, args, 0), Charsets.UTF_8))
            "unbase64" -> ByteCodec.base64ToBytes(String(bytes(name, args, 0), Charsets.UTF_8))
            "concat" -> java.io.ByteArrayOutputStream().also { o -> args.indices.forEach { o.write(bytes(name, args, it)) } }.toByteArray()
            "repeat" -> {
                val b = bytes(name, args, 0); val n = num(name, args, 1)
                require(n in 0..1_000_000) { "repeat count out of range" }
                ByteArray((b.size * n).toInt()).also { out -> for (k in 0 until n.toInt()) System.arraycopy(b, 0, out, k * b.size, b.size) }
            }
            "str" -> num(name, args, 0).toString().toByteArray(Charsets.US_ASCII)
            // ---- additions for negotiation sessions (challenge/response, counters, clocks) ----
            "int" -> String(bytes(name, args, 0), Charsets.US_ASCII).trim().let { t -> t.toLongOrNull() ?: throw IllegalArgumentException("int: '$t' is not a decimal number") }
            "uint", "uintbe" -> bytes(name, args, 0).let { b -> require(b.size in 1..8) { "$name: 1 to 8 bytes" }; Pack.readUInt(b, 0, b.size, Endian.BIG) }
            "uintle" -> bytes(name, args, 0).let { b -> require(b.size in 1..8) { "$name: 1 to 8 bytes" }; Pack.readUInt(b, 0, b.size, Endian.LITTLE) }
            "add" -> num(name, args, 0) + num(name, args, 1)
            "sub" -> num(name, args, 0) - num(name, args, 1)
            "mul" -> num(name, args, 0) * num(name, args, 1)
            "slice" -> {
                val b = bytes(name, args, 0); val off = num(name, args, 1).toInt()
                val n = if (args.size > 2) num(name, args, 2).toInt() else b.size - off
                require(off >= 0 && n >= 0 && off + n <= b.size) { "slice($off, $n) outside ${b.size} bytes" }
                b.copyOfRange(off, off + n)
            }
            "xorbytes" -> {
                val x = bytes(name, args, 0); val y = bytes(name, args, 1)
                require(x.size == y.size) { "xorbytes: lengths differ (${x.size} and ${y.size})" }
                ByteArray(x.size) { (x[it].toInt() xor y[it].toInt()).toByte() }
            }
            "pbkdf2" -> {
                // pbkdf2(alg, password, salt, iterations[, bytes]) with HMAC-<alg>; SCRAM's Hi() is pbkdf2 with the digest length
                val alg = String(bytes(name, args, 0), Charsets.US_ASCII).uppercase().replace("-", "")
                val iterations = num(name, args, 3).toInt()
                require(iterations in 1..10_000_000) { "pbkdf2: iterations out of range" }
                val bits = if (args.size > 4) num(name, args, 4).toInt() * 8 else when (alg) { "SHA1" -> 160; "SHA256" -> 256; "SHA384" -> 384; "SHA512" -> 512; else -> throw IllegalArgumentException("pbkdf2: unknown digest '$alg'") }
                val chars = String(bytes(name, args, 1), Charsets.UTF_8).toCharArray()
                javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmac$alg").generateSecret(javax.crypto.spec.PBEKeySpec(chars, bytes(name, args, 2), iterations, bits)).encoded
            }
            "random" -> num(name, args, 0).let { n -> require(n in 0..65536) { "random: 0 to 65536 bytes" }; ByteArray(n.toInt()).also { java.security.SecureRandom().nextBytes(it) } }
            "ip" -> {
                // textual IPv4/IPv6 literal -> 4 or 16 bytes (never a DNS lookup)
                val t = String(bytes(name, args, 0), Charsets.US_ASCII).trim()
                require(t.isNotEmpty() && t.all { it.isDigit() || it == '.' || it == ':' || it in 'a'..'f' || it in 'A'..'F' }) { "ip: '$t' is not an IP literal" }
                java.net.InetAddress.getByName(t).address
            }
            "dnsname" -> {
                // "example.com" -> length-prefixed labels with the root label
                val out = java.io.ByteArrayOutputStream()
                String(bytes(name, args, 0), Charsets.UTF_8).trim().trimEnd('.').split('.').filter { it.isNotEmpty() }.forEach { l ->
                    val lb = java.net.IDN.toASCII(l).toByteArray(Charsets.US_ASCII)
                    require(lb.size in 1..63) { "dnsname: label '$l' must be 1 to 63 bytes" }
                    out.write(lb.size); out.write(lb)
                }
                out.write(0); out.toByteArray()
            }
            "ber" -> {
                // ber(tag, content): one BER/DER TLV with a definite length (short or long form)
                val tag = num(name, args, 0); val content = bytes(name, args, 1)
                require(tag in 0..255) { "ber: single-byte tags only" }
                val out = java.io.ByteArrayOutputStream()
                out.write(tag.toInt())
                if (content.size < 128) out.write(content.size) else {
                    val lenBytes = Pack.uint(content.size.toLong(), 4, Endian.BIG).dropWhile { it == 0.toByte() }
                    out.write(0x80 or lenBytes.size); out.write(lenBytes.toByteArray())
                }
                out.write(content); out.toByteArray()
            }
            "isotime" -> java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString().toByteArray(Charsets.US_ASCII)
            "now" -> System.currentTimeMillis() / 1000
            "nowms" -> System.currentTimeMillis()
            else -> throw IllegalArgumentException("unknown template function '$name'")
        }
    }

    private fun bytes(fn: String, a: List<Any>, i: Int): ByteArray {
        require(i < a.size) { "$fn: missing argument ${i + 1}" }
        return a[i] as? ByteArray ?: throw IllegalArgumentException("$fn: argument ${i + 1} must be bytes, got a number")
    }

    private fun num(fn: String, a: List<Any>, i: Int): Long {
        require(i < a.size) { "$fn: missing argument ${i + 1}" }
        return a[i] as? Long ?: throw IllegalArgumentException("$fn: argument ${i + 1} must be a number, got bytes")
    }
}

object Payloads {
    /** Bytes to send for [spec], per [NetSpec.payloadEncoding] ("text", "hex", "base64", "template"). */
    fun build(spec: NetSpec): ByteArray = when (spec.payloadEncoding.lowercase()) {
        "template" -> PayloadTemplate.render(spec.payload)
        "text" -> spec.payload.toByteArray(Charsets.UTF_8)
        else -> ByteCodec.decode(spec.payload, spec.payloadEncoding)
    }
}
