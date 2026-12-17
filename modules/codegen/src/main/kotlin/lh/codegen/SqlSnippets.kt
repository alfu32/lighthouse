package lh.codegen

import lh.model.KeyValue
import lh.model.Request
import lh.model.SqlParam
import lh.model.SqlSpec
import lh.sql.DriverCatalog
import lh.sql.SqlDialects
import lh.sql.SqlFlavor
import lh.sql.SqlMasking
import lh.sql.SqlSafety
import lh.sql.SqlScript
import lh.sql.SqlScriptException
import lh.sql.SqlStatement
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID

/**
 * Snippets for SQL requests (FR-SQL-09): a small complete program that connects, prepares each statement, binds the parameters, runs it,
 * prints the rows (or the affected rows) and closes everything. The targets are ordinary snippet templates (`snippet/sql-*`); this object
 * only prepares what they print and never decides anything that depends on the language:
 *
 *  - the statements are split and the markers are found with [SqlScript] (the tokenizer the app runs requests with), never with a regex over the text;
 *  - parameters are always bound: each marker is rewritten to the placeholder style the driver uses (`style-<family>` in the target's `options`);
 *  - every value that goes into the program (the SQL text, string and typed parameters, names, driver properties) is made into a literal by the
 *    patterns of the target (`lit-*` options) around its own string escaper (`escape` option);
 *  - the user and the password are NEVER written: the program reads them from environment variables.
 */
internal object SqlSnippets {
    private val placeholder = Regex("""\{\{\s*([^{}]+?)\s*}}""")

    fun appliesTo(request: Request) = request.protocol == "sql" && request.sql != null

    /** `postgres`, `mysql`, `sqlserver`, `sqlite`, `oracle` or `other` for a (resolved) JDBC URL. */
    fun family(url: String): String = when (SqlDialects.forUrl(url.trim())?.id) {
        "postgresql", "cockroachdb", "redshift" -> "postgres"
        "mysql", "mariadb" -> "mysql"
        "sqlserver" -> "sqlserver"
        "sqlite" -> "sqlite"
        "oracle" -> "oracle"
        else -> "other"
    }

    private fun resolve(text: String, o: SnippetOptions): String = placeholder.replace(text) { m ->
        val name = m.groupValues[1]
        if (name in o.secretNames && !o.includeSecrets) m.value else o.variables[name] ?: m.value
    }

    /** Whether [target] (with its options) is offered for [request]: command-line clients only for their own database. */
    fun offered(topts: Map<String, String>, request: Request, o: SnippetOptions): Boolean {
        val only = topts["only"]?.takeIf { it.isNotBlank() } ?: return true
        val url = resolve(request.sql?.connection.orEmpty(), o)
        val resolved = url.isNotEmpty() && !placeholder.containsMatchIn(url)
        return !resolved || family(url) == only
    }

    /** `{{shop.user}}` -> `SHOP_USER`; a name that is not a legal environment variable name is cleaned up. */
    fun envName(variable: String): String {
        val n = variable.trim().replace(Regex("[^A-Za-z0-9]+"), "_").trim('_').uppercase()
        return if (n.isEmpty()) "DB" else if (n[0].isDigit()) "V_$n" else n
    }

    private fun singleVariable(text: String): String? = placeholder.matchEntire(text.trim())?.groupValues?.get(1)
    private fun firstVariable(text: String): String? = placeholder.find(text)?.groupValues?.get(1)

