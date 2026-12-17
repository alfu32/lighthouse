package lh.sql

import kotlinx.serialization.json.JsonElement
import lh.model.SqlSpec
import java.math.BigDecimal
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.SQLTimeoutException
import java.sql.Statement
import java.sql.Types
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.util.Base64
import java.util.Properties

/** Lets another thread cancel a running [SqlExecutor.run]: cancels the statement in flight and closes the connection. */
class SqlControl {
    @Volatile var cancelled = false
    @Volatile var timedOut = false
    @Volatile internal var statement: Statement? = null
    @Volatile internal var connection: Connection? = null

    fun cancel(timedOut: Boolean = false) {
        this.timedOut = this.timedOut || timedOut
        cancelled = true
        runCatching { statement?.cancel() }
        val c = connection
        if (c != null) Thread({ runCatching { c.close() } }, "lh-sql-cancel").apply { isDaemon = true }.start()
    }
}

/** The effective, interpolated inputs of one SQL run. */
data class SqlRun(
    val spec: SqlSpec,
    /** Resolved JDBC URL, user and password (already substituted). */
    val url: String, val user: String, val password: String,
    /** Extra text to mask in every message (resolved secrets of the request). */
    val secrets: List<String> = emptyList(),
    /** Safety context ([SqlSafety]); the default is the permissive scratch one so library callers and tests keep working, the engine passes the real values. */
    val safety: SqlSafety.Context = SqlSafety.Context(trusted = true, allowCode = false),
)

/** The statements as prepared, with bound parameter values (passwords masked): what the "Sent" tab shows. */
data class SqlSentText(val text: String)

/**
 * Runs a script on one connection: connect, execute each statement in order, collect results, close. Blocking; call it off the UI thread.
 * Never concatenates values into SQL: parameters go through [PreparedStatement].
 */
object SqlExecutor {
    private val WRITE_WORDS = setOf("INSERT", "UPDATE", "DELETE", "MERGE", "DROP", "ALTER", "CREATE", "TRUNCATE", "GRANT", "REVOKE", "CALL", "EXEC", "EXECUTE", "REPLACE", "UPSERT", "ATTACH", "DETACH", "VACUUM", "REINDEX", "COPY", "LOAD", "RENAME", "COMMENT", "LOCK", "SET")
    private val READ_FIRST = setOf("SELECT", "WITH", "SHOW", "EXPLAIN", "DESCRIBE", "DESC", "VALUES", "PRAGMA", "TABLE")

    /** Why [st] may not run on a read-only request, or null when it may. A guard against mistakes, not a security boundary. */
    fun readOnlyViolation(st: SqlStatement): String? {
        val first = st.firstKeyword
        if (first !in READ_FIRST) return "read-only: statements must start with SELECT, WITH, SHOW, EXPLAIN, DESCRIBE, VALUES or PRAGMA, got ${first.ifEmpty { "(nothing)" }}"
        val rest = st.words.drop(1)
        if (first == "PRAGMA" && st.text.contains('=')) return "read-only: PRAGMA with '=' changes a setting"
        if (first == "SELECT" && "INTO" in rest) return "read-only: SELECT ... INTO writes data"
        if (first == "WITH" || first == "EXPLAIN") rest.firstOrNull { it in WRITE_WORDS && it != "SET" && it != "COMMENT" && it != "REPLACE" }?.let { return "read-only: ${first} contains $it" }
        if (first == "SHOW" || first == "DESCRIBE" || first == "DESC") return null
        return null
    }

