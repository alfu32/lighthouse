package lh.sql

import java.net.URLDecoder
import java.nio.file.Path

/**
 * What a request may do before it is allowed to connect: opening someone else's collection and pressing Send must not run code in this process
 * or touch files with the user's privileges (HTTP cannot, scripts sit behind the collection trust prompt). Evaluated on the RESOLVED url,
 * properties and statements, deny by default.
 *
 *  - [Kind.CODE]: features that load or run code in the app (H2 `INIT`, `CREATE ALIAS`, driver properties naming a class or factory, SQLite `load_extension`...).
 *    Allowed only when the collection is trusted AND the request sets `allowCodeExecution: true`.
 *  - [Kind.FILE]: file access with the user's privileges (an embedded database file outside the collection folder, `ATTACH`, `CSVWRITE`...).
 *    Allowed when the collection is trusted.
 * A request without a collection (scratch) is the user's own: [Context.trusted] is true for it, so only the CODE opt-in applies.
 */
object SqlSafety {
    enum class Kind { CODE, FILE }
    data class Finding(val kind: Kind, val reason: String)
    /** [trusted]: the collection is trusted (or there is none). [allowCode]: the request's `allowCodeExecution`. [collectionDir]: null for scratch requests. */
    data class Context(val trusted: Boolean, val allowCode: Boolean, val collectionDir: Path? = null,
        /** True for `lh sql test`: the refusal names the command-line flag instead of the request option. */
        val commandLine: Boolean = false)

    class Denied(message: String) : RuntimeException(message)

    // ---- URL and property names -------------------------------------------------------------------------

    /** Names that load a class, run SQL or code, or change where the driver writes: lower case. Per driver, from the pinned driver versions. */
    val deniedProperties: Map<String, Set<String>> = mapOf(
        "h2" to setOf("init", "database_event_listener", "java_object_serializer", "authrealm", "authzpwd"),
        "sqlite" to setOf("enable_load_extension"),
        // not bundled, but a user-added driver gets the same protection (Connector/J and MariaDB Connector/J properties that load classes, deserialize or read local files)
        "mysql" to setOf("statementinterceptors", "queryinterceptors", "connectionlifecycleinterceptors", "exceptioninterceptors", "authenticationplugins", "defaultauthenticationplugin",
            "disabledauthenticationplugins", "socketfactory", "sslfactory", "logger", "profilereventhandler", "autodeserialize", "allowloadlocalinfile", "allowurlinlocalinfile", "allowloadlocalinfileinpath", "serverrsapublickeyfile"),
        "postgresql" to setOf("socketfactory", "socketfactoryarg", "sslfactory", "sslfactoryarg", "sslhostnameverifier", "sslpasswordcallback", "authenticationpluginclassname",
            "connectexecutor", "connectexecutorarg", "classloaderstrategy", "loggerfile", "xmlfactoryfactory", "jaaslogin", "jaasapplicationname", "sspiserviceclass"),
        "sqlserver" to setOf("socketfactoryclass", "socketfactoryconstructorarg", "trustmanagerclass", "trustmanagerconstructorarg", "accesstokencallbackclass", "accesstokencallback",
            "keystoreauthentication", "keystoresecret", "keystorelocation", "jaasconfigurationname", "usedefaultjaasconfig"),
    )
    private val genericSuffixes = listOf("class", "classname", "factory", "plugin", "plugins", "callback", "provider", "handler", "listener", "serializer", "loader", "verifier", "manager", "interceptors", "interceptor")

    fun family(url: String): String {
        val u = url.trim().lowercase()
        return when {
            u.startsWith("jdbc:h2:") -> "h2"
            u.startsWith("jdbc:sqlite:") -> "sqlite"
            u.startsWith("jdbc:postgresql:") || u.startsWith("jdbc:pgsql:") || u.startsWith("jdbc:redshift:") || u.startsWith("jdbc:cockroachdb:") -> "postgresql"
            u.startsWith("jdbc:sqlserver:") || u.startsWith("jdbc:jtds:") -> "sqlserver"
            u.startsWith("jdbc:mysql:") || u.startsWith("jdbc:mariadb:") -> "mysql"
            u.startsWith("jdbc:hsqldb:") -> "hsqldb"
            u.startsWith("jdbc:derby:") -> "derby"
            else -> "other"
        }
    }

    /** Parameter names written in the URL (after the address): `;k=v`, `?k=v`, `&k=v`. Both the raw and the URL-decoded spelling are returned, trimmed, lower case. */
    fun urlParameterNames(url: String): List<String> =
        url.split(';', '?', '&').drop(1).flatMap { part ->
            val k = part.substringBefore('=').trim()
            if (k.isEmpty()) emptyList() else listOf(k.lowercase(), runCatching { URLDecoder.decode(k, Charsets.UTF_8) }.getOrDefault(k).trim().lowercase())
        }.distinct()

