package lh.mock

/** String matcher used for query, header and JSON-path conditions: `value`, `re:<regex>`, `*` (present), `!` (absent). */
sealed interface ValueMatcher {
    /** [actual] is null when the value is absent. */
    fun matches(actual: String?): Boolean

    data object Present : ValueMatcher { override fun matches(actual: String?) = actual != null }
    data object Absent : ValueMatcher { override fun matches(actual: String?) = actual == null }
    data class Exact(val value: String) : ValueMatcher { override fun matches(actual: String?) = actual == value }
    data class Pattern(val regex: Regex) : ValueMatcher { override fun matches(actual: String?) = actual != null && regex.matches(actual) }

    /** For a multi-valued source (repeated headers, JSON wildcards): absent holds only when there are no values. */
    fun matchesAny(values: List<String>): Boolean =
        if (this is Absent) values.isEmpty() else values.any { matches(it) }

    companion object {
        fun parse(spec: String): ValueMatcher = when {
            spec == "*" -> Present
            spec == "!" -> Absent
            spec.startsWith("re:") -> Pattern(Regex(spec.removePrefix("re:")))
            else -> Exact(spec)
        }

        /** Returns an error message for an unusable spec, or null. */
        fun validate(spec: String): String? =
            if (spec.startsWith("re:")) runCatching { Regex(spec.removePrefix("re:")) }.exceptionOrNull()?.let { "invalid regex: ${it.message}" } else null
    }
}
