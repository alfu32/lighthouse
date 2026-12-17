package lh.storage

import lh.model.KeyValue
import lh.model.Request
import lh.model.SqlDefaults
import lh.model.SqlSpec

/** Where an effective SQL value comes from. [label] reads like "the request", "folder Orders" or "the collection". */
data class SqlOrigin(val kind: Kind, val path: String = "", val name: String = "") {
    enum class Kind { REQUEST, FOLDER, COLLECTION, NONE }

    val inherited: Boolean get() = kind == Kind.FOLDER || kind == Kind.COLLECTION
    val label: String
        get() = when (kind) {
            Kind.REQUEST -> "this request"
            Kind.FOLDER -> "folder ${name.ifBlank { path.substringAfterLast('/') }}"
            Kind.COLLECTION -> "the collection"
            Kind.NONE -> "nothing set"
        }

    companion object {
        val REQUEST = SqlOrigin(Kind.REQUEST)
        val COLLECTION = SqlOrigin(Kind.COLLECTION)
        val NONE = SqlOrigin(Kind.NONE)
        fun folder(path: String, name: String = "") = SqlOrigin(Kind.FOLDER, path, name)
    }
}

/** One level of the chain: the collection or a folder, with its defaults (null when it has none). */
data class SqlLevel(val origin: SqlOrigin, val defaults: SqlDefaults?)

/** The fields that resolve independently. */
enum class SqlField { CONNECTION, USER, PASSWORD, MAX_ROWS, TIMEOUT, READ_ONLY, TRANSACTION, FETCH_SIZE, STOP_ON_ERROR, SCHEMA, CATALOG }

/**
 * [spec] is the request's [SqlSpec] with every inherited value filled in (nothing is resolved: `{{variables}}` are still there, to be
 * expanded in the REQUEST's variable scope). [origins] says for each field where its value came from ([SqlOrigin.NONE]: not set anywhere,
 * the built-in default applies); [propertyOrigins] does the same for each driver property key.
 */
data class EffectiveSql(val spec: SqlSpec, val origins: Map<SqlField, SqlOrigin>, val propertyOrigins: Map<String, SqlOrigin> = emptyMap()) {
    fun origin(f: SqlField): SqlOrigin = origins[f] ?: SqlOrigin.NONE
    /** True when at least one connection field or option comes from a folder or the collection. */
    val anyInherited: Boolean get() = origins.values.any { it.inherited } || propertyOrigins.values.any { it.inherited }
}

/**
 * Connection and option inheritance for SQL requests (FR-SQL-07). ONE function, used by the runner, the desktop and the CLI.
 *
 * Walking request, innermost folder, ..., collection:
 *  - `connection`, `user` and `password` each take the nearest NON-BLANK value, independently of each other;
 *  - `maxRows`, `timeoutSeconds`, `readOnly`, `transaction`, `fetchSize`, `stopOnError`, `schema` and `catalog` take the nearest value that is SET
 *    (a request that sets the built-in default explicitly still wins over a folder; unset is null in the file model);
 *  - `properties` are merged by key (case-sensitive), the nearer entry wins, a disabled entry removes the key;
 *  - `allowCodeExecution`, the statements and the parameters are the request's own and never inherited.
 * Variables inside inherited values are not expanded here: they resolve later in the request's own variable scope.
 */
object SqlInheritance {
    /** The levels above a request, outermost first: the collection, then every folder from the outermost to the innermost. */
    fun chain(config: CollectionConfig, folders: List<Pair<String, FolderMeta>>): List<SqlLevel> =
        listOf(SqlLevel(SqlOrigin.COLLECTION, config.sql)) +
            folders.map { (p, m) -> SqlLevel(SqlOrigin.folder(p, m.name ?: p.substringAfterLast('/')), m.sql) }

