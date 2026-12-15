package lh.app.proto

import lh.exec.Direction
import lh.model.NetFramer
import lh.model.NetSpec
import lh.model.NetTermination
import lh.net.Framers
import lh.net.Hexdump
import lh.net.Payloads
import lh.net.Terminations

/**
 * The structured `framer` / `termination` blocks of a socket request (no Swing): which fields each type uses, defaults when a
 * type is picked, and validation by the SAME code the engine builds the framer and the termination rule with.
 */
object NetStructured {
    val framerTypes = listOf("none", "delimiter", "line", "fixed", "length", "tlv", "stxetx")
    val terminationTypes = listOf("idle", "close", "bytes", "delimiter", "regex", "frames", "length-prefix")
    val encodings = listOf("text", "hex", "base64")
    val byteOrders = listOf("big", "little")

    /** Field ids a framer of [type] reads (the editor shows only these). */
    fun framerFields(type: String): List<String> = when (type.lowercase()) {
        "delimiter" -> listOf("delimiter", "delimiterEncoding", "keepDelimiter", "maxFrameBytes")
        "line" -> listOf("keepDelimiter", "maxFrameBytes")
        "fixed" -> listOf("length")
        "length", "length-field" -> listOf("lengthOffset", "lengthSize", "byteOrder", "lengthAdjust", "maxFrameBytes")
        "tlv" -> listOf("tagSize", "lengthSize", "byteOrder", "maxFrameBytes")
        "stxetx", "stx-etx" -> listOf("stx", "etx", "lrc", "maxFrameBytes")
        else -> emptyList()
    }

    /** Field ids a termination rule of [type] reads. */
    fun terminationFields(type: String): List<String> = when (type.lowercase()) {
        "bytes", "frames" -> listOf("count")
        "delimiter" -> listOf("value", "encoding")
        "regex" -> listOf("value")
        else -> emptyList()
    }

    /** A framer of [type] with the fields it needs filled with usable defaults (kept values win where they still apply). */
    fun framerOf(type: String, keep: NetFramer? = null): NetFramer {
        val base = keep ?: NetFramer()
        return when (type) {
            "delimiter" -> base.copy(type = type, delimiter = base.delimiter ?: "\\r\\n")
            "fixed" -> base.copy(type = type, length = base.length ?: 16)
            else -> base.copy(type = type)
        }
    }

    fun terminationOf(type: String, keep: NetTermination? = null): NetTermination {
        val base = keep ?: NetTermination()
        return when (type) {
            "bytes" -> base.copy(type = type, count = base.count ?: 1)
            "frames" -> base.copy(type = type, count = base.count ?: 1)
            "delimiter" -> base.copy(type = type, value = base.value ?: "\\n")
            "regex" -> base.copy(type = type, value = base.value ?: ".*")
            else -> base.copy(type = type)
        }
    }

    /** One-line problem with [f], found by building the framer the way the engine does; null when it is usable. */
    fun problem(f: NetFramer): String? = try { Framers.from(f); null } catch (e: Exception) { ProtoRuns.oneLine(e.message ?: e.toString()) }

    fun problem(t: NetTermination, idleMs: Long = 300): String? = try { Terminations.from(t, idleMs); null } catch (e: Exception) { ProtoRuns.oneLine(e.message ?: e.toString()) }
}

/** Pure helpers behind the TCP/UDP editor: byte previews, hexdump/text/transcript views and the shorthand rule pickers. */
object NetViews {
    val transports = listOf("tcp", "tls", "udp")

    /** One-line problem with a port as typed: a number 1-65535, or an expression holding `{{variables}}` (checked when sent). Null when fine. */
    fun portProblem(port: String): String? {
        val p = port.trim()
        return when {
            p.isEmpty() || p == "0" -> "Enter the port (1-65535), or a variable such as {{port}}."
            "{{" in p -> null
            p.toIntOrNull() == null || p.toInt() !in 1..65535 -> "The port must be a number from 1 to 65535 or a {{variable}}."
            else -> null
        }
    }
    val encodings = listOf("text", "hex", "base64", "template")

    /** Framing shorthand kinds (`net.framing`); the ones with [Rule.arg] take `kind:argument`. */
    data class Rule(val kind: String, val arg: String?, val help: String)

    val framings = listOf(
        Rule("none", null, "No framing: every read is delivered as it arrives"),
        Rule("line", null, "One frame per line (\\n)"),
        Rule("delimiter", "delimiter, e.g. \\r\\n", "Frames end with a delimiter (escapes \\r \\n \\t \\xHH)"),
        Rule("fixed", "frame size in bytes", "Fixed-size frames"),
        Rule("length", "offset,size[,be|le[,adjust]] e.g. 0,4", "Length-prefixed frames"),
        Rule("tlv", "tagSize,lengthSize[,be|le] e.g. 1,2", "Tag-length-value records"),
        Rule("stxetx", null, "STX … ETX with an LRC byte"),
        Rule("stxetx-nolrc", null, "STX … ETX without LRC"),
    )