    fun run(r: SqlRun, ctl: SqlControl = SqlControl(), sent: StringBuilder? = null): SqlResult {
        val t0 = System.nanoTime()
        val spec = r.spec
        val secrets = (r.secrets + r.password + SqlMasking.secretsInUrl(r.url)).filter { it.isNotEmpty() }.distinct()
        fun mask(s: String?) = s?.let { SqlMasking.maskText(it, secrets) } ?: ""
        fun fail(cat: String, msg: String, stmt: Int = -1, line: Int? = null, code: Int? = null, state: String? = null, position: Int? = null, partial: SqlResult? = null) =
            (partial ?: SqlResult()).copy(ok = false, error = SqlError(mask(msg), state, code, stmt, line, position, cat),
                timings = (partial?.timings ?: SqlTimings()).copy(totalMs = ms(t0)))

        val url = r.url.trim()
        if (url.isEmpty()) return fail("script", "no connection: set the connection field (a JDBC URL or a {{variable}} holding one), the Database tab of the folder or collection, or the variable sql.url")
        if (!url.startsWith("jdbc:", ignoreCase = true)) return fail("script", "the connection is not a JDBC URL (it must start with jdbc:): ${SqlMasking.maskUrl(url).take(80)}")
        val flavor = SqlFlavor.ofUrl(url)
        val statements = try { SqlScript.split(spec.sql, flavor) } catch (e: SqlScriptException) { return fail("script", e.message ?: "cannot split the SQL") }
        if (statements.isEmpty()) return fail("script", "the SQL is empty")
        val max = spec.rowLimit.coerceAtLeast(0)

        val values = spec.params.filter { it.enabled }.associateBy { it.name.trim().removePrefix(":").removePrefix("?") }
        for (s in statements) for (b in s.bindings) if (b !in values) return fail("script", if (b.first().isDigit()) "no value for positional parameter ?$b (add row '$b' in Parameters)" else "no value for parameter :$b (add it in Parameters)", s.index, s.line)
        if (spec.isReadOnly) for (s in statements) readOnlyViolation(s)?.let { return fail("guard", it, s.index, s.line) }
        val mode = spec.txMode.lowercase().let { if (it in setOf("commit", "rollback")) it else "autocommit" }

        if (sent != null) statements.forEach { s -> sent.append(describeSent(s, values, secrets)) }

        val props = Properties()
        if (r.user.isNotEmpty()) props["user"] = r.user
        if (r.password.isNotEmpty()) props["password"] = r.password
        spec.properties.filter { it.enabled && it.key.isNotBlank() }.forEach { props[it.key] = it.value }

        SqlSafety.verdict(SqlSafety.findings(url, props.stringPropertyNames().associateWith { "" }, statements, r.safety.collectionDir), r.safety.copy(allowCode = spec.allowCodeExecution))
            ?.let { return fail("trust", it) }

        val tc0 = System.nanoTime()
        val conn: Connection = try {
            SqlDrivers.connect(url, props).also { ctl.connection = it }
        } catch (e: SqlNoDriverException) { return fail("driver", e.message ?: "no driver")
        } catch (e: SQLException) { return fail(classifyConnect(e), connectMessage(e, url)); 
        } catch (e: Throwable) { return fail("connect", "cannot connect: ${e.message ?: e::class.simpleName}") }
        val connectMs = ms(tc0)
        if (ctl.cancelled) { runCatching { conn.close() }; return fail(if (ctl.timedOut) "timeout" else "cancelled", if (ctl.timedOut) "timed out after ${spec.timeout} s" else "cancelled") }

        val info = try {
            val md = conn.metaData
            SqlConnectionInfo(md.databaseProductName.orEmpty(), md.databaseProductVersion.orEmpty().lines().first(), md.driverName.orEmpty(), md.driverVersion.orEmpty(), SqlMasking.stripUrl(url), r.user,
                runCatching { conn.catalog }.getOrNull(), runCatching { conn.schema }.getOrNull())
        } catch (e: Exception) { SqlConnectionInfo(url = SqlMasking.stripUrl(url), user = r.user) }

        val resultSets = ArrayList<SqlResultSet>()
        val results = ArrayList<SqlStatementResult>()
        var updateCount: Long? = null
        var firstError: SqlError? = null
        var executeNs = 0L; var fetchNs = 0L
        var txOutcome = mode
        try {
            spec.catalog?.takeIf { it.isNotBlank() }?.let { runCatching { conn.catalog = it } }
            spec.schema?.takeIf { it.isNotBlank() }?.let { runCatching { conn.schema = it } }
            if (spec.isReadOnly) runCatching { conn.isReadOnly = true }
            if (mode != "autocommit") conn.autoCommit = false

            loop@ for (s in statements) {
                if (ctl.cancelled) break
                val started = System.nanoTime()
                val warnings = ArrayList<String>()
                var stUpdate: Long? = null; var rsCount = 0; var keys: SqlResultSet? = null
                try {
                    val wantKeys = s.firstKeyword == "INSERT" && !spec.isReadOnly
                    val ps: PreparedStatement = if (wantKeys) try { conn.prepareStatement(s.prepared, Statement.RETURN_GENERATED_KEYS) } catch (e: SQLException) { conn.prepareStatement(s.prepared) } else conn.prepareStatement(s.prepared)
                    ctl.statement = ps
                    ps.use { st ->
                        if (spec.timeout > 0) runCatching { st.queryTimeout = spec.timeout }
                        runCatching { st.maxRows = if (max > 0) max + 1 else 0 }
                        spec.fetchSize?.takeIf { it > 0 }?.let { fs -> runCatching { st.fetchSize = fs } }
                        s.bindings.forEachIndexed { i, key -> bind(st, i + 1, values.getValue(key), flavor) }
                        val te = System.nanoTime()
                        var hasRs = st.execute()
                        executeNs += System.nanoTime() - te
                        if (wantKeys && !hasRs) keys = runCatching { st.generatedKeys.use { readResultSet(it, s.index, 100) } }.getOrNull()?.takeIf { it.rows.isNotEmpty() }
                        while (true) {
                            if (hasRs) {
                                val tf = System.nanoTime()
                                st.resultSet.use { rs -> resultSets += readResultSet(rs, s.index, max); rsCount++; collect(rs.warnings, warnings) }
                                fetchNs += System.nanoTime() - tf
                            } else {
                                val uc = st.largeUpdateCountSafe()
                                if (uc < 0) break
                                stUpdate = (stUpdate ?: 0) + uc; updateCount = (updateCount ?: 0) + uc
                            }
                            hasRs = st.moreResults()
                            if (!hasRs && st.largeUpdateCountSafe() < 0) break
                        }
                        collect(st.warnings, warnings)
                    }
                    ctl.statement = null
                    results += SqlStatementResult(s.index, kindOf(s, rsCount, stUpdate), s.text, s.line, true, stUpdate, rsCount, ms(started), warnings.map(::mask), keys)
                } catch (e: SQLException) {
                    ctl.statement = null
                    val err = describe(e, s, ctl, spec, secrets)
                    if (firstError == null) firstError = err
                    results += SqlStatementResult(s.index, kindOf(s, rsCount, stUpdate), s.text, s.line, false, stUpdate, rsCount, ms(started), warnings.map(::mask), null, err)
                    if (spec.stopsOnError || ctl.cancelled) {
                        statements.drop(s.index + 1).forEach { n -> results += SqlStatementResult(n.index, kindOf(n, 0, null), n.text, n.line, ok = false, skipped = true) }
                        break@loop
                    }
                    if (mode != "autocommit") runCatching { /* PostgreSQL aborts the transaction on error: a rollback to continue is the user's call */ }
                }
            }
            val hadError = firstError != null
            when {
                mode == "rollback" || (mode == "commit" && (hadError || ctl.cancelled)) -> { runCatching { conn.rollback() }; txOutcome = if (mode == "commit") "rolled back (error)" else "rolled back" }
                mode == "commit" -> { conn.commit(); txOutcome = "committed" }
                else -> txOutcome = "autocommit"
            }
        } catch (e: SQLException) {
            val err = describe(e, null, ctl, spec, secrets)
            if (firstError == null) firstError = err
        } finally {
            ctl.statement = null
            runCatching { if (mode != "autocommit") conn.rollback() }
            runCatching { conn.close() }
            ctl.connection = null
        }
        if (ctl.cancelled && firstError == null) firstError = SqlError(if (ctl.timedOut) "timed out after ${spec.timeout} s" else "cancelled", category = if (ctl.timedOut) "timeout" else "cancelled")
        return SqlResult(
            ok = firstError == null, connection = info.copy(url = info.url),
            timings = SqlTimings(connectMs, executeNs / 1_000_000, fetchNs / 1_000_000, ms(t0)),
            updateCount = updateCount, resultSets = resultSets, statements = results, error = firstError, transaction = txOutcome,
        )
    }

