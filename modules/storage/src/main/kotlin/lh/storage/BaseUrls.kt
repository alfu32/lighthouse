package lh.storage

/**
 * How the collection `baseUrl` and the folders' `baseUrl` fragments combine with a request's relative URL.
 *
 * The effective base is the collection `baseUrl`, then each ancestor folder's fragment from the outermost to the innermost folder;
 * the request's own relative URL comes last. Rules:
 *  - exactly one `/` joins two parts, whatever leading or trailing slashes they carry;
 *  - an absolute part REPLACES everything before it. A part is absolute when it has a scheme (`://`) or starts with `{{`: such a
 *    part usually is a variable holding a whole URL, and variables are only expanded after the URL is composed, so a leading
 *    `{{var}}` is treated as absolute (a request URL `{{baseUrl}}/x` therefore ignores every base, as it always did);
 *  - an absolute request URL ignores all bases;
 *  - blank parts are skipped;
 *  - a base must not carry a query string or a fragment (`?`, `#`): that is reported as a diagnostic when the collection loads.
 */
object BaseUrls {
    fun isAbsolute(part: String): Boolean = part.contains("://") || part.trimStart().startsWith("{{")

    /** [base] and [part] with exactly one `/` between them. */
    fun join(base: String, part: String): String = base.trimEnd('/') + "/" + part.trimStart('/')

    /** Folds the collection base and the folder fragments (outermost first, null/blank skipped) into one base, or null when none is set. */
    fun compose(parts: List<String?>): String? {
        var out: String? = null
        for (raw in parts) {
            val p = raw?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            out = if (out == null || isAbsolute(p)) p else join(out, p)
        }
        return out
    }

    /** Why [base] cannot be used as a base URL part, or null. Variables are not looked into. */
    fun problem(base: String?): String? {
        val b = base ?: return null
        val plain = b.replace(Regex("\\{\\{[^}]*}}"), "")
        return if ('?' in plain || '#' in plain) "'$b' contains a query string or a fragment, which is not supported in a base URL (put it in the request)" else null
    }
}