    /** Termination shorthand kinds (`net.readUntil`): when to stop reading. */
    val terminations = listOf(
        Rule("idle", null, "Stop after the idle time without data (default)"),
        Rule("close", null, "Read until the peer closes the connection"),
        Rule("bytes", "number of bytes", "Stop after N bytes"),
        Rule("delimiter", "delimiter, e.g. \\n", "Stop at the first delimiter"),
        Rule("regex", "regular expression", "Stop when the received text matches"),
        Rule("frames", "number of frames", "Stop after N frames"),
        Rule("length-prefix", null, "Stop after one length-prefixed frame"),
    )

    /** Splits `kind:arg` shorthand into its two picker values. */
    fun split(shorthand: String): Pair<String, String> {
        val i = shorthand.indexOf(':')
        return if (i < 0) shorthand.trim() to "" else shorthand.substring(0, i).trim() to shorthand.substring(i + 1)
    }

    fun join(kind: String, arg: String, rules: List<Rule>): String {
        val takesArg = rules.firstOrNull { it.kind == kind }?.arg != null
        return if (takesArg && arg.isNotEmpty()) "$kind:$arg" else kind
    }

    /** The bytes a send would write for [spec] (after `{{variables}}` via [interpolate]); failure carries a one-line reason. */
    fun payloadBytes(spec: NetSpec, interpolate: (String) -> String = { it }): Result<ByteArray> =
        runCatching { Payloads.build(spec.copy(payload = interpolate(spec.payload))) }

    fun payloadSummary(spec: NetSpec, interpolate: (String) -> String = { it }): String = payloadBytes(spec, interpolate).fold(
        { b -> if (b.isEmpty()) "Nothing is sent (empty payload): the request only reads." else "${b.size} byte(s) will be sent:  " + b.take(24).joinToString(" ") { "%02x".format(it) } + if (b.size > 24) " …" else "" },
        { e -> "Invalid payload: " + ProtoRuns.oneLine(e.message ?: e.toString()) },
    )

    fun hexdump(bytes: ByteArray): String = if (bytes.isEmpty()) "(no data)" else Hexdump.format(bytes)

    /** Text view: UTF-8 with control characters other than line breaks and tabs shown as `·`. */
    fun text(bytes: ByteArray): String = String(bytes, Charsets.UTF_8).map { if (it < ' ' && it != '\n' && it != '\r' && it != '\t' || it == '�') '·' else it }.joinToString("")

    /** Transcript with directions: one block per chunk, `>>` sent, `<<` received, each with its hexdump. */
    fun transcript(rows: List<FrameRow>): String = if (rows.isEmpty()) "(nothing was exchanged)" else rows.joinToString("\n") { r ->
        "${if (r.direction == Direction.OUT) ">> sent    " else "<< received"}  +${r.atMs} ms  ${r.size} byte(s)\n" + Hexdump.format(r.bytes).trimEnd().prependIndent("   ")
    }

    fun received(rows: List<FrameRow>): ByteArray = java.io.ByteArrayOutputStream().also { o -> rows.filter { it.direction == Direction.IN }.forEach { o.write(it.bytes) } }.toByteArray()

    val assertionTypes = listOf("equals", "contains", "regex", "length", "frame-count", "no-data-within")

    /** Help shown in the payload editor's popover. */
    const val TEMPLATE_HELP = """<html><body style='width:430px'>
<b>Payload encodings</b><br>
<code>text</code> sends the characters as UTF-8 (in YAML, write <code>"\n"</code> for a line break).<br>
<code>hex</code> accepts <code>0a 0b</code>, <code>0a:0b</code>, <code>0x0a</code>; <code>base64</code> is decoded.<br>
<code>template</code> is literal text with computed segments:<br><br>
<b>Template helpers</b> &nbsp;<code>@{expression}</code><br>
Escapes in literal text: <code>\r \n \t \0 \\ \xHH</code>; <code>@@</code> is a literal @.<br>
Regions: <code>@[name]…@[/name]</code>, referenced as <code>${'$'}name</code>; <code>${'$'}prev</code> = everything before, <code>${'$'}next</code> = everything after.<br><br>
<table cellpadding='1'>
<tr><td><code>len(bytes)</code></td><td>length as a number</td></tr>
<tr><td><code>u8 u16 u24 u32 u64</code> (+<code>be</code>/<code>le</code>)</td><td>number → bytes, e.g. <code>@{u16be(len(${'$'}next))}</code></td></tr>
<tr><td><code>varint(n)</code>, <code>str(n)</code></td><td>varint bytes, decimal ASCII</td></tr>
<tr><td><code>crc16 crc16ccitt crc16xmodem crc32 adler32 xor lrc</code></td><td>checksum of bytes → number</td></tr>
<tr><td><code>md5 sha1 sha256 sha512</code>, <code>hmac(alg, key, data)</code></td><td>digest bytes</td></tr>
<tr><td><code>hex(b) base64(b)</code></td><td>ASCII of the encoding</td></tr>
<tr><td><code>unhex("0a0b")</code>, <code>h("0a 0b")</code>, <code>unbase64(t)</code></td><td>decode to bytes</td></tr>
<tr><td><code>concat(a, b, …)</code>, <code>repeat(b, n)</code></td><td>combine</td></tr>
</table><br>
Example: <code>@{u16be(len(${'$'}next))}PING @{u32be(crc32("PING"))}</code><br>
<code>{{variables}}</code> are replaced before the template is evaluated.
</body></html>"""
}
