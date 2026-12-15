package lh.app.vm

/** One entry of the command palette (FR-UI-02). */
data class Command(val id: String, val title: String, val category: String = "", val shortcut: String? = null, val action: () -> Unit)

object Fuzzy {
    /** Subsequence match of [query] in [text]; higher is better, null when it does not match. */
    fun score(query: String, text: String): Int? {
        if (query.isBlank()) return 0
        val q = query.lowercase().filter { !it.isWhitespace() }
        val t = text.lowercase()
        var ti = 0
        var score = 0
        var prev = -2
        for (qc in q) {
            val found = t.indexOf(qc, ti)
            if (found < 0) return null
            score += 10
            if (found == prev + 1) score += 15
            if (found == 0 || !t[found - 1].isLetterOrDigit()) score += 12
            score -= (found - ti).coerceAtMost(8)
            prev = found
            ti = found + 1
        }
        if (t.startsWith(q)) score += 40
        if (t.contains(q)) score += 25
        return score - text.length / 8
    }
}

class CommandPaletteModel(private val provider: () -> List<Command>) {
    fun filter(query: String, limit: Int = 50): List<Command> =
        provider().mapNotNull { c -> Fuzzy.score(query, "${c.category} ${c.title}".trim())?.let { c to it } }
            .sortedByDescending { it.second }.take(limit).map { it.first }
}
