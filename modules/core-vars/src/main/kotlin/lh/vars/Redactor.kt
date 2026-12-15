package lh.vars

import java.net.URLEncoder
import java.util.Base64

/**
 * Masks secrets in logs, reports and exports (NFR-06).
 * Redacts: known secret values (plain, URL-encoded, base64), sensitive headers, bearer/basic credentials,
 * JWT-looking tokens and `password=`/`client_secret=`-style assignments.
 */
class Redactor(secretValues: Collection<String> = emptyList(), private val minSecretLength: Int = 4) {
    private val needles: List<String> = secretValues
        .filter { it.length >= minSecretLength }
        .flatMap { v ->
            listOf(
                v,
                URLEncoder.encode(v, Charsets.UTF_8),
                Base64.getEncoder().encodeToString(v.toByteArray()),
            )
        }
        .distinct()
        .sortedByDescending { it.length }

    fun redact(text: String): String {
        var out = text
        for (n in needles) if (out.contains(n)) out = out.replace(n, MASK)
        out = BEARER.replace(out) { "${it.groupValues[1]} $MASK" }
        out = JWT.replace(out, MASK)
        out = ASSIGNMENT.replace(out) { "${it.groupValues[1]}$MASK" }
        return out
    }

    fun redactHeader(name: String, value: String): String =
        if (name.lowercase() in SENSITIVE_HEADERS) MASK else redact(value)

    companion object {
        const val MASK = "****"
        val SENSITIVE_HEADERS = setOf("authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key", "x-auth-token")
        private val BEARER = Regex("""(?i)\b(Bearer|Basic)\s+[A-Za-z0-9._~+/=-]{6,}""")
        private val JWT = Regex("""\beyJ[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]{5,}\.[A-Za-z0-9_-]*""")
        private val ASSIGNMENT = Regex(
            """(?i)\b((?:client_secret|password|passwd|access_token|refresh_token|id_token|api[_-]?key|secret|token)\b["']?\s*[=:]\s*["']?)([^\s&"',;}]+)""",
        )

        fun from(context: VariableContext) = Redactor(context.secretValues())
    }
}
