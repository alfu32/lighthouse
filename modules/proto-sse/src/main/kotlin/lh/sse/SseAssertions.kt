package lh.sse

import lh.exec.ExecEvent

/**
 * Assertions over a recorded event list (FR-PROTO-03: "receive N messages within T"). Pure functions returning
 * `ExecEvent.TestResult`, so runners and reporters can consume them unchanged. Times are ms since stream start.
 */
object SseAssertions {
    fun count(events: List<SseEvent>, filter: SseFilter = SseFilter.ALL, withinMs: Long? = null): Int =
        events.count { filter.matches(it) && (withinMs == null || it.atMs <= withinMs) }

    fun atLeast(name: String, events: List<SseEvent>, n: Int, withinMs: Long? = null, filter: SseFilter = SseFilter.ALL): ExecEvent.TestResult {
        val c = count(events, filter, withinMs)
        return result(name, c >= n, "expected at least $n event(s)${within(withinMs)}, got $c")
    }

    fun exactly(name: String, events: List<SseEvent>, n: Int, withinMs: Long? = null, filter: SseFilter = SseFilter.ALL): ExecEvent.TestResult {
        val c = count(events, filter, withinMs)
        return result(name, c == n, "expected exactly $n event(s)${within(withinMs)}, got $c")
    }

    /** "No data within T": no matching event arrived in the window. */
    fun none(name: String, events: List<SseEvent>, withinMs: Long? = null, filter: SseFilter = SseFilter.ALL): ExecEvent.TestResult {
        val c = count(events, filter, withinMs)
        return result(name, c == 0, "expected no event(s)${within(withinMs)}, got $c")
    }

    fun dataContains(name: String, events: List<SseEvent>, text: String, filter: SseFilter = SseFilter.ALL): ExecEvent.TestResult {
        val hit = events.any { filter.matches(it) && it.data.contains(text) }
        return result(name, hit, "no matching event contains \"$text\" (${events.count { filter.matches(it) }} matching event(s) seen)")
    }

    fun dataMatches(name: String, events: List<SseEvent>, regex: Regex, filter: SseFilter = SseFilter.ALL): ExecEvent.TestResult {
        val hit = events.any { filter.matches(it) && regex.containsMatchIn(it.data) }
        return result(name, hit, "no matching event data matches /${regex.pattern}/")
    }

    /** The given event types occur in this order (other events may be interleaved). */
    fun typeOrder(name: String, events: List<SseEvent>, types: List<String>): ExecEvent.TestResult {
        var i = 0
        for (e in events) if (i < types.size && e.type == types[i]) i++
        return result(name, i == types.size, "expected types in order $types; matched $i of ${types.size} (seen ${events.map { it.type }})")
    }

    /** Event ids strictly increase numerically; non-numeric ids fail. */
    fun idsIncrease(name: String, events: List<SseEvent>): ExecEvent.TestResult {
        var last = Long.MIN_VALUE
        for (e in events) {
            val id = e.id?.toLongOrNull() ?: return result(name, false, "event #${e.seq} has a non-numeric id ${e.id?.let { "\"$it\"" } ?: "(none)"}")
            if (id <= last) return result(name, false, "event #${e.seq} id $id does not increase (previous $last)")
            last = id
        }
        return ExecEvent.TestResult(name, true)
    }

    private fun within(ms: Long?) = if (ms == null) "" else " within ${ms} ms"
    private fun result(name: String, ok: Boolean, failure: String) = ExecEvent.TestResult(name, ok, if (ok) null else failure)
}
