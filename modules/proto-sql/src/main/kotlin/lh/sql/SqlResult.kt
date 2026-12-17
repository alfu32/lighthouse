package lh.sql

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/** The JSON document an SQL request delivers as its response body (and scripts read as `lh.response.json()`, see docs/sql.md). */
@Serializable
data class SqlResult(
    val ok: Boolean = true,
    val connection: SqlConnectionInfo? = null,
    val timings: SqlTimings = SqlTimings(),
    /** Update count of the last statement that had one, null if none did. */
    val updateCount: Long? = null,
    val resultSets: List<SqlResultSet> = emptyList(),
    val statements: List<SqlStatementResult> = emptyList(),
    val error: SqlError? = null,
    /** Transaction mode that was applied (`autocommit`, `commit`, `rollback`) and its outcome. */
    val transaction: String = "autocommit",
) {
    fun toJson(): String = JSON.encodeToString(serializer(), this)

    companion object {
        val JSON = Json { encodeDefaults = true; explicitNulls = true }
        fun parse(text: String): SqlResult = Json { ignoreUnknownKeys = true }.decodeFromString(serializer(), text)
    }
}

@Serializable
data class SqlConnectionInfo(
    val product: String = "", val productVersion: String = "", val driver: String = "", val driverVersion: String = "",
    /** The JDBC URL with credentials removed. */
    val url: String = "", val user: String = "", val catalog: String? = null, val schema: String? = null,
)

@Serializable
data class SqlTimings(val connectMs: Long = 0, val executeMs: Long = 0, val fetchMs: Long = 0, val totalMs: Long = 0)

@Serializable
data class SqlColumn(
    val label: String,
    /** Driver type name (`VARCHAR`, `int4`, ...). */
    val type: String,
    /** Coarse family: text, number, bool, date, time, timestamp, binary, json, array, uuid, other. */
    val kind: String,
    val nullable: Boolean? = null,
)

@Serializable
data class SqlResultSet(
    /** Index of the statement that produced it. */
    val statement: Int,
    val columns: List<SqlColumn>,
    /** Rows as JSON arrays parallel to [columns]; SQL NULL is JSON null. Binary cells are base64 strings (kind `binary`). */
    val rows: List<List<JsonElement>>,
    val truncated: Boolean = false,
    /** Cells whose value was cut at the size cap (long CLOB/BLOB values). */
    val truncatedCells: Int = 0,
)

@Serializable
data class SqlStatementResult(
    val index: Int,
    /** `query`, `update`, `ddl`, `call` or `other`. */
    val kind: String,
    val sql: String,
    val line: Int = 1,
    val ok: Boolean = true,
    val updateCount: Long? = null,
    val resultSets: Int = 0,
    val elapsedMs: Long = 0,
    val warnings: List<String> = emptyList(),
    val generatedKeys: SqlResultSet? = null,
    val error: SqlError? = null,
    val skipped: Boolean = false,
)

@Serializable
data class SqlError(
    val message: String,
    val sqlState: String? = null,
    val code: Int? = null,
    /** 0-based index of the failing statement, -1 for connection/setup errors. */
    val statement: Int = -1,
    /** 1-based line within the script when known. */
    val line: Int? = null,
    /** 1-based character offset within the statement when the driver reports one. */
    val position: Int? = null,
    /** `connect`, `driver`, `auth`, `network`, `tls`, `timeout`, `cancelled`, `guard`, `script`, `statement`. */
    val category: String = "statement",
)