    private fun propertyFindings(fam: String, names: Collection<String>, where: String): List<Finding> {
        val denied = deniedProperties[fam].orEmpty()
        return names.filter { it.isNotEmpty() }.mapNotNull { n ->
            when {
                n in denied -> Finding(Kind.CODE, "$where '$n' can make the driver run or load code${if (fam == "h2" && n == "init") " (H2 INIT runs SQL, including RUNSCRIPT and CREATE ALIAS, on connect)" else ""}")
                genericSuffixes.any { n.endsWith(it) } && n !in setOf("keystoretype") -> Finding(Kind.CODE, "$where '$n' names a class, factory or callback")
                else -> null
            }
        }.distinctBy { it.reason }
    }

    // ---- embedded database files --------------------------------------------------------------------------

    /** The file a URL opens when the database is an embedded file one; null for servers and in-memory databases. */
    fun databaseFile(url: String): String? {
        val raw = url.trim()
        val u = raw.lowercase()
        fun after(prefix: String) = raw.substring(prefix.length)
        return when {
            u.startsWith("jdbc:sqlite:") -> {
                var p = after("jdbc:sqlite:").substringBefore('?')
                if (p.startsWith("file:", true)) p = p.substring(5)
                if (p.isEmpty() || p.startsWith(":memory:") || p.startsWith("memory:") || p.startsWith("//") && false) null
                else if (p.startsWith(":resource:")) ":resource:"
                else p
            }
            u.startsWith("jdbc:h2:") -> {
                val rest = after("jdbc:h2:")
                val lower = rest.lowercase()
                when {
                    listOf("mem:", "tcp:", "ssl:", "http:", "https:").any { lower.startsWith(it) } -> null
                    else -> {
                        var p = rest
                        for (f in listOf("file:", "zip:", "split:", "nio:", "niomapped:", "async:", "retry:")) if (p.lowercase().startsWith(f)) { p = p.substring(f.length); break }
                        p.substringBefore(';').takeIf { it.isNotEmpty() }
                    }
                }
            }
            u.startsWith("jdbc:hsqldb:file:") -> after("jdbc:hsqldb:file:").substringBefore(';').takeIf { it.isNotEmpty() }
            u.startsWith("jdbc:derby:") && !u.startsWith("jdbc:derby:memory:") && !u.startsWith("jdbc:derby://") && !u.startsWith("jdbc:derby:classpath:") ->
                after("jdbc:derby:").substringBefore(';').removePrefix("directory:").takeIf { it.isNotEmpty() }
            else -> null
        }
    }

    private fun insideCollection(path: String, dir: Path?): Boolean {
        if (dir == null || path == ":resource:" || path.startsWith("~")) return false
        // symlinks are resolved, so a link inside the collection that points elsewhere does not count as inside
        return runCatching { real(Path.of(path)).startsWith(real(dir)) }.getOrDefault(false)
    }

    // ---- statements ---------------------------------------------------------------------------------------

    private val H2_CODE_FUNCTIONS = setOf("LINK_SCHEMA", "FT_INIT", "FT_CREATE_INDEX", "FT_SEARCH", "FT_SEARCH_DATA", "FT_REINDEX", "FT_DROP_INDEX", "FT_DROP_ALL", "FT_SET_IGNORE_LIST", "FT_SET_OPTIONS")
    private val H2_FILE_FUNCTIONS = setOf("CSVWRITE", "CSVREAD", "FILE_READ", "FILE_WRITE", "FILE_EXISTS", "DATABASE_PATH")
    private val H2_CODE_SETTINGS = setOf("DATABASE_EVENT_LISTENER", "JAVA_OBJECT_SERIALIZER", "DEFAULT_TABLE_ENGINE")
    private val JAVA_NAME = Regex("^(java|javax|jdk|sun|com|org|net|io)\\.", RegexOption.IGNORE_CASE)

