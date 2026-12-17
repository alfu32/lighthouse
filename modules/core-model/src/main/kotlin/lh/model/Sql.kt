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
    /**
     * The options below are nullable: null means "not set on this request", so the nearest collection or folder default
     * ([SqlDefaults]) applies, and the built-in default (see [DEFAULT_MAX_ROWS] ...) after that. A value written in the file is an explicit choice,
     * even when it equals the built-in default. Read them through [rowLimit], [timeout], [isReadOnly], [txMode] and [stopsOnError].
     */
    val maxRows: Int? = null,
    val timeoutSeconds: Int? = null,
    val readOnly: Boolean? = null,
    /** `autocommit` (default), `commit` (one transaction, committed at the end) or `rollback` (one transaction, always rolled back). */
    val transaction: String? = null,
    val fetchSize: Int? = null,
    /** Stop at the first failing statement (default); otherwise continue and report every error. */
    val stopOnError: Boolean? = null,
    val schema: String? = null,
    val catalog: String? = null,
    /** Extra driver connection properties (not logged when their name looks secret). */
    val properties: List<KeyValue> = emptyList(),
    /** Allows database features that can run code in this app (H2 INIT/CREATE ALIAS, driver class-name properties, SQLite load_extension). Needs a trusted collection as well. */
    val allowCodeExecution: Boolean = false,
) : ProtocolSpec {
    val rowLimit: Int get() = maxRows ?: DEFAULT_MAX_ROWS
    val timeout: Int get() = timeoutSeconds ?: DEFAULT_TIMEOUT_SECONDS
    val isReadOnly: Boolean get() = readOnly ?: false
    val txMode: String get() = transaction ?: DEFAULT_TRANSACTION
    val stopsOnError: Boolean get() = stopOnError ?: true

    companion object {
        const val DEFAULT_MAX_ROWS = 1000
        const val DEFAULT_TIMEOUT_SECONDS = 30
        const val DEFAULT_TRANSACTION = "autocommit"
    }
}

/**
 * Connection and option defaults a collection (`lighthouse.yaml`) or a folder (`_folder.yaml`) supplies to the SQL requests below it
 * (key `sql:`). Each field is optional and resolves independently, nearest level first (request, innermost folder ... collection).
 * [connection], [user] and [password] are normally `{{variables}}`; a literal password is allowed but saved in the file, as in a request.
 * NOT inheritable: `allowCodeExecution`, the statements and the parameters (they stay per request).
 */
@Serializable
data class SqlDefaults(
    val connection: String = "",
    val user: String = "",
    val password: String = "",
    val maxRows: Int? = null,
    val timeoutSeconds: Int? = null,
    val readOnly: Boolean? = null,
    val transaction: String? = null,
    val fetchSize: Int? = null,
    val stopOnError: Boolean? = null,
    val schema: String? = null,
    val catalog: String? = null,
    val properties: List<KeyValue> = emptyList(),
) {
    /** True when nothing is set (such a block is not written). */
    val isEmpty: Boolean get() = this == SqlDefaults()
}

/** A bind value. [type]: string, int, long, decimal, bool, date, time, timestamp, null, bytes (base64), json. */
@Serializable
data class SqlParam(
    val name: String,
    val type: String = "string",
    val value: String = "",
    val enabled: Boolean = true,
)
