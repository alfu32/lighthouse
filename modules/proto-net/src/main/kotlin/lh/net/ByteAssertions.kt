package lh.net

import lh.model.NetAssertion

data class AssertionResult(val name: String, val passed: Boolean, val message: String? = null)

/** Assertions over received bytes (FR-NET-09). Evaluation is pure given a [NetResult]. */
object ByteAssertions {
    /** Longest quiet window any `no-data-within` assertion needs, so the engine can keep listening that long. */
    fun requiredListenMs(list: List<NetAssertion>): Long = list.filter { it.type.equals("no-data-within", true) }.maxOfOrNull { it.ms ?: 0 } ?: 0

    fun evaluate(list: List<NetAssertion>, r: NetResult): List<AssertionResult> = list.map { a ->
        val label = a.name ?: "net: ${a.type}${a.frame?.let { "[frame $it]" } ?: ""}${a.value?.let { " " + it.take(40) } ?: ""}"
        try { check(a, r, label) } catch (e: Exception) { AssertionResult(label, false, "invalid assertion: ${e.message}") }
    }

    private fun check(a: NetAssertion, r: NetResult, label: String): AssertionResult {
        val subject: ByteArray = when {
            a.frame == null -> r.received
            a.frame in r.frames.indices -> r.frames[a.frame!!]
            else -> return AssertionResult(label, false, "no frame ${a.frame}; ${r.frames.size} frame(s) received")
        }
        fun expected() = ByteCodec.decode(a.value ?: throw IllegalArgumentException("'value' is required"), a.encoding)
        return when (a.type.lowercase()) {
            "equals" -> {
                val e = expected()
                if (e.contentEquals(subject)) AssertionResult(label, true)
                else AssertionResult(label, false, "expected ${e.size} byte(s) ${preview(e)}, got ${subject.size} byte(s) ${preview(subject)}${firstDiff(e, subject)}")
            }
            "contains" -> {
                val e = expected()
                if (indexOf(subject, e) >= 0) AssertionResult(label, true)
                else AssertionResult(label, false, "bytes ${preview(e)} not found in ${subject.size} byte(s) ${preview(subject)}")
            }
            "regex" -> {
                val re = Regex(a.value ?: throw IllegalArgumentException("'value' is required"))
                if (re.containsMatchIn(String(subject, Charsets.ISO_8859_1))) AssertionResult(label, true)
                else AssertionResult(label, false, "pattern /${a.value}/ did not match ${preview(subject)}")
            }
            "length" -> compare(label, "length", subject.size.toLong(), a)
            "frame-count" -> compare(label, "frame count", r.frames.size.toLong(), a)
            "no-data-within" -> {
                val window = a.ms ?: throw IllegalArgumentException("'ms' is required")
                val first = r.firstByteAfterSendMs
                if (first == null || first > window) AssertionResult(label, true)
                else AssertionResult(label, false, "data arrived after ${first}ms, inside the ${window}ms quiet window")
            }
            else -> throw IllegalArgumentException("unknown assertion type '${a.type}' (equals, contains, regex, length, frame-count, no-data-within)")
        }
    }

    private fun compare(label: String, what: String, actual: Long, a: NetAssertion): AssertionResult {
        val want = a.value?.trim()?.toLongOrNull() ?: throw IllegalArgumentException("'value' must be an integer")
        val ok = when (a.op.lowercase()) {
            "eq", "==", "=" -> actual == want
            "ne", "!=" -> actual != want
            "gt", ">" -> actual > want
            "gte", ">=" -> actual >= want
            "lt", "<" -> actual < want
            "lte", "<=" -> actual <= want
            else -> throw IllegalArgumentException("unknown op '${a.op}' (eq, ne, gt, gte, lt, lte)")
        }
        return if (ok) AssertionResult(label, true) else AssertionResult(label, false, "$what is $actual, expected ${a.op} $want")
    }

    internal fun indexOf(hay: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty()) return 0
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    private fun firstDiff(e: ByteArray, g: ByteArray): String {
        val n = minOf(e.size, g.size)
        for (i in 0 until n) if (e[i] != g[i]) return " (first difference at offset $i)"
        return if (e.size != g.size) " (common prefix of $n byte(s))" else ""
    }

    /** Printable preview: text when it is all printable ASCII, else hex; truncated. */
    internal fun preview(b: ByteArray, max: Int = 48): String {
        val cut = b.copyOf(minOf(b.size, max))
        val more = if (b.size > max) "…" else ""
        return if (cut.all { (it.toInt() and 0xFF) in 0x20..0x7E }) "\"${String(cut, Charsets.US_ASCII)}$more\"" else "0x${ByteCodec.bytesToHex(cut)}$more"
    }
}
