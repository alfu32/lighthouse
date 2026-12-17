package lh.model

import kotlinx.serialization.Serializable

/**
 * SQL request over JDBC (FR-SQL). [connection] is a JDBC URL or a `{{variable}}` that resolves to one; [user] and [password] are
 * normally `{{variables}}` or `{{kp:...}}` references and are never stored resolved. Empty [connection]/[user]/[password] fall back to
 * the variables `sql.url`/`sql.user`/`sql.password` (so a folder, collection or environment can supply them for every request below it).
 * Driver paths are deliberately NOT part of a request or collection: drivers are a user-level choice (Preferences, `--driver`, `LH_JDBC_DRIVERS`).
 */
@Serializable
data class SqlSpec(
    val connection: String = "",
    val user: String = "",
    val password: String = "",
    /** The script: one or more statements (see docs/sql.md for the splitting rules). */
    val sql: String = "",
    /** Bind values for `:name` and positional `?` placeholders. A positional parameter is named by its 1-based index (`1`, `2`, ...). */
    val params: List<SqlParam> = emptyList(),
    val maxRows: Int = 1000,
    val timeoutSeconds: Int = 30,
    val readOnly: Boolean = false,
    /** `autocommit` (default), `commit` (one transaction, committed at the end) or `rollback` (one transaction, always rolled back). */
    val transaction: String = "autocommit",
    val fetchSize: Int? = null,
    /** Stop at the first failing statement (default); otherwise continue and report every error. */
    val stopOnError: Boolean = true,
    val schema: String? = null,
    val catalog: String? = null,
    /** Extra driver connection properties (not logged when their name looks secret). */
    val properties: List<KeyValue> = emptyList(),
    /** Allows database features that can run code in this app (H2 INIT/CREATE ALIAS, driver class-name properties, SQLite load_extension). Needs a trusted collection as well. */
    val allowCodeExecution: Boolean = false,
) : ProtocolSpec

/** A bind value. [type]: string, int, long, decimal, bool, date, time, timestamp, null, bytes (base64), json. */
@Serializable
data class SqlParam(
    val name: String,
    val type: String = "string",
    val value: String = "",
    val enabled: Boolean = true,
)