    private fun Statement.largeUpdateCountSafe(): Long = try { largeUpdateCount } catch (e: Throwable) { updateCount.toLong() }
    private fun Statement.moreResults(): Boolean = getMoreResults()

    private fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000

    private fun collect(w: java.sql.SQLWarning?, into: MutableList<String>) {
        var x = w; var n = 0
        while (x != null && n++ < 50) { into += (x.sqlState?.let { "[$it] " }.orEmpty()) + x.message; x = x.nextWarning }
    }

    private fun kindOf(s: SqlStatement, rs: Int, update: Long?): String = when {
        rs > 0 -> "query"
        s.firstKeyword in setOf("CREATE", "ALTER", "DROP", "TRUNCATE", "COMMENT", "RENAME") -> "ddl"
        s.firstKeyword in setOf("CALL", "EXEC", "EXECUTE") -> "call"
        update != null || s.firstKeyword in setOf("INSERT", "UPDATE", "DELETE", "MERGE", "REPLACE", "UPSERT") -> "update"
        else -> "other"
    }

    private fun readResultSet(rs: ResultSet, statement: Int, max: Int): SqlResultSet {
        val md = rs.metaData
        val n = md.columnCount
        val types = IntArray(n) { md.getColumnType(it + 1) }
        val cols = (1..n).map { i ->
            val tn = md.getColumnTypeName(i).orEmpty()
            SqlColumn(md.getColumnLabel(i).orEmpty().ifEmpty { md.getColumnName(i).orEmpty() }, tn.ifEmpty { jdbcName(types[i - 1]) }, SqlValues.kindOf(types[i - 1], tn),
                when (md.isNullable(i)) { java.sql.ResultSetMetaData.columnNoNulls -> false; java.sql.ResultSetMetaData.columnNullable -> true; else -> null })
        }
        val rows = ArrayList<List<JsonElement>>()
        var truncated = false
        val cut = IntArray(1)
        while (rs.next()) {
            if (max > 0 && rows.size >= max) { truncated = true; break }
            rows += (1..n).map { i -> try { SqlValues.read(rs, i, cols[i - 1], types[i - 1], cut) } catch (e: SQLException) { kotlinx.serialization.json.JsonPrimitive("<unreadable: ${e.message}>") } }
        }
        return SqlResultSet(statement, cols, rows, truncated, cut[0])
    }