    private fun statementFindings(fam: String, st: SqlStatement): List<Finding> {
        val first = st.firstKeyword
        val w = st.words
        val names = (w + st.quoted.map { it.uppercase() }).toSet()
        val out = ArrayList<Finding>()
        fun code(why: String) { out += Finding(Kind.CODE, "statement ${st.index + 1} (line ${st.line}): $why") }
        fun file(why: String) { out += Finding(Kind.FILE, "statement ${st.index + 1} (line ${st.line}): $why") }
        when (fam) {
            "h2" -> {
                if (first == "CREATE") {
                    if ("ALIAS" in w) code("CREATE ALIAS compiles or loads Java code")
                    if ("AGGREGATE" in w) code("CREATE AGGREGATE loads a Java class")
                    if ("TRIGGER" in w) code("CREATE TRIGGER can run Java code")
                    if ("LINKED" in w) code("CREATE LINKED TABLE loads a JDBC driver class and connects elsewhere")
                    if ("ENGINE" in w) code("a table ENGINE clause loads a Java class")
                }
                if (first == "RUNSCRIPT") code("RUNSCRIPT runs SQL from a file or URL")
                if (first == "SCRIPT" && "TO" in w) code("SCRIPT ... TO writes a file")
                if (first == "BACKUP") code("BACKUP TO writes a file")
                H2_CODE_FUNCTIONS.firstOrNull { it in names }?.let { code("$it loads code or connects elsewhere") }
                H2_FILE_FUNCTIONS.firstOrNull { it in names }?.let { code("$it reads or writes files") }
                if (first == "SET") H2_CODE_SETTINGS.firstOrNull { it in names }?.let { code("SET $it loads a Java class") }
                st.quoted.firstOrNull { JAVA_NAME.containsMatchIn(it) }?.let { code("a quoted Java class name (\"$it\")") }
            }
            "sqlite" -> {
                if ("LOAD_EXTENSION" in names) code("load_extension() loads native code")
                if (first == "ATTACH" || "ATTACH" in w.take(2)) file("ATTACH opens another database file")
                if (first == "VACUUM" && "INTO" in w) file("VACUUM INTO writes a file")
            }
            "hsqldb" -> if (first == "SET" && "FILES" in w) file("SET FILES changes where data is stored")
        }
        return out
    }

    /** Every finding for [url], [props] (names as given) and [statements]. */
    fun findings(url: String, props: Map<String, String> = emptyMap(), statements: List<SqlStatement> = emptyList(), collectionDir: Path? = null): List<Finding> {
        val fam = family(url)
        val out = ArrayList<Finding>()
        out += propertyFindings(fam, urlParameterNames(url), "URL parameter")
        out += propertyFindings(fam, props.keys.flatMap { k -> listOf(k.trim().lowercase(), runCatching { URLDecoder.decode(k, Charsets.UTF_8) }.getOrDefault(k).trim().lowercase()) }.distinct(), "driver property")
        databaseFile(url)?.let { f ->
            if (f == ":resource:") out += Finding(Kind.FILE, "a SQLite :resource: URL reads a database from the class path or a URL")
            else if (!insideCollection(f, collectionDir)) out += Finding(Kind.FILE, "the database file '${f.take(120)}' is outside the collection folder")
        }
        statements.forEach { out += statementFindings(fam, it) }
        return out.distinctBy { it.reason }
    }

    /** Null when [ctx] allows everything in [findings], else the message that refuses the request. */
    fun verdict(findings: List<Finding>, ctx: Context): String? {
        val code = findings.firstOrNull { it.kind == Kind.CODE && !(ctx.trusted && ctx.allowCode) }
        if (code != null) return "refused: ${code.reason}. " + when {
            !ctx.trusted -> "This collection is not trusted: trust it (desktop prompt, or lh run --trust) and set allowCodeExecution: true in the request's Options to allow database features that can run code."
            ctx.commandLine -> "Pass --allow-sql-code to allow database features that can run code."
            else -> "Set allowCodeExecution: true in the request's Options to allow database features that can run code."
        }
        val file = findings.firstOrNull { it.kind == Kind.FILE && !ctx.trusted }
        if (file != null) return "refused: ${file.reason}. Touching files outside the collection needs a trusted collection (desktop prompt, or lh run --trust)."
        return null
    }

    /** True when asking the user to trust the collection could change the outcome: something is flagged and the collection is not trusted. */
    fun needsTrust(findings: List<Finding>, ctx: Context): Boolean = !ctx.trusted && findings.isNotEmpty()

    /** Throws [Denied] when the connection itself (URL and properties, no statements) is refused. */
    fun requireConnect(url: String, props: Map<String, String>, ctx: Context) {
        verdict(findings(url, props, emptyList(), ctx.collectionDir), ctx)?.let { throw Denied(it) }
    }

    /** The real path of [p]; for a file that does not exist yet, the real path of its nearest existing ancestor plus the rest. */
    private fun real(p: Path): Path {
        val abs = p.toAbsolutePath().normalize()
        var existing: Path? = abs
        while (existing != null && !java.nio.file.Files.exists(existing)) existing = existing.parent
        if (existing == null) return abs
        val base = existing.toRealPath()
        return if (existing == abs) base else base.resolve(existing.relativize(abs)).normalize()
    }
}
