package lh.sse

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter

/**
 * Pure event filter for GUI filter boxes and assertions. All set criteria must match (AND).
 * Regexes use `containsMatchIn` (anchor with ^ $ for full matches); [negate] inverts the result.
 */
data class SseFilter(
    val types: Set<String> = emptySet(),
    val typeRegex: Regex? = null,
    val dataRegex: Regex? = null,
    val dataContains: String? = null,
    val ignoreCase: Boolean = true,
    val idRegex: Regex? = null,
    val negate: Boolean = false,
) {
    fun matches(e: SseEvent): Boolean {
        val ok = (types.isEmpty() || e.type in types) &&
            (typeRegex == null || typeRegex.containsMatchIn(e.type)) &&
            (dataRegex == null || dataRegex.containsMatchIn(e.data)) &&
            (dataContains == null || e.data.contains(dataContains, ignoreCase)) &&
            (idRegex == null || (e.id != null && idRegex.containsMatchIn(e.id)))
        return ok != negate
    }

    fun apply(events: List<SseEvent>): List<SseEvent> = if (this == ALL) events else events.filter(::matches)

    companion object {
        val ALL = SseFilter()

        /**
         * Parses a one-line filter box: whitespace-separated terms, all must match.
         * `type:update` (repeatable → any of), `id:/regex/` or `id:text`, `/regex/` or `data:/regex/` (data regex),
         * `-` prefix on a term is not supported; anything else is a case-insensitive substring of the data.
         * Returns null if a regex is invalid.
         */
        fun parse(query: String): SseFilter? {
            val types = LinkedHashSet<String>(); var dataRegex: Regex? = null; var idRegex: Regex? = null; var contains: String? = null
            fun rx(s: String): Regex? = runCatching { Regex(s) }.getOrNull()
            for (term in query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }) {
                when {
                    term.startsWith("type:") -> types += term.removePrefix("type:")
                    term.startsWith("id:/") && term.endsWith("/") && term.length > 4 -> idRegex = rx(term.substring(4, term.length - 1)) ?: return null
                    term.startsWith("id:") -> idRegex = rx("^" + Regex.escape(term.removePrefix("id:")) + "$") ?: return null
                    term.startsWith("data:/") && term.endsWith("/") && term.length > 6 -> dataRegex = rx(term.substring(6, term.length - 1)) ?: return null
                    term.startsWith("/") && term.endsWith("/") && term.length > 2 -> dataRegex = rx(term.substring(1, term.length - 1)) ?: return null
                    else -> contains = if (contains == null) term else "$contains $term"
                }
            }
            return SseFilter(types = types, dataRegex = dataRegex, dataContains = contains, idRegex = idRegex)
        }
    }
}

fun Flow<SseEvent>.filtered(filter: SseFilter): Flow<SseEvent> = if (filter == SseFilter.ALL) this else filter { filter.matches(it) }