    private fun jdbcName(t: Int): String = Types::class.java.fields.firstOrNull { runCatching { it.getInt(null) == t }.getOrDefault(false) }?.name ?: "OTHER"

    // ---- parameters ------------------------------------------------------------------------------------------------

    private fun bind(ps: PreparedStatement, i: Int, p: lh.model.SqlParam, flavor: SqlFlavor) {
        val v = p.value
        try {
            when (p.type.lowercase().ifEmpty { "string" }) {
                "string", "text", "varchar" -> ps.setString(i, v)
                "int", "integer" -> ps.setInt(i, v.trim().toInt())
                "long", "bigint" -> ps.setLong(i, v.trim().toLong())
                "decimal", "numeric", "number" -> ps.setBigDecimal(i, BigDecimal(v.trim()))
                "bool", "boolean" -> ps.setBoolean(i, parseBool(v))
                "date" -> ps.setDate(i, java.sql.Date.valueOf(LocalDate.parse(v.trim())))
                "time" -> ps.setTime(i, java.sql.Time.valueOf(LocalTime.parse(v.trim())))
                "timestamp", "datetime" -> ps.setTimestamp(i, parseTimestamp(v.trim()))
                "null" -> try { ps.setNull(i, Types.NULL) } catch (e: SQLException) { ps.setNull(i, Types.VARCHAR) }
                "bytes", "binary", "blob" -> ps.setBytes(i, Base64.getDecoder().decode(v.trim()))
                "json", "jsonb" -> if (flavor == SqlFlavor.POSTGRES) ps.setObject(i, v, Types.OTHER) else ps.setString(i, v)
                else -> throw ParamError("unknown parameter type '${p.type}' (string, int, long, decimal, bool, date, time, timestamp, null, bytes, json)")
            }
        } catch (e: ParamError) { throw SQLException("parameter ${p.name}: ${e.message}", "22023")
        } catch (e: NumberFormatException) { throw SQLException("parameter ${p.name}: '${v.take(40)}' is not a valid ${p.type}", "22018")
        } catch (e: java.time.format.DateTimeParseException) { throw SQLException("parameter ${p.name}: '${v.take(40)}' is not a valid ${p.type} (ISO-8601, e.g. 2024-05-17 / 13:45:00 / 2024-05-17T13:45:00)", "22007")
        } catch (e: IllegalArgumentException) { throw SQLException("parameter ${p.name}: '${v.take(20)}...' is not valid ${p.type}: ${e.message}", "22018") }
    }

