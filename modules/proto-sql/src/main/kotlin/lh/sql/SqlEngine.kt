package lh.sql

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withTimeoutOrNull
import lh.exec.Capability
import lh.exec.Exchange
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ReceivedHead
import lh.exec.ResolvedRequest
import lh.exec.SentRequest
import lh.exec.Timings

/** Carried as [ExecEvent.Failed.cause] when no response document exists (driver missing, connection refused, ...): the structured error and what was sent. */
class SqlFailure(val error: SqlError, val result: SqlResult) : RuntimeException(error.message)

/**
 * `sql` protocol engine (FR-SQL). Registered via ServiceLoader.
 *
 * ExecEvent mapping (stable contract for the runner/GUI/reporters):
 *  - `Started`, `Log("info", "sql: connected ...")`, `Sent(bytes of the statements)`.
 *  - `Response`: status 200 (all statements ran) or 500 (a statement failed; `statusText` "SQL error"), header `lh-sql: 1`, body = [SqlResult] JSON,
 *    one [Exchange] whose request is `SQL <masked url>` with the prepared statements and their bound values as body (masked by the runner).
 *  - `Log("info", "sql: <summary>")` (no row data), `Log("warn", ...)` per driver warning.
 *  - failures before any statement ran (script error, readOnly guard, no driver, connection error, cancelled while connecting) are `Failed` with an [SqlFailure] cause.
 */
class SqlEngine : ProtocolEngine {
    override val id: String = "sql"
    override val capabilities: Set<Capability> = setOf(Capability.SCRIPT_HOOKS, Capability.MOCKABLE)

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
        emit(ExecEvent.Started(request.request.name))
        val spec = request.request.sql
        if (spec == null) { emit(ExecEvent.Failed("Request '${request.request.name}' has no sql section")); return@flow }
        val vars = request.variables
        val run = SqlRun(
            spec, spec.connection.ifBlank { vars["sql.url"].orEmpty() }, spec.user.ifBlank { vars["sql.user"].orEmpty() }, spec.password.ifBlank { vars["sql.password"].orEmpty() },
            safety = SqlSafety.Context(request.sqlTrusted, spec.allowCodeExecution, request.collectionDir?.let { java.nio.file.Path.of(it) }),
        )
        val sentText = StringBuilder()
        val ctl = SqlControl()
        val deferred = scope.async { SqlExecutor.run(run, ctl, sentText) }
        val limitMs = if (spec.timeoutSeconds > 0) spec.timeoutSeconds * 1000L + 2000L else Long.MAX_VALUE
        val result: SqlResult = try {
            withTimeoutOrNull(limitMs) { deferred.await() } ?: run {
                ctl.cancel(timedOut = true)
                withTimeoutOrNull(5000) { deferred.await() }
                    ?: SqlResult(ok = false, error = SqlError("timed out after ${spec.timeoutSeconds} s (the driver did not stop; the connection was abandoned)", category = "timeout"))
            }
        } catch (e: CancellationException) { ctl.cancel(); throw e }

        val secrets = listOf(run.password)
        val maskedUrl = SqlMasking.maskText(SqlMasking.stripUrl(run.url), secrets)
        val exchange = Exchange(1, SentRequest("SQL", maskedUrl, "JDBC", emptyList(), sentText.toString().toByteArray(Charsets.UTF_8), sentText.length.toLong()))
        val err = result.error
        if (err != null && result.statements.isEmpty()) {
            emit(ExecEvent.Failed("sql: ${err.message}", SqlFailure(err, result), exchanges = listOf(exchange.copy(error = err.message))))
            return@flow
        }
        result.connection?.let { c -> emit(ExecEvent.Log("info", "sql: connected to ${c.product} ${c.productVersion} via ${c.driver} ${c.driverVersion}")) }
        emit(ExecEvent.Sent(sentText.length.toLong()))
        result.statements.flatMap { it.warnings }.forEach { emit(ExecEvent.Log("warn", "sql: $it")) }
        val rows = result.resultSets.sumOf { it.rows.size }
        emit(ExecEvent.Log("info", "sql: ${result.statements.count { it.ok }}/${result.statements.size} statement(s) ok, $rows row(s) in ${result.resultSets.size} result set(s)" +
            (result.updateCount?.let { ", $it row(s) affected" } ?: "") + ", ${result.timings.totalMs} ms" + (if (result.resultSets.any { it.truncated }) " (truncated at maxRows)" else "")))
        val body = result.toJson().toByteArray(Charsets.UTF_8)
        val status = if (result.ok) 200 else 500
        val head = ReceivedHead("JDBC", status, if (result.ok) "OK" else "SQL error", emptyList())
        emit(ExecEvent.Response(HttpResponse(
            status, if (result.ok) "OK" else "SQL error",
            listOf("content-type" to "application/json", "lh-sql" to "1", "lh-sql-rows" to rows.toString()),
            body, Timings(connectMs = result.timings.connectMs, ttfbMs = result.timings.connectMs + result.timings.executeMs, totalMs = result.timings.totalMs),
            exchanges = listOf(exchange.copy(response = head)),
        )))
        emit(ExecEvent.Completed)
    }

    private companion object {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
