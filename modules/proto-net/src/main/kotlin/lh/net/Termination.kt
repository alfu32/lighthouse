package lh.net

import lh.model.NetSpec
import lh.model.NetTermination

/** Decides when the receive phase of an exchange is over (FR-NET-03). Evaluated on the raw received stream and frame count. */
sealed interface TerminationRule {
    val label: String

    /** Silence of [idleMs] after the last received byte. Also ends at the timeout (with or without data). */
    data class Idle(val idleMs: Long) : TerminationRule { override val label get() = "idle" }

    /** Peer closes the connection. */
    data object Close : TerminationRule { override val label get() = "close" }

    /** At least [n] bytes received. */
    data class Bytes(val n: Long) : TerminationRule { override val label get() = "bytes:$n" }

    data class Delimiter(val delimiter: ByteArray) : TerminationRule { override val label get() = "delimiter" }

    /** The received stream (bytes mapped 1:1 to ISO-8859-1 chars) contains a match. */
    data class Regex(val pattern: kotlin.text.Regex) : TerminationRule { override val label get() = "regex" }

    /** [n] frames produced by the framer. `length-prefix` is Frames(1) over a length framer. */
    data class Frames(val n: Int, val viaLengthPrefix: Boolean = false) : TerminationRule {
        override val label get() = if (viaLengthPrefix) "length-prefix" else "frames:$n"
    }
}

object Terminations {
    fun from(spec: NetSpec): TerminationRule = spec.termination?.let { from(it, spec.idleMs) } ?: parse(spec.readUntil, spec.idleMs, spec)

    fun from(t: NetTermination, idleMs: Long): TerminationRule = when (t.type.lowercase()) {
        "idle" -> TerminationRule.Idle(idleMs)
        "close" -> TerminationRule.Close
        "bytes" -> TerminationRule.Bytes((t.count?.toLong() ?: t.value?.toLongOrNull()) ?: throw IllegalArgumentException("bytes termination needs 'count'"))
        "delimiter" -> TerminationRule.Delimiter(
            (t.value ?: throw IllegalArgumentException("delimiter termination needs 'value'")).let {
                if (t.encoding.equals("text", true)) Escapes.decode(it) else ByteCodec.decode(it, t.encoding)
            },
        )
        "regex" -> TerminationRule.Regex(Regex(t.value ?: throw IllegalArgumentException("regex termination needs 'value'")))
        "frames" -> TerminationRule.Frames(t.count ?: t.value?.toIntOrNull() ?: throw IllegalArgumentException("frames termination needs 'count'"))
        "length-prefix" -> TerminationRule.Frames(1, viaLengthPrefix = true)
        else -> throw IllegalArgumentException("unknown termination '${t.type}' (idle, close, bytes, delimiter, regex, frames, length-prefix)")
    }

    fun parse(s: String, idleMs: Long, spec: NetSpec? = null): TerminationRule {
        // the argument is not trimmed: trailing spaces are significant in delimiters and patterns
        val t = s
        val kind = t.substringBefore(':').trim().lowercase()
        val arg = if (':' in t) t.substringAfter(':') else ""
        val rule = when (kind) {
            "", "idle" -> TerminationRule.Idle(idleMs)
            "close" -> TerminationRule.Close
            "bytes" -> TerminationRule.Bytes(arg.trim().toLongOrNull() ?: throw IllegalArgumentException("bytes:<n> needs an integer, got '$arg'"))
            "delimiter" -> TerminationRule.Delimiter(Escapes.decode(arg))
            "regex" -> TerminationRule.Regex(Regex(arg))
            "frames" -> TerminationRule.Frames(arg.trim().toIntOrNull() ?: throw IllegalArgumentException("frames:<n> needs an integer, got '$arg'"))
            "length-prefix" -> TerminationRule.Frames(1, viaLengthPrefix = true)
            else -> throw IllegalArgumentException("unknown readUntil '$s'")
        }
        return rule
    }
}

/** Incremental evaluation state for one receive phase. */
internal class TerminationState(private val rule: TerminationRule) {
    private var total = 0L
    private var frames = 0
    private var acc = ByteArray(1024)
    private var accLen = 0

    val received: Int get() = accLen
    fun receivedBytes(): ByteArray = acc.copyOf(accLen)

    fun onChunk(d: ByteArray, len: Int, maxBytes: Int) {
        if (accLen + len > maxBytes) throw NetException("received more than $maxBytes bytes; raise the limit or terminate earlier")
        if (accLen + len > acc.size) acc = acc.copyOf(maxOf(acc.size * 2, accLen + len))
        System.arraycopy(d, 0, acc, accLen, len)
        val before = accLen
        accLen += len
        total += len
        lastChunkStart = before
    }

    private var lastChunkStart = 0
    fun onFrame() { frames++ }

    /** True once the rule's positive condition is met (idle/close are time/EOF driven and handled by the loop). */
    fun satisfied(): Boolean = when (rule) {
        is TerminationRule.Idle, TerminationRule.Close -> false
        is TerminationRule.Bytes -> total >= rule.n
        is TerminationRule.Delimiter -> containsFrom(rule.delimiter, maxOf(0, lastChunkStart - rule.delimiter.size + 1))
        is TerminationRule.Regex -> rule.pattern.containsMatchIn(String(acc, 0, accLen, Charsets.ISO_8859_1))
        is TerminationRule.Frames -> frames >= rule.n
    }

    private fun containsFrom(pat: ByteArray, from: Int): Boolean {
        if (pat.isEmpty()) return true
        var i = from
        outer@ while (i <= accLen - pat.size) {
            for (j in pat.indices) if (acc[i + j] != pat[j]) { i++; continue@outer }
            return true
        }
        return false
    }
}