    private class ParamError(m: String) : Exception(m)

    private fun parseBool(v: String): Boolean = when (v.trim().lowercase()) {
        "true", "1", "yes", "y", "t", "on" -> true
        "false", "0", "no", "n", "f", "off" -> false
        else -> throw ParamError("'$v' is not a boolean (true/false)")
    }

    private fun parseTimestamp(v: String): java.sql.Timestamp = try {
        java.sql.Timestamp.valueOf(LocalDateTime.parse(v))
    } catch (e: java.time.format.DateTimeParseException) {
        try { java.sql.Timestamp.from(OffsetDateTime.parse(v).toInstant()) } catch (e2: java.time.format.DateTimeParseException) { java.sql.Timestamp.valueOf(LocalDate.parse(v).atStartOfDay()) }
    }

    /** The statement as prepared with every bound value: `-- statement 1 (line 1)`, the SQL, then `-- ?1 :name (type) = value`. */
    fun describeSent(s: SqlStatement, values: Map<String, lh.model.SqlParam>, secrets: List<String>): String = buildString {
        append("-- statement ${s.index + 1} (line ${s.line})\n").append(SqlMasking.maskText(s.prepared, secrets)).append(";\n")
        s.bindings.forEachIndexed { i, key ->
            val p = values[key]
            val shown = if (p == null) "<missing>" else if (p.type.equals("bytes", true)) "<${p.value.length * 3 / 4} bytes>" else SqlMasking.maskText(p.value, secrets).let { if (it.length > 200) it.take(200) + "..." else it }
            val name = if (key.first().isDigit()) "?$key" else ":$key"
            append("-- ?${i + 1} $name (${p?.type ?: "?"}) = ").append(if (p?.type.equals("string", true) || p?.type.equals("json", true)) "'$shown'" else shown).append('\n')
        }
        append('\n')
    }

    // ---- errors ---------------------------------------------------------------------------------------------------

    private val pgPosition = Regex("""Position: (\d+)""")
    private val h2Marker = Regex("""(?s)"(.*?)\[\*]""")
    private val mysqlLine = Regex("""at line (\d+)""")