    fun effective(request: Request, chain: List<SqlLevel>): EffectiveSql {
        val own = request.sql ?: SqlSpec()
        val near = chain.asReversed()   // innermost first
        val origins = LinkedHashMap<SqlField, SqlOrigin>()

        fun text(f: SqlField, mine: String, pick: (SqlDefaults) -> String): String {
            if (mine.isNotBlank()) { origins[f] = SqlOrigin.REQUEST; return mine }
            for (l in near) { val v = l.defaults?.let(pick).orEmpty(); if (v.isNotBlank()) { origins[f] = l.origin; return v } }
            origins[f] = SqlOrigin.NONE
            return mine
        }
        fun <T : Any> opt(f: SqlField, mine: T?, pick: (SqlDefaults) -> T?): T? {
            if (mine != null) { origins[f] = SqlOrigin.REQUEST; return mine }
            for (l in near) { val v = l.defaults?.let(pick); if (v != null) { origins[f] = l.origin; return v } }
            origins[f] = SqlOrigin.NONE
            return null
        }

        val connection = text(SqlField.CONNECTION, own.connection) { it.connection }
        val user = text(SqlField.USER, own.user) { it.user }
        val password = text(SqlField.PASSWORD, own.password) { it.password }
        val maxRows = opt(SqlField.MAX_ROWS, own.maxRows) { it.maxRows }
        val timeout = opt(SqlField.TIMEOUT, own.timeoutSeconds) { it.timeoutSeconds }
        val readOnly = opt(SqlField.READ_ONLY, own.readOnly) { it.readOnly }
        val transaction = opt(SqlField.TRANSACTION, own.transaction?.takeIf { it.isNotBlank() }) { it.transaction?.takeIf { t -> t.isNotBlank() } }
        val fetchSize = opt(SqlField.FETCH_SIZE, own.fetchSize) { it.fetchSize }
        val stopOnError = opt(SqlField.STOP_ON_ERROR, own.stopOnError) { it.stopOnError }
        val schema = opt(SqlField.SCHEMA, own.schema?.takeIf { it.isNotBlank() }) { it.schema?.takeIf { s -> s.isNotBlank() } }
        val catalog = opt(SqlField.CATALOG, own.catalog?.takeIf { it.isNotBlank() }) { it.catalog?.takeIf { s -> s.isNotBlank() } }

        val props = LinkedHashMap<String, KeyValue>()
        val propOrigins = LinkedHashMap<String, SqlOrigin>()
        fun merge(list: List<KeyValue>, o: SqlOrigin) = list.forEach { kv ->
            if (kv.enabled) { props[kv.key] = kv; propOrigins[kv.key] = o } else { props.remove(kv.key); propOrigins.remove(kv.key) }
        }
        chain.forEach { l -> l.defaults?.let { merge(it.properties, l.origin) } }
        merge(own.properties, SqlOrigin.REQUEST)

        val spec = own.copy(
            connection = connection, user = user, password = password, maxRows = maxRows, timeoutSeconds = timeout, readOnly = readOnly,
            transaction = transaction, fetchSize = fetchSize, stopOnError = stopOnError, schema = schema, catalog = catalog, properties = props.values.toList(),
        )
        return EffectiveSql(spec, origins, propOrigins)
    }

    fun effective(request: Request, config: CollectionConfig, folders: List<Pair<String, FolderMeta>>): EffectiveSql = effective(request, chain(config, folders))

    /** What a settings level resolves to on its own (no request): the defaults of [levelIndex] and everything above, as an empty request would see them. */
    fun effectiveAt(chain: List<SqlLevel>): EffectiveSql = effective(Request(name = "", protocol = "sql", sql = SqlSpec()), chain)

    /** The `{{variable}}` names referenced by the defaults (for "used but undefined" accounting). */
    fun referencedText(d: SqlDefaults?): List<String> = if (d == null) emptyList() else
        listOf(d.connection, d.user, d.password, d.schema.orEmpty(), d.catalog.orEmpty()) + d.properties.flatMap { listOf(it.key, it.value) }
}
