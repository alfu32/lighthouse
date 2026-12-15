package lh.mock

import java.net.URLEncoder
import java.time.Clock
import java.util.Base64
import java.util.Random
import java.util.UUID
import kotlinx.serialization.json.JsonPrimitive

/** Everything a template expression may read. */
class TemplateContext(
    val request: RequestView?,
    val state: (String) -> String?,
    val scenario: (String) -> String?,
    /** Increments and returns the named counter. */
    val counter: (String) -> Long,
    val random: Random = Random(),
    val clock: Clock = Clock.systemUTC(),
)

/**
 * Mustache-flavoured templates: `{{expr}}` with optional filters `{{expr | json | upper}}`.
 *
 * Expressions: `request.method|url|path|body|host|ip`, `request.path.<param>`, `request.query.<name>`,
 * `request.headers.<name>`, `request.body.json.<jsonpath>`, `random.int [min max]`, `random.uuid`,
 * `random.string [n]`, `random.bool`, `random.pick a b c`, `now`, `now.iso|epoch|epochMs`,
 * `state.<key>`, `scenario.<name>`, `counter.<name>`, and Postman-style `$guid`, `$randomInt`, `$timestamp`,
 * `$isoTimestamp`. Filters: `json`, `upper`, `lower`, `urlencode`, `base64`, `default "x"`.
 * Unknown expressions render as an empty string. `\{{` renders a literal `{{`.
 */
object Templates {
    fun render(template: String, ctx: TemplateContext): String {
        if (!template.contains("{{")) return template
        val out = StringBuilder(template.length + 16)
        var i = 0
        while (i < template.length) {
            val open = template.indexOf("{{", i)
            if (open < 0) { out.append(template, i, template.length); break }
            if (open > 0 && template[open - 1] == '\\') {
                out.append(template, i, open - 1).append("{{")
                i = open + 2
                continue
            }
            val close = template.indexOf("}}", open + 2)
            if (close < 0) { out.append(template, i, template.length); break }
            out.append(template, i, open)
            out.append(evaluate(template.substring(open + 2, close).trim(), ctx))
            i = close + 2
        }
        return out.toString()
    }

    private fun evaluate(expr: String, ctx: TemplateContext): String {
        val parts = splitTop(expr, '|')
        var value = resolve(tokens(parts[0]), ctx)
        for (f in parts.drop(1)) value = filter(tokens(f), value)
        return value
    }

    private fun resolve(t: List<String>, ctx: TemplateContext): String {
        if (t.isEmpty()) return ""
        val head = t[0]
        val args = t.drop(1)
        val req = ctx.request
        return when {
            head == "request" || head.startsWith("request.") -> if (req == null) "" else request(head.removePrefix("request").removePrefix("."), req)
            head == "random.int" || head == "\$randomInt" -> {
                val lo = args.getOrNull(0)?.toLongOrNull() ?: 0L
                val hi = args.getOrNull(1)?.toLongOrNull() ?: 1000L
                if (hi < lo) lo.toString() else (lo + (ctx.random.nextDouble() * (hi - lo + 1)).toLong()).toString()
            }
            head == "random.uuid" || head == "\$guid" -> UUID(ctx.random.nextLong(), ctx.random.nextLong()).toString()
            head == "random.string" -> {
                val n = (args.getOrNull(0)?.toIntOrNull() ?: 12).coerceIn(0, 4096)
                val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
                buildString { repeat(n) { append(alphabet[ctx.random.nextInt(alphabet.length)]) } }
            }
            head == "random.bool" -> ctx.random.nextBoolean().toString()
            head == "random.pick" -> if (args.isEmpty()) "" else args[ctx.random.nextInt(args.size)]
            head == "now" || head == "now.iso" || head == "\$isoTimestamp" -> ctx.clock.instant().toString()
            head == "now.epoch" || head == "\$timestamp" -> ctx.clock.instant().epochSecond.toString()
            head == "now.epochMs" -> ctx.clock.millis().toString()
            head.startsWith("state.") -> ctx.state(head.removePrefix("state.")) ?: ""
            head.startsWith("scenario.") -> ctx.scenario(head.removePrefix("scenario.")) ?: ""
            head.startsWith("counter.") -> ctx.counter(head.removePrefix("counter.")).toString()
            else -> ""
        }
    }

    private fun request(sub: String, r: RequestView): String = when {
        sub == "method" -> r.method
        sub == "url" -> r.target
        sub == "path" -> r.path
        sub == "body" || sub == "body.text" -> r.bodyText
        sub == "host" -> r.headers["host"] ?: ""
        sub == "ip" -> r.remote
        sub.startsWith("path.") -> r.pathParams[sub.removePrefix("path.")] ?: ""
        sub.startsWith("pathParams.") -> r.pathParams[sub.removePrefix("pathParams.")] ?: ""
        sub.startsWith("query.") -> r.queryFirst(sub.removePrefix("query.")) ?: ""
        sub.startsWith("headers.") -> r.headers[sub.removePrefix("headers.").lowercase()] ?: ""
        sub.startsWith("body.json.") -> r.json?.let { j ->
            runCatching { JsonPathLite.select(j, sub.removePrefix("body.json.")).firstOrNull()?.let(JsonPathLite::asString) }.getOrNull()
        } ?: ""
        sub == "body.json" -> r.json?.toString() ?: ""
        else -> ""
    }

    private fun filter(t: List<String>, v: String): String = when (t.firstOrNull()) {
        "json" -> JsonPrimitive(v).toString()
        "upper" -> v.uppercase()
        "lower" -> v.lowercase()
        "urlencode" -> URLEncoder.encode(v, Charsets.UTF_8)
        "base64" -> Base64.getEncoder().encodeToString(v.toByteArray(Charsets.UTF_8))
        "default" -> if (v.isEmpty()) t.getOrNull(1) ?: "" else v
        else -> v
    }

    /** Splits [s] on [sep] outside of quotes. */
    private fun splitTop(s: String, sep: Char): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        for (c in s) {
            when {
                quote != null -> { cur.append(c); if (c == quote) quote = null }
                c == '"' || c == '\'' -> { quote = c; cur.append(c) }
                c == sep -> { out += cur.toString(); cur.setLength(0) }
                else -> cur.append(c)
            }
        }
        out += cur.toString()
        return out.map { it.trim() }
    }

    /** Whitespace tokens; quoted strings stay one token (quotes removed). */
    private fun tokens(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var has = false
        for (c in s) {
            when {
                quote != null -> if (c == quote) quote = null else cur.append(c)
                c == '"' || c == '\'' -> { quote = c; has = true }
                c.isWhitespace() -> if (cur.isNotEmpty() || has) { out += cur.toString(); cur.setLength(0); has = false }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty() || has) out += cur.toString()
        return out
    }
}