    fun describe(e: SQLException, s: SqlStatement?, ctl: SqlControl?, spec: SqlSpec?, secrets: List<String>): SqlError {
        val msg = SqlMasking.maskText(e.message.orEmpty().trim(), secrets)
        val cat = when {
            e is SQLTimeoutException || ctl?.timedOut == true -> "timeout"
            ctl?.cancelled == true -> "cancelled"
            else -> "statement"
        }
        var pos: Int? = null; var line: Int? = s?.line
        if (s != null) {
            pgPosition.find(msg)?.let { pos = it.groupValues[1].toIntOrNull() }
            if (pos == null) h2Marker.find(msg)?.let { m -> val before = m.groupValues[1]; val t = s.text; if (t.isNotEmpty() && before.length <= t.length + 8) pos = before.length + 1 }
            val p = pos
            if (p != null && p - 1 <= s.prepared.length) line = s.line + s.prepared.take((p - 1).coerceAtLeast(0)).count { it == '\n' }
            else mysqlLine.find(msg)?.let { line = s.line + it.groupValues[1].toInt() - 1 }
        }
        val text = when (cat) { "timeout" -> "timed out after ${spec?.timeout ?: 0} s: $msg"; "cancelled" -> "cancelled"; else -> msg }
        return SqlError(text, e.sqlState, e.errorCode.takeIf { it != 0 || e.sqlState == null }, s?.index ?: -1, line, pos, cat)
    }

    private fun rootCause(t: Throwable): Throwable { var c = t; var n = 0; while (c.cause != null && c.cause !== c && n++ < 12) c = c.cause!!; return c }

    fun classifyConnect(e: SQLException): String {
        val root = rootCause(e)
        val all = generateSequence<Throwable>(e) { it.cause?.takeIf { c -> c !== it } }.take(12).toList()
        val m = (e.message.orEmpty() + " " + root.message.orEmpty()).lowercase()
        return when {
            all.any { it is javax.net.ssl.SSLException || it is java.security.cert.CertificateException || it is java.security.cert.CertPathValidatorException } || "ssl" in m && ("handshake" in m || "certificate" in m) || "pkix" in m -> "tls"
            e.sqlState?.startsWith("28") == true || "authentication failed" in m || "access denied" in m || "login failed" in m || "wrong user name or password" in m || "invalid username/password" in m || "password" in m && "incorrect" in m || "not authorized" in m -> "auth"
            root is java.net.UnknownHostException || root is java.net.ConnectException || root is java.net.SocketTimeoutException || root is java.net.NoRouteToHostException || all.any { it is java.net.SocketException } || e.sqlState?.startsWith("08") == true || "connection refused" in m || "timed out" in m -> "network"
            else -> "connect"
        }
    }

    fun connectMessage(e: SQLException, url: String): String {
        val root = rootCause(e)
        val host = SqlDialects.parse(url)?.host?.ifEmpty { null }
        val port = SqlDialects.parse(url)?.port?.ifEmpty { null }
        val where = listOfNotNull(host, port).joinToString(":").ifEmpty { "the server" }
        val raw = e.message.orEmpty().lineSequence().first().take(300)
        return when (classifyConnect(e)) {
            "auth" -> "authentication failed: the server rejected the user or password ($raw)"
            "tls" -> "TLS handshake with $where failed ($raw). Set the TLS options in the URL (for example sslmode, encrypt, trustServerCertificate); Lighthouse's own TLS trust settings are not applied to JDBC connections."
            "network" -> when (root) {
                is java.net.UnknownHostException -> "host not found: ${root.message ?: where} (check the host name)"
                is java.net.ConnectException -> "connection refused by $where: is the server running and the port right? ($raw)"
                is java.net.SocketTimeoutException -> "timed out connecting to $where ($raw)"
                else -> "cannot reach $where: $raw"
            }
            else -> "cannot connect: $raw"
        }
    }
}