    /** Makes text safe for one line of a `//`, `#` or `--` comment (and for `/* */`): no line break of any kind, no comment closers. */
    fun commentText(s: String, max: Int = 200): String {
        val t = s.replace(Regex("[\\p{Cc}\\p{Cf}\\u2028\\u2029\\u0085]+"), " ").replace("*/", "* /").replace("/*", "/ *").replace("-->", "- ->").replace("{-", "{ -").replace("-}", "- }").replace("\\", "/").trim()
        return if (t.length > max) t.take(max) + "..." else t
    }

    // ---- pattern based literals --------------------------------------------------------------------------------------------

    private class Lang(val o: Map<String, String>) {
        val esc: (String) -> String = Escapers.named(o["escape"] ?: "dq")
        val language: String = o["language-name"] ?: "this language"
        private val token = Regex("""\{(s|v|b64|hex|bytes|e|n)}""")
        private val connEsc: (String) -> String = Escapers.named(o["conn-escape"] ?: o["escape"] ?: "dq")
        /** A literal for a connection part (host, port, database): the same as [str] unless the target says otherwise (`conn-string`, `conn-escape`: the shell for the command-line clients). */
        fun conn(s: String) = fill(o["conn-string"] ?: o["lit-string"] ?: "\"{s}\"", s = s, escape = connEsc)
        fun fill(pattern: String, s: String = "", v: String = "", b64: String = "", hex: String = "", e: String = "", n: String = "", escape: (String) -> String = esc): String =
            token.replace(pattern) { m ->
                when (m.groupValues[1]) {
                    "s" -> escape(s); "v" -> v; "b64" -> b64; "hex" -> hex; "e" -> e
                    "bytes" -> hex.chunked(2).joinToString(", ") { "0x$it" }   // a list of byte values for array literals
                    else -> n
                }
            }
        private val nl = Regex("[\r\n]")
        private fun utf8Hex(s: String) = s.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
        /** A string literal. With the `str-nl` option a line break inside the value is written as a separate piece (command-line clients read scripts line by line). */
        fun str(s: String): String {
            val pattern = o["lit-string"] ?: "\"{s}\""
            val joiner = o["str-nl"]
            if (joiner == null || !nl.containsMatchIn(s)) return fill(pattern, s = s, hex = utf8Hex(s))
            val out = StringBuilder(); var last = 0
            for (m in nl.findAll(s)) {
                out.append(fill(pattern, s = s.substring(last, m.range.first), hex = utf8Hex(s.substring(last, m.range.first)))).append(joiner.replace("{code}", m.value[0].code.toString()))
                last = m.range.last + 1
            }
            return out.append(fill(pattern, s = s.substring(last), hex = utf8Hex(s.substring(last)))).toString()
        }
        fun env(name: String) = fill(o["env"] ?: "env(\"{n}\")", n = name)
        fun envTyped(type: String, name: String, value: Boolean = false): String {
            val e = if (value) o["env-param"]?.let { fill(it, n = name) } ?: env(name) else env(name)
            return o["env-$type"]?.let { fill(it, e = e, n = name) } ?: e
        }
        fun int(v: String) = fill(o["lit-int"] ?: "{v}", v = v)
        fun nullLit() = o["lit-null"] ?: "null"
        fun bool(b: Boolean) = o[if (b) "lit-true" else "lit-false"] ?: b.toString()
    }

    private class Part(val expr: String, val isEnv: Boolean, val env: String?, val raw: String)

    private fun canonicalType(t: String): String = when (t.trim().lowercase().ifEmpty { "string" }) {
        "string", "text", "varchar" -> "string"
        "int", "integer" -> "int"
        "long", "bigint" -> "long"
        "decimal", "numeric", "number" -> "decimal"
        "double", "float", "real" -> "double"
        "bool", "boolean" -> "bool"
        "date" -> "date"; "time" -> "time"
        "timestamp", "datetime" -> "timestamp"
        "null" -> "null"
        "uuid" -> "uuid"
        "bytes", "binary", "blob" -> "bytes"
        "json", "jsonb" -> "json"
        else -> throw GenerationException("unknown parameter type '${t.take(30)}' (string, int, long, decimal, double, bool, date, time, timestamp, uuid, json, bytes, null)")
    }

    /** A typed literal for [p]'s value, or a read of the environment variable when the value is still a `{{variable}}`. */
    private fun literal(lang: Lang, p: SqlParam, value: String, envNames: MutableMap<String, String>): String {
        val type = canonicalType(p.type)
        if (type == "null") return lang.nullLit()
        if (placeholder.containsMatchIn(value) && lang.o["env-unsupported"] == "true") {
            envNames.putIfAbsent("!" + envName(firstVariable(value)!!), commentText(p.name, 60))
            return lang.nullLit()
        }
        if (placeholder.containsMatchIn(value)) {
            val n = envName(firstVariable(value)!!)
            envNames.putIfAbsent(n, "value of the parameter ${commentText(p.name, 60)}")
            return lang.envTyped(type, n, value = true)
        }
        fun bad(what: String): Nothing = throw GenerationException("parameter '${commentText(p.name, 60)}': '${commentText(value, 40)}' is not a valid $what")
        val v = value.trim()
        return when (type) {
            "string" -> lang.str(value)
            "int" -> { val i = v.toIntOrNull() ?: bad("int"); lang.fill(lang.o["lit-int"] ?: "{v}", s = i.toString(), v = i.toString()) }
            "long" -> { val i = v.toLongOrNull() ?: bad("long"); lang.fill(lang.o["lit-long"] ?: lang.o["lit-int"] ?: "{v}", s = i.toString(), v = i.toString()) }
            "decimal" -> { val d = runCatching { BigDecimal(v) }.getOrNull() ?: bad("decimal"); lang.fill(lang.o["lit-decimal"] ?: "{v}", s = d.toPlainString(), v = d.toPlainString()) }
            "double" -> {
                val d = v.toDoubleOrNull()?.takeIf { it.isFinite() } ?: bad("double")
                val t = BigDecimal(v.takeIf { runCatching { BigDecimal(it) }.isSuccess } ?: d.toString()).toPlainString()
                lang.fill(lang.o["lit-double"] ?: "{v}", s = t, v = if ('.' in t) t else "$t.0")
            }
            "bool" -> when (v.lowercase()) {
                "true", "1", "yes", "y", "t", "on" -> lang.bool(true)
                "false", "0", "no", "n", "f", "off" -> lang.bool(false)
                else -> bad("boolean")
            }
            "date" -> { val d = runCatching { LocalDate.parse(v) }.getOrNull() ?: bad("date (ISO-8601, 2024-05-17)"); lang.fill(lang.o["lit-date"] ?: lang.o["lit-string"] ?: "\"{s}\"", s = d.toString(), v = d.toString()) }
            "time" -> { val t = runCatching { LocalTime.parse(v) }.getOrNull() ?: bad("time (ISO-8601, 13:45:00)"); val s = t.toString().let { if (it.length == 5) "$it:00" else it }; lang.fill(lang.o["lit-time"] ?: lang.o["lit-string"] ?: "\"{s}\"", s = s, v = s) }
            "timestamp" -> {
                val t = runCatching { LocalDateTime.parse(v) }.getOrNull()
                    ?: runCatching { OffsetDateTime.parse(v).toInstant().atOffset(java.time.ZoneOffset.UTC).toLocalDateTime() }.getOrNull()
                    ?: runCatching { LocalDate.parse(v).atStartOfDay() }.getOrNull() ?: bad("timestamp (ISO-8601, 2024-05-17T13:45:00)")
                val s = t.toString().let { if (it.length == 16) "$it:00" else it }
                lang.fill(lang.o["lit-timestamp"] ?: lang.o["lit-string"] ?: "\"{s}\"", s = s, v = s)
            }
            "uuid" -> { val u = runCatching { UUID.fromString(v) }.getOrNull() ?: bad("uuid"); lang.fill(lang.o["lit-uuid"] ?: lang.o["lit-string"] ?: "\"{s}\"", s = u.toString(), v = u.toString()) }
            "json" -> lang.fill(lang.o["lit-json"] ?: lang.o["lit-string"] ?: "\"{s}\"", s = value)
            "bytes" -> {
                val raw = runCatching { Base64.getDecoder().decode(v) }.getOrNull() ?: bad("base64 value")
                lang.fill(lang.o["lit-bytes"] ?: lang.o["lit-string"] ?: "\"{s}\"", s = Base64.getEncoder().encodeToString(raw), b64 = Base64.getEncoder().encodeToString(raw), hex = raw.joinToString("") { "%02x".format(it) })
            }
            else -> lang.str(value)
        }
    }

    /** The T-SQL type a parameter is declared with in `sp_executesql` (command-line client and tiny_tds). */
    private fun sqlServerType(t: String) = when (t) {
        "int" -> "int"; "long" -> "bigint"; "decimal" -> "decimal(38, 10)"; "double" -> "float"; "bool" -> "bit"; "date" -> "date"; "time" -> "time"
        "timestamp" -> "datetime2"; "uuid" -> "uniqueidentifier"; "bytes" -> "varbinary(max)"; else -> "nvarchar(max)"
    }

    // ---- statements ---------------------------------------------------------------------------------------------------------

    private val QUERY_START = setOf("SELECT", "SHOW", "EXPLAIN", "DESCRIBE", "DESC", "VALUES", "TABLE", "PRAGMA", "LIST", "WITH")
    private val DML = setOf("INSERT", "UPDATE", "DELETE", "MERGE", "REPLACE", "UPSERT")

    /** `query` (prints rows), `call` (a procedure: rows or a count) or `update` (prints the affected rows). */
    fun kindOf(s: SqlStatement): String {
        val w = s.words
        val first = s.firstKeyword
        return when {
            first == "WITH" -> if (w.any { it in DML } && "RETURNING" !in w && "OUTPUT" !in w) "update" else "query"
            first in QUERY_START -> "query"
            first in DML && ("RETURNING" in w || "OUTPUT" in w) -> "query"
            first in setOf("CALL", "EXEC", "EXECUTE") -> "call"
            else -> "update"
        }
    }

    private fun safeName(key: String, taken: Set<String>): String {
        var n = when {
            key.all { it.isDigit() } -> "p$key"
            Regex("[A-Za-z_][A-Za-z0-9_]*").matches(key) -> key
            else -> "p_" + key.filter { it.isLetterOrDigit() && it.code < 128 }.take(20)
        }
        while (n in taken) n += "_"
        return n
    }

    private class Bound(val key: String, val name: String, val index: Int)

    /** Rewrites [s] to the placeholder [style] and returns the text and the parameters in the order the driver wants their values. */
    private fun convert(s: SqlStatement, style: String, escapeColon: Boolean, percent: Boolean, nullKeys: Set<String>): Pair<String, List<Bound>> {
        val text = s.prepared
        val sb = StringBuilder()
        val bound = ArrayList<Bound>()
        val byKey = LinkedHashMap<String, Bound>()
        val names = HashSet<String>()
        val named = style in setOf("colon", "at", "pyformat", "dollar")
        var last = 0
        fun plain(seg: String) {
            var t = seg
            if (percent) t = t.replace("%", "%%")
            if (escapeColon) t = t.replace(Regex("(?<!:):(?!:)"), "\\\\:")
            sb.append(t)
        }
        s.markers.forEachIndexed { i, off ->
            plain(text.substring(last, off))
            last = off + 1
            val key = s.bindings[i]
            if (key in nullKeys) { sb.append("NULL"); return@forEachIndexed }
            val existing = if (named) byKey[key] else null
            val b = existing ?: Bound(key, safeName(key, names).also { names += it }, bound.size + 1).also { bound += it; if (named) byKey[key] = it }
            val pos = (if (named) b.index else bound.size)
            sb.append(
                when (style) {
                    "qmark" -> "?"
                    "dollar" -> "\$${b.index}"
                    "colon" -> ":${b.name}"
                    "at" -> "@${b.name}"
                    "pyformat" -> "%(${b.name})s"
                    "format" -> "%s"
                    "colon-num" -> ":$pos"
                    "at-p" -> "@p$pos"
                    else -> throw GenerationException("unknown placeholder style '$style'")
                },
            )
        }
        plain(text.substring(last))
        return sb.toString() to bound
    }

    // ---- connection ---------------------------------------------------------------------------------------------------------

    private val urlUserinfo = Regex("""(//)[^/@\s?;]*@""")
    private val oracleCreds = Regex("""(jdbc:oracle:[a-z]+:)[^/@\s:]*/[^@\s]*@""", RegexOption.IGNORE_CASE)
    private val userKeys = setOf("user", "username", "uid", "userid", "user id", "login", "loginname")

    private class StrippedUrl(val url: String, val credentialsRemoved: Boolean, val omitted: List<String>)

    /** The URL without credentials (user, password, token, ... parameters and userinfo) and without the parameters that load code. */
    private fun cleanUrl(url: String): StrippedUrl {
        var u = url.trim()
        var removed = false
        if (urlUserinfo.containsMatchIn(u)) { u = urlUserinfo.replace(u, "$1"); removed = true }
        if (oracleCreds.containsMatchIn(u)) { u = oracleCreds.replace(u) { "${it.groupValues[1]}@" }; removed = true }
        val semicolon = !u.contains('?') && u.contains(';')
        val sep = if (u.contains('?')) '?' else ';'
        val at = u.indexOf(sep)
        if (at < 0) return StrippedUrl(u, removed, emptyList())
        val head = u.substring(0, at)
        val pieces = u.substring(at + 1).split(if (semicolon) ";" else "&").filter { it.isNotEmpty() }
        val omitted = ArrayList<String>()
        val kept = pieces.filter { piece ->
            val key = piece.substringBefore('=').trim()
            val lower = key.lowercase()
            val code = SqlSafety.findings("$head?$key=x").any { it.kind == SqlSafety.Kind.CODE }
            when {
                SqlMasking.isSecretName(key) || lower in userKeys -> { removed = true; false }
                code -> { omitted += key; false }
                else -> true
            }
        }
        val tail = if (kept.isEmpty()) "" else if (semicolon) kept.joinToString("") { ";$it" } else "?" + kept.joinToString("&")
        return StrippedUrl(head + tail, removed, omitted)
    }

    private enum class Tls { DEFAULT, OFF, ON, VERIFY }

    private fun tlsOf(family: String, extras: List<Pair<String, String>>): Pair<Tls, Set<String>> {
        val m = extras.associate { it.first.lowercase() to it.second.trim().lowercase() }
        val used = HashSet<String>()
        fun take(vararg k: String): String? { for (n in k) m[n]?.let { used += n; return it } ; return null }
        val mode = when (family) {
            "postgres" -> {
                val sslmode = take("sslmode"); val ssl = take("ssl")
                when {
                    sslmode != null -> when (sslmode) { "disable" -> Tls.OFF; "require" -> Tls.ON; "verify-ca", "verify-full" -> Tls.VERIFY; else -> Tls.DEFAULT }
                    ssl == "true" || ssl == "" && "ssl" in m -> Tls.VERIFY
                    ssl == "false" -> Tls.OFF
                    else -> Tls.DEFAULT
                }
            }
            "mysql" -> {
                val sslMode = take("sslmode"); val useSsl = take("usessl"); val require = take("requiressl"); val verify = take("verifyservercertificate")
                when {
                    sslMode != null -> when (sslMode) { "disabled" -> Tls.OFF; "required" -> Tls.ON; "verify_ca", "verify_identity" -> Tls.VERIFY; else -> Tls.DEFAULT }
                    useSsl == "false" -> Tls.OFF
                    useSsl == "true" || require == "true" -> if (verify == "true") Tls.VERIFY else Tls.ON
                    else -> Tls.DEFAULT
                }
            }
            "sqlserver" -> {
                val encrypt = take("encrypt"); val trust = take("trustservercertificate")
                when {
                    encrypt == "false" || encrypt == "optional" || encrypt == "no" -> Tls.OFF
                    (encrypt != null || trust != null) && trust == "true" -> Tls.ON
                    encrypt != null -> Tls.VERIFY
                    else -> Tls.DEFAULT
                }
            }
            else -> Tls.DEFAULT
        }
        return mode to used
    }

    private val bundled = mapOf(
        "postgresql" to "org.postgresql:postgresql:42.7.15", "cockroachdb" to "org.postgresql:postgresql:42.7.15", "sqlite" to "org.xerial:sqlite-jdbc:3.55.0.0",
        "h2" to "com.h2database:h2:2.5.252", "sqlserver" to "com.microsoft.sqlserver:mssql-jdbc:13.6.3.jre11",
    )

    /** Maven coordinates (or where to get the driver) for the JDBC targets. */
    internal fun driverNote(url: String): String {
        val d = SqlDialects.forUrl(url.trim())
        val id = d?.id
        bundled[id]?.let { return it }
        if (id != null) DriverCatalog.forDialect(id)?.let { e -> e.main?.let { return it.coordinates }; e.manualUrl?.let { return "download ${e.name} from $it" } }
        val scheme = Regex("""^jdbc:[A-Za-z0-9_.+-]+:""").find(url.trim())?.value
        return if (scheme != null) "the JDBC driver for $scheme" else "the JDBC driver of your database"
    }

    // ---- the context ----------------------------------------------------------------------------------------------------------

    fun context(request: Request, o: SnippetOptions, topts: Map<String, String>, targetId: String): Map<String, Any?> {
        val spec: SqlSpec = request.sql ?: throw GenerationException("'$targetId' needs an SQL request")
        val lang = Lang(topts)
        val jdbc = topts["jdbc"] == "true"
        val ctx = LinkedHashMap<String, Any?>()
        val notes = ArrayList<String>()
        val envVars = LinkedHashMap<String, String>()

        // --- connection, after inheritance (the caller merged the collection and folder defaults) and variable resolution
        val rawUrl = spec.connection.trim()
        val resolvedUrl = resolve(rawUrl, o)
        val urlKnown = resolvedUrl.isNotEmpty() && !placeholder.containsMatchIn(resolvedUrl.substringBefore("//").substringBefore('@'))
        val urlHasVars = placeholder.containsMatchIn(resolvedUrl)
        val fam = if (urlKnown) family(resolvedUrl) else (topts["only"] ?: "other")
        val only = topts["only"]
        if (only != null && urlKnown && fam != only) {
            val names = mapOf("postgres" to "PostgreSQL", "mysql" to "MySQL or MariaDB", "sqlserver" to "SQL Server", "sqlite" to "SQLite", "oracle" to "Oracle")
            throw GenerationException("the '$targetId' snippet is for ${names[only] ?: only} connections; this request connects to ${commentText(SqlDialects.forUrl(resolvedUrl)?.name ?: Regex("^jdbc:[A-Za-z0-9_.+-]+:").find(resolvedUrl)?.value ?: "another database", 60)}")
        }
        val clean = cleanUrl(resolvedUrl)
        val urlEnv = envName(singleVariable(rawUrl) ?: firstVariable(rawUrl) ?: "db.url").let { if (it.endsWith("_URL")) it else "DB_URL" }
        val wholeUrlFromEnv = jdbc && (resolvedUrl.isEmpty() || !urlKnown && urlHasVars)
        if (wholeUrlFromEnv) envVars[urlEnv] = "the JDBC URL of the database (without user and password)"
        ctx["jdbcUrlExpr"] = if (wholeUrlFromEnv) lang.env(urlEnv) else lang.str(clean.url)
        ctx["urlFromEnv"] = wholeUrlFromEnv
        if (clean.credentialsRemoved) notes += "credentials found in the connection URL were not copied: the program reads the user and password from the environment"
        if (clean.omitted.isNotEmpty()) notes += "omitted (they can load code): URL parameter ${clean.omitted.joinToString(", ") { commentText(it, 40) }}"

        val parts = if (urlKnown) SqlDialects.parse(clean.url) else null
        val drivers = topts["drivers"]?.split(',')?.map { it.trim() }.orEmpty()
        val hasDriver = jdbc || (fam in drivers && (urlKnown || only != null))
        fun part(raw: String, fallback: String, defaultEnv: String): Part? {
            if (raw.isEmpty() && fallback.isEmpty()) return null
            if (placeholder.containsMatchIn(raw)) {
                val n = envName(firstVariable(raw) ?: defaultEnv)
                envVars.putIfAbsent(n, "the database " + defaultEnv.substringAfterLast('_').lowercase())
                return Part(lang.env(n), true, n, raw)
            }
            val v = raw.ifEmpty { fallback }
            return Part(lang.conn(v), false, null, v)
        }
        val dialect = SqlDialects.forUrl(clean.url)
        val prefix = (firstVariable(spec.connection)?.let { envName(it).removeSuffix("_URL") } ?: "DB").ifEmpty { "DB" }
        var host: Part? = null; var port: Part? = null; var db: Part? = null
        var oracleSid = false; var memory = false
        if (!jdbc) {
            if (parts != null) {
                host = part(parts.host, "", "${prefix}_HOST")
                port = part(parts.port, dialect?.defaultPort?.toString().orEmpty(), "${prefix}_PORT")
                db = part(parts.database, "", "${prefix}_DATABASE")
                oracleSid = parts.form == "sid"; memory = parts.form == "memory"
            } else if (only != null) {
                // the whole URL is a variable that is not available here: the address comes from the environment
                host = part("{{${prefix.lowercase()}.host}}", "", "${prefix}_HOST")
                port = part("{{${prefix.lowercase()}.port}}", "", "${prefix}_PORT")
                db = part("{{${prefix.lowercase()}.database}}", "", "${prefix}_DATABASE")
                notes += "the connection URL is not available here: set ${prefix}_HOST, ${prefix}_PORT and ${prefix}_DATABASE"
            }
        }
        if (fam == "sqlite" && memory) db = Part(lang.conn(":memory:"), false, null, ":memory:")
        ctx["hasDriver"] = hasDriver
        ctx["noDriver"] = !jdbc && !hasDriver
        ctx["dialectName"] = commentText(dialect?.name ?: SqlFlavor.ofUrl(clean.url).name.lowercase(), 40)
        val scheme = Regex("""^jdbc:[A-Za-z0-9_.+-]+:""").find(resolvedUrl)?.value ?: "jdbc:"
        ctx["todoConnection"] = if (urlKnown) "TODO: no known ${lang.language} driver mapping for ${commentText(scheme, 40)} - fill in the connection"
            else "TODO: the connection URL is not known here (a {{variable}} without a value) - fill in the connection"
        for (f in listOf("postgres", "mysql", "sqlserver", "sqlite", "oracle")) ctx["is" + f.replaceFirstChar { it.uppercase() }] = hasDriver && fam == f
        ctx["isOther"] = !hasDriver
        ctx["family"] = fam
        ctx["hostExpr"] = host?.expr; ctx["hasHost"] = host != null; ctx["hostIsEnv"] = host?.isEnv == true
        ctx["portExpr"] = port?.expr; ctx["hasPort"] = port != null
        ctx["portNum"] = port?.let { p ->
            if (p.isEnv) (topts["env-port"]?.let { lang.fill(it, e = lang.env(p.env!!)) } ?: lang.envTyped("int", p.env!!))
            else p.raw.toIntOrNull()?.let { lang.fill(topts["lit-port"] ?: topts["lit-int"] ?: "{v}", v = it.toString()) } ?: p.expr
        }
        ctx["dbExpr"] = db?.expr; ctx["hasDb"] = db != null
        ctx["oracleSid"] = oracleSid; ctx["oracleService"] = !oracleSid
        ctx["sqliteMemory"] = memory

        // TLS
        val (tls, tlsUsed) = tlsOf(fam, parts?.extras.orEmpty())
        ctx["tlsDefault"] = tls == Tls.DEFAULT; ctx["tlsOff"] = tls == Tls.OFF; ctx["tlsOn"] = tls == Tls.ON; ctx["tlsVerify"] = tls == Tls.VERIFY
        ctx["hasTls"] = tls != Tls.DEFAULT
        ctx["sslmode"] = when (tls) { Tls.OFF -> "disable"; Tls.ON -> "require"; Tls.VERIFY -> "verify-full"; Tls.DEFAULT -> "prefer" }
        val untranslated = parts?.extras.orEmpty().map { it.first }.filter { it.lowercase() !in tlsUsed && !SqlMasking.isSecretName(it) && it.lowercase() !in userKeys }
        if (!jdbc && untranslated.isNotEmpty()) notes += "not translated: ${untranslated.joinToString(", ") { commentText(it, 40) }}"
        if (!jdbc && !hasDriver && urlKnown) { /* the template prints the TODO */ }

        // --- user and password: always from the environment
        val userVar = singleVariable(spec.user)
        val passVar = singleVariable(spec.password)
        val userEnv = userVar?.let(::envName) ?: "DB_USER"
        val passEnv = passVar?.let(::envName) ?: "DB_PASSWORD"
        val needsCredentials = fam != "sqlite"
        if (needsCredentials) { envVars[userEnv] = "the database user"; envVars[passEnv] = "the database password" }
        ctx["needsCredentials"] = needsCredentials
        ctx["userEnv"] = userEnv; ctx["passwordEnv"] = passEnv
        ctx["userExpr"] = lang.env(userEnv); ctx["passwordExpr"] = lang.env(passEnv)
        ctx["hasUser"] = true

        // --- options
        ctx["autocommit"] = spec.txMode == "autocommit"; ctx["commitAtEnd"] = spec.txMode == "commit"; ctx["rollbackAtEnd"] = spec.txMode == "rollback"
        ctx["transaction"] = spec.txMode
        ctx["maxRows"] = spec.rowLimit; ctx["hasMaxRows"] = spec.rowLimit > 0
        ctx["timeoutSeconds"] = spec.timeout; ctx["timeoutMs"] = spec.timeout * 1000L; ctx["hasTimeout"] = spec.timeout > 0
        ctx["readOnly"] = spec.isReadOnly
        ctx["hasFetchSize"] = (spec.fetchSize ?: 0) > 0; ctx["fetchSize"] = spec.fetchSize ?: 0
        ctx["hasSchema"] = !spec.schema.isNullOrBlank(); ctx["schemaExpr"] = spec.schema?.let { lang.str(resolve(it, o)) }
        ctx["hasCatalog"] = !spec.catalog.isNullOrBlank(); ctx["catalogExpr"] = spec.catalog?.let { lang.str(resolve(it, o)) }
        if (!jdbc && (ctx["hasSchema"] == true || ctx["hasCatalog"] == true)) notes += "not translated: schema/catalog (select them with the database's own command, for example SET search_path or USE)"
        if (spec.stopsOnError.not()) notes += "stopOnError is false in the request; this program stops at the first failing statement"
        if (spec.allowCodeExecution) notes += "allowCodeExecution is not carried over"
        ctx["driverNote"] = driverNote(clean.url)

        // driver properties (JDBC targets): code-loading and secret-looking ones are left out and listed
        val omittedProps = ArrayList<String>()
        val props = ArrayList<Map<String, Any?>>()
        for (kv: KeyValue in spec.properties.filter { it.enabled }) {
            val k = resolve(kv.key, o); val v = resolve(kv.value, o)
            val code = SqlSafety.findings(resolvedUrl.ifEmpty { "jdbc:other:" }, mapOf(k to v)).any { it.kind == SqlSafety.Kind.CODE && it.reason.startsWith("driver property") }
            if (code || SqlMasking.isSecretName(k) || k.lowercase() in userKeys || kv.secret || placeholder.containsMatchIn(k) || placeholder.containsMatchIn(v)) omittedProps += k
            else props += mapOf("keyExpr" to lang.str(k), "valueExpr" to lang.str(v))
        }
        if (jdbc) {
            ctx["props"] = props; ctx["hasProps"] = props.isNotEmpty()
            if (omittedProps.isNotEmpty()) notes += "driver properties left out (they can load code, or look like credentials): ${omittedProps.joinToString(", ") { commentText(it, 40) }}"
        } else if (props.isNotEmpty() || omittedProps.isNotEmpty()) {
            notes += "not translated: driver properties ${(props.map { it["keyExpr"] }.size + omittedProps.size)} (JDBC specific)"
        }

        // --- statements
        val sqlText = resolve(spec.sql, o).replace("\r\n", "\n").replace('\r', '\n')
        if (placeholder.containsMatchIn(sqlText)) notes += "the SQL still contains {{variables}} that had no value; replace them"
        val flavor = SqlFlavor.ofUrl(resolvedUrl.ifEmpty { "jdbc:other:" })
        val statements = try { SqlScript.split(sqlText, flavor) } catch (e: SqlScriptException) { throw GenerationException(e.message ?: "cannot split the SQL") }
        if (statements.isEmpty()) throw GenerationException("the request has no SQL statement")
        val styleKey = "style-" + (if (hasDriver || jdbc) fam else "other")
        val style = topts[styleKey] ?: topts["style"] ?: "qmark"
        val params = spec.params.filter { it.enabled }.associateBy { it.name.trim().removePrefix(":").removePrefix("?") }
        val nullInline = topts["null-inline"] == "true"
        val escapeColon = topts["escape-colon"] == "true"
        val envParamNames = LinkedHashMap<String, String>()
        val join = topts["sql-join"] ?: " +\n    "
        val open = topts["sql-open"].orEmpty(); val close = topts["sql-close"].orEmpty()
        val missing = LinkedHashSet<String>()
        val stmts = statements.mapIndexed { idx, s ->
            val nullKeys = if (nullInline) s.bindings.filter { k -> (params[k]?.type?.let(::canonicalType)) == "null" }.toSet() else emptySet()
            val (text, bound) = convert(s, style, escapeColon, percent = topts["percent"] == "true" && s.bindings.isNotEmpty(), nullKeys = nullKeys)
            val kind = kindOf(s)
            val lines = text.split('\n')
            val joinNl = topts["sql-nl"] == "join"   // the line break is in the join text, never inside a literal
            val literalLines = lines.mapIndexed { i, l -> lang.str(if (i < lines.lastIndex && !joinNl) l + "\n" else l) }
            val sqlLiteral = if (lines.size > 1) open + literalLines.joinToString(join) + close else literalLines.single()
            val bindings = bound.map { b ->
                val p = params[b.key]
                if (p == null) missing += b.key
                val prm = p ?: SqlParam(name = b.key, type = "null")
                val lit = literal(lang, prm, resolve(prm.value, o), envParamNames)
                mapOf(
                    "name" to b.name, "nameLit" to lang.str(b.name), "index" to b.index, "key" to commentText(b.key, 40), "expr" to lit, "type" to canonicalType(prm.type),
                    "isNull" to (lit == lang.nullLit()),
                    "pInt" to (canonicalType(prm.type) in setOf("int", "long")), "pNum" to (canonicalType(prm.type) in setOf("int", "long", "decimal", "double")),
                    "pBool" to (canonicalType(prm.type) == "bool"), "pNull" to (canonicalType(prm.type) == "null"), "pLob" to (canonicalType(prm.type) == "bytes"),
                    "pStr" to (canonicalType(prm.type) !in setOf("int", "long", "decimal", "double", "bool", "bytes", "null")),
                    "sqlServerType" to sqlServerType(canonicalType(prm.type)), "decl" to "@${b.name} ${sqlServerType(canonicalType(prm.type))}", "isJson" to (canonicalType(prm.type) == "json"), "isPgJson" to (canonicalType(prm.type) == "json" && fam == "postgres"), "last" to false, "first" to (b.index == 1),
                )
            }
            val withLast = bindings.mapIndexed { i, m -> m + ("last" to (i == bindings.lastIndex)) }
            mapOf(
                "number" to idx + 1, "isQuery" to (kind == "query"), "isCall" to (kind == "call"), "isUpdate" to (kind != "query"), "isStatement" to true,
                "sqlLiteral" to sqlLiteral, "sqlText" to text, "lineNumber" to s.line,
                "sqlHex" to text.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) },
                "sqlLines" to lines.map { mapOf("text" to it) },
                "isBlock" to (s.firstKeyword in setOf("BEGIN", "DECLARE") || (s.firstKeyword == "CREATE" && s.words.any { it in setOf("PROCEDURE", "FUNCTION", "TRIGGER", "PACKAGE") })),
                "params" to withLast, "hasParams" to withLast.isNotEmpty(), "paramCount" to withLast.size,
                "first" to (idx == 0), "last" to (idx == statements.lastIndex),
                "multiLine" to (lines.size > 1),
            )
        }
        if (missing.isNotEmpty()) notes += "no value for parameter ${missing.joinToString(", ") { commentText(it, 40) }}: NULL is bound"
        val envParamList = ArrayList<Map<String, Any?>>()
        envParamNames.forEach { (n, why) ->
            if (n.startsWith("!")) notes += "parameter $why takes its value from a variable that is secret or has no value, and this client cannot read it from the environment: NULL is bound, edit the script"
            else { envVars.putIfAbsent(n, why); envParamList += mapOf("name" to n, "expr" to lang.env(n)) }
        }
        ctx["envParams"] = envParamList; ctx["hasEnvParams"] = envParamList.isNotEmpty()
        if (topts["client-commands"] == "true") {
            // a command-line client reads lines starting with a command character ('.', '\\', '@', '!', GO ...) as commands: only plain SQL statements may start a statement
            val ok = setOf("SELECT", "INSERT", "UPDATE", "DELETE", "MERGE", "WITH", "CREATE", "ALTER", "DROP", "TRUNCATE", "COMMENT", "GRANT", "REVOKE", "CALL", "EXEC", "EXECUTE",
                "BEGIN", "DECLARE", "EXPLAIN", "RENAME", "COMMIT", "ROLLBACK", "SAVEPOINT", "SHOW", "DESCRIBE", "DESC", "VALUES", "TABLE", "PRAGMA", "SET", "USE", "ANALYZE", "VACUUM", "REINDEX", "REPLACE", "LOCK", "START", "END", "ATTACH", "DETACH", "FLUSH", "OPTIMIZE")
            statements.forEach { st ->
                if (st.firstKeyword !in ok) throw GenerationException("statement ${st.index + 1} starts with '${commentText(st.text.take(20), 20)}', which the ${commentText(topts["language-name"] ?: "client", 20)} client could read as one of its own commands; use another target")
            }
        }
        if (topts["refuse-backslash"] == "true") {
            statements.forEach { st ->
                if (hasBareBackslash(st.prepared)) throw GenerationException("statement ${st.index + 1} has a backslash outside a string or comment, which psql would read as a meta-command; use another target")
            }
        }
        ctx["statements"] = stmts
        val types = stmts.flatMap { (it["params"] as List<*>).map { p -> (p as Map<*, *>)["type"] as String } }.toSet()
        ctx["usesDecimal"] = "decimal" in types; ctx["usesUuid"] = "uuid" in types; ctx["usesBytes"] = "bytes" in types; ctx["usesJson"] = "json" in types
        ctx["usesDate"] = "date" in types; ctx["usesTime"] = "time" in types; ctx["usesTimestamp"] = "timestamp" in types
        ctx["usesDateTime"] = types.any { it in setOf("date", "time", "timestamp") }
        ctx["usesEnvParam"] = envParamNames.isNotEmpty()
        ctx["namedParams"] = style in setOf("colon", "at", "pyformat")
        ctx["hasMultipleStatements"] = stmts.size > 1
        ctx["style"] = style
        ctx["heredoc"] = heredocTag(stmts.joinToString("\n") { it["sqlText"] as String } + "\n" + stmts.flatMap { (it["params"] as List<*>).map { p -> (p as Map<*, *>)["expr"].toString() } }.joinToString("\n"))

        // --- comments
        ctx["commentName"] = commentText(request.name)
        val docs = request.docs.orEmpty().lines().map { commentText(it) }.filter { it.isNotEmpty() }.take(12)
        ctx["docs"] = docs.map { mapOf("text" to it) }; ctx["hasDocs"] = docs.isNotEmpty()
        ctx["envVars"] = envVars.map { (k, v) -> mapOf("name" to k, "what" to v) }
        ctx["hasEnvVars"] = envVars.isNotEmpty()
        ctx["notes"] = notes.map { mapOf("text" to commentText(it, 300)) }; ctx["hasNotes"] = notes.isNotEmpty()
        ctx["lang"] = lang.language
        Escapers.install(ctx)
        return ctx
    }

    /** True when [t] has a `\\` outside quotes and comments (a conservative scan: anything unclear counts as outside). */
    private fun hasBareBackslash(t: String): Boolean {
        var i = 0
        while (i < t.length) {
            val c = t[i]
            when {
                c == '\'' || c == '"' -> { val e = t.indexOf(c, i + 1); i = if (e < 0) t.length else e + 1; if (i < t.length && t[i] == c) continue }
                t.startsWith("--", i) -> { val e = t.indexOf('\n', i); i = if (e < 0) t.length else e }
                t.startsWith("/*", i) -> { val e = t.indexOf("*/", i + 2); i = if (e < 0) t.length else e + 2 }
                c == '$' && Regex("^\\$[A-Za-z_]*\\$").find(t.substring(i))?.let { m -> val end = t.indexOf(m.value, i + m.value.length); i = if (end < 0) t.length else end + m.value.length; true } == true -> {}
                c == '\\' -> return true
                else -> i++
            }
        }
        return false
    }

    private fun heredocTag(content: String): String {
        val lines = content.lines().toSet()
        var tag = "LH_SQL"; var i = 1
        while (tag in lines) tag = "LH_SQL_${i++}"
        return tag
    }
}
