package lh.sql

/** A documented connection option that the helper dialog offers as a suggestion. */
data class SqlOption(val name: String, val description: String, val example: String = "", val values: List<String> = emptyList())

/** How parameters follow the address in a URL. */
enum class ParamStyle { QUERY, SEMICOLON, DB2, NONE }

/**
 * One way of writing a URL for a database: [prefix] up to the point where the structured part starts, then either `//host[:port][/database]`
 * ([hostBased]) or a single [path]/name (files, in-memory names). [databaseParam]: the database is carried by this parameter instead of a path segment
 * (SQL Server `databaseName`, Snowflake `db`). [rawHost]: everything up to the first parameter separator is the host field (BigQuery).
 */
data class UrlForm(
    val id: String, val label: String, val prefix: String, val hostBased: Boolean, val params: ParamStyle = ParamStyle.QUERY,
    val databaseParam: String? = null, val rawHost: Boolean = false, val pathLabel: String = "Database", val example: String = "",
    /** A form with `@` Oracle syntax is handled by custom code. */
    val oracle: String? = null,
)

data class SqlDialect(
    val id: String,
    val name: String,
    /** URL prefix identifying it (`jdbc:postgresql:`). */
    val prefix: String,
    val defaultPort: Int?,
    val forms: List<UrlForm>,
    val driverClass: String,
    val bundled: Boolean,
    val options: List<SqlOption> = emptyList(),
    /** Quote character for identifiers. */
    val quote: String = "\"",
    val pagination: String = "LIMIT n OFFSET m",
    /** SQL listing user tables (when DatabaseMetaData is not enough or slow); null: use DatabaseMetaData. */
    val listTablesSql: String? = null,
    val notes: String = "",
    /** Where to get the driver when it is not bundled. */
    val driverSource: String = "",
    /** True when the database is file or memory based (the helper shows a file picker instead of host/port). */
    val fileBased: Boolean = false,
)

/** Everything the helper form edits: the parts of a URL. [extras] are the parameters (unknown ones are preserved in order). */
data class JdbcParts(
    val dialect: String,
    val form: String,
    val host: String = "",
    val port: String = "",
    val database: String = "",
    val extras: List<Pair<String, String>> = emptyList(),
)

object SqlDialects {
    private val ssl = SqlOption("ssl", "Use TLS (driver specific; see the database's page)", "true", listOf("true", "false"))

    val all: List<SqlDialect> = listOf(
        SqlDialect("postgresql", "PostgreSQL", "jdbc:postgresql:", 5432,
            listOf(UrlForm("host", "Host", "jdbc:postgresql:", true, example = "jdbc:postgresql://localhost:5432/mydb")),
            "org.postgresql.Driver", true,
            listOf(
                SqlOption("sslmode", "TLS mode: disable, allow, prefer, require, verify-ca, verify-full", "require", listOf("disable", "allow", "prefer", "require", "verify-ca", "verify-full")),
                SqlOption("sslrootcert", "CA certificate file used to verify the server", "/path/ca.pem"),
                SqlOption("currentSchema", "Schema search path", "public"),
                SqlOption("applicationName", "Shown in pg_stat_activity", "lighthouse"),
                SqlOption("connectTimeout", "Seconds to wait for the TCP connection", "10"),
                SqlOption("socketTimeout", "Seconds to wait for data on the socket (0 = no limit)", "0"),
                SqlOption("options", "Server options such as -c statement_timeout=5000", "-c statement_timeout=5000"),
                SqlOption("ssl", "Use TLS (same as sslmode=require)", "true", listOf("true", "false")),
            ),
            pagination = "LIMIT n OFFSET m", listTablesSql = null,
            notes = "TLS: pgjdbc validates the server certificate with the JVM's default trust store when sslmode=verify-full; point sslrootcert to a CA file for private CAs. Lighthouse's own TLS trust settings are not applied to JDBC connections."),
        SqlDialect("cockroachdb", "CockroachDB", "jdbc:postgresql:", 26257,
            listOf(UrlForm("host", "Host", "jdbc:postgresql:", true, example = "jdbc:postgresql://localhost:26257/defaultdb?sslmode=require")),
            "org.postgresql.Driver", true,
            listOf(SqlOption("sslmode", "TLS mode", "verify-full", listOf("disable", "require", "verify-ca", "verify-full")), SqlOption("sslrootcert", "CA certificate file", "ca.crt"), SqlOption("options", "Cluster option such as --cluster=name", "--cluster=name")),
            notes = "Uses the PostgreSQL driver (CockroachDB speaks the PostgreSQL wire protocol)."),
        SqlDialect("redshift", "Amazon Redshift", "jdbc:redshift:", 5439,
            listOf(UrlForm("host", "Host", "jdbc:redshift:", true, example = "jdbc:redshift://cluster.example.us-east-1.redshift.amazonaws.com:5439/dev")),
            "com.amazon.redshift.jdbc42.Driver", false, listOf(SqlOption("ssl", "Use TLS (default true)", "true"), SqlOption("sslmode", "verify-ca, verify-full, require", "verify-full")),
            notes = "The PostgreSQL driver can usually connect with a jdbc:postgresql: URL as well.", driverSource = "https://docs.aws.amazon.com/redshift/latest/mgmt/jdbc20-download-driver.html"),
        SqlDialect("mysql", "MySQL", "jdbc:mysql:", 3306,
            listOf(UrlForm("host", "Host", "jdbc:mysql:", true, example = "jdbc:mysql://localhost:3306/mydb")),
            "com.mysql.cj.jdbc.Driver", false,
            listOf(
                SqlOption("sslMode", "DISABLED, PREFERRED, REQUIRED, VERIFY_CA, VERIFY_IDENTITY", "REQUIRED", listOf("DISABLED", "PREFERRED", "REQUIRED", "VERIFY_CA", "VERIFY_IDENTITY")),
                SqlOption("connectTimeout", "Milliseconds to wait for the connection", "10000"),
                SqlOption("serverTimezone", "Server time zone", "UTC"),
                SqlOption("allowPublicKeyRetrieval", "Needed for caching_sha2_password without TLS", "true"),
                SqlOption("useUnicode", "Use Unicode", "true"), SqlOption("characterEncoding", "Character set", "utf8"),
            ), quote = "`", driverSource = "https://dev.mysql.com/downloads/connector/j/ (GPLv2 with FOSS exception: not bundled)",
            notes = "MySQL Connector/J is GPL-licensed and therefore not bundled. The MariaDB driver can connect to MySQL servers with a jdbc:mariadb: URL."),
        SqlDialect("mariadb", "MariaDB", "jdbc:mariadb:", 3306,
            listOf(UrlForm("host", "Host", "jdbc:mariadb:", true, example = "jdbc:mariadb://localhost:3306/mydb")),
            "org.mariadb.jdbc.Driver", false,
            listOf(SqlOption("sslMode", "disable, trust, verify-ca, verify-full", "verify-full", listOf("disable", "trust", "verify-ca", "verify-full")), SqlOption("serverSslCert", "Server certificate or CA file", "/path/ca.pem"), SqlOption("connectTimeout", "Milliseconds to wait for the connection", "10000"), SqlOption("useServerPrepStmts", "Server-side prepared statements", "false")),
            quote = "`", driverSource = "https://mariadb.com/kb/en/about-mariadb-connector-j/ (LGPL-2.1: not bundled, add the JAR)"),
        SqlDialect("sqlserver", "Microsoft SQL Server", "jdbc:sqlserver:", 1433,
            listOf(UrlForm("host", "Host", "jdbc:sqlserver:", true, ParamStyle.SEMICOLON, databaseParam = "databaseName", example = "jdbc:sqlserver://localhost:1433;databaseName=mydb;encrypt=true")),
            "com.microsoft.sqlserver.jdbc.SQLServerDriver", true,
            listOf(
                SqlOption("encrypt", "Encrypt the connection (true by default in recent drivers)", "true", listOf("true", "false", "strict")),
                SqlOption("trustServerCertificate", "Accept the server certificate without validation (development only)", "false", listOf("true", "false")),
                SqlOption("hostNameInCertificate", "Host name to validate in the certificate", "db.example.com"),
                SqlOption("instanceName", "Named instance", "SQLEXPRESS"),
                SqlOption("applicationName", "Shown in sys.dm_exec_sessions", "lighthouse"),
                SqlOption("loginTimeout", "Seconds to wait for the login", "15"),
                SqlOption("authentication", "SqlPassword, ActiveDirectoryPassword, ... (integrated Windows authentication is not supported)", "SqlPassword"),
            ), quote = "[", pagination = "OFFSET m ROWS FETCH NEXT n ROWS ONLY (needs ORDER BY) or SELECT TOP n",
            notes = "Integrated (Windows) authentication needs a native DLL that is not bundled; use SQL or Entra (Azure AD) password authentication."),
        SqlDialect("oracle", "Oracle", "jdbc:oracle:", 1521,
            listOf(
                UrlForm("service", "Service name", "jdbc:oracle:thin:@//", true, pathLabel = "Service name", example = "jdbc:oracle:thin:@//localhost:1521/ORCLPDB1", oracle = "service"),
                UrlForm("sid", "SID", "jdbc:oracle:thin:@", true, pathLabel = "SID", example = "jdbc:oracle:thin:@localhost:1521:ORCL", oracle = "sid"),
            ),
            "oracle.jdbc.OracleDriver", false,
            listOf(SqlOption("oracle.net.CONNECT_TIMEOUT", "Milliseconds to wait for the connection", "10000"), SqlOption("oracle.jdbc.ReadTimeout", "Read timeout in milliseconds", "30000")),
            pagination = "OFFSET m ROWS FETCH NEXT n ROWS ONLY (12c+) or ROWNUM",
            driverSource = "https://www.oracle.com/database/technologies/appdev/jdbc-downloads.html (Oracle licence: not bundled)",
            notes = "Credentials: put them in the user/password fields rather than in the URL. TLS uses the tcps: protocol and a wallet; configure it in the URL (jdbc:oracle:thin:@tcps://...)."),
        SqlDialect("sqlite", "SQLite", "jdbc:sqlite:", null,
            listOf(UrlForm("file", "File", "jdbc:sqlite:", false, pathLabel = "File", example = "jdbc:sqlite:/path/to/file.db"), UrlForm("memory", "In memory", "jdbc:sqlite::memory:", false, ParamStyle.NONE, pathLabel = "", example = "jdbc:sqlite::memory:")),
            "org.sqlite.JDBC", true,
            listOf(SqlOption("open_mode", "1 = read only, 2 = read/write, 4 = create", "1"), SqlOption("busy_timeout", "Milliseconds to wait for a lock", "3000"), SqlOption("foreign_keys", "Enforce foreign keys", "true", listOf("true", "false")), SqlOption("journal_mode", "WAL, DELETE, ...", "WAL")),
            fileBased = true, listTablesSql = null, notes = "No user or password. The native SQLite library ships inside the sqlite-jdbc JAR and is loaded in-process."),
        SqlDialect("h2", "H2", "jdbc:h2:", 9092,
            listOf(
                UrlForm("mem", "In memory", "jdbc:h2:mem:", false, ParamStyle.SEMICOLON, pathLabel = "Name", example = "jdbc:h2:mem:test;DB_CLOSE_DELAY=-1"),
                UrlForm("file", "File", "jdbc:h2:file:", false, ParamStyle.SEMICOLON, pathLabel = "File", example = "jdbc:h2:file:/path/to/db"),
                UrlForm("tcp", "TCP server", "jdbc:h2:tcp:", true, ParamStyle.SEMICOLON, example = "jdbc:h2:tcp://localhost:9092/~/test"),
                UrlForm("ssl", "TLS server", "jdbc:h2:ssl:", true, ParamStyle.SEMICOLON, example = "jdbc:h2:ssl://localhost:9092/~/test"),
            ),
            "org.h2.Driver", true,
            listOf(SqlOption("DB_CLOSE_DELAY", "-1 keeps an in-memory database alive until the JVM ends", "-1"), SqlOption("MODE", "Compatibility mode: PostgreSQL, MySQL, MSSQLServer, Oracle, ...", "PostgreSQL"), SqlOption("AUTO_SERVER", "Several processes share a file database", "TRUE"), SqlOption("IFEXISTS", "Do not create a missing database", "TRUE"), SqlOption("SCHEMA", "Default schema", "PUBLIC")),
            fileBased = true, notes = "Options such as INIT=RUNSCRIPT run SQL when connecting: only use URLs you trust."),
        SqlDialect("db2", "IBM Db2", "jdbc:db2:", 50000,
            listOf(UrlForm("host", "Host", "jdbc:db2:", true, ParamStyle.DB2, example = "jdbc:db2://localhost:50000/SAMPLE:sslConnection=true;")),
            "com.ibm.db2.jcc.DB2Driver", false, listOf(SqlOption("sslConnection", "Use TLS", "true"), SqlOption("currentSchema", "Default schema", "DB2INST1")),
            pagination = "FETCH FIRST n ROWS ONLY", driverSource = "https://www.ibm.com/support/pages/db2-jdbc-driver-versions-and-downloads-luw (IBM licence: not bundled)",
            notes = "Db2 writes the options after the database name: jdbc:db2://host:50000/DB:key=value;key=value;"),
        SqlDialect("snowflake", "Snowflake", "jdbc:snowflake:", null,
            listOf(UrlForm("account", "Account", "jdbc:snowflake:", true, databaseParam = "db", example = "jdbc:snowflake://myaccount.snowflakecomputing.com/?db=MYDB&warehouse=WH")),
            "net.snowflake.client.jdbc.SnowflakeDriver", false, listOf(SqlOption("warehouse", "Compute warehouse", "COMPUTE_WH"), SqlOption("schema", "Default schema", "PUBLIC"), SqlOption("role", "Role", "ANALYST")),
            driverSource = "https://docs.snowflake.com/en/developer-guide/jdbc/jdbc-download (Snowflake terms: not bundled)", pagination = "LIMIT n OFFSET m"),
        SqlDialect("clickhouse", "ClickHouse", "jdbc:clickhouse:", 8123,
            listOf(UrlForm("host", "Host", "jdbc:clickhouse:", true, example = "jdbc:clickhouse://localhost:8123/default")),
            "com.clickhouse.jdbc.ClickHouseDriver", false, listOf(SqlOption("ssl", "Use HTTPS", "true"), SqlOption("compress", "Compress the transfer", "0"), SqlOption("socket_timeout", "Milliseconds", "30000")),
            driverSource = "https://github.com/ClickHouse/clickhouse-java (Apache-2.0: add the 'all' JAR)"),
        SqlDialect("trino", "Trino", "jdbc:trino:", 8080,
            listOf(UrlForm("host", "Host", "jdbc:trino:", true, pathLabel = "Catalog[/schema]", example = "jdbc:trino://localhost:8080/hive/default")),
            "io.trino.jdbc.TrinoDriver", false, listOf(SqlOption("SSL", "Use HTTPS", "true"), SqlOption("SSLVerification", "FULL, CA, NONE", "FULL")),
            driverSource = "https://trino.io/docs/current/client/jdbc.html (Apache-2.0: add the JAR)", pagination = "LIMIT n (OFFSET m LIMIT n)"),
        SqlDialect("presto", "Presto", "jdbc:presto:", 8080,
            listOf(UrlForm("host", "Host", "jdbc:presto:", true, pathLabel = "Catalog[/schema]", example = "jdbc:presto://localhost:8080/hive/default")),
            "com.facebook.presto.jdbc.PrestoDriver", false, listOf(SqlOption("SSL", "Use HTTPS", "true")), driverSource = "https://prestodb.io/docs/current/installation/jdbc.html"),
        SqlDialect("jtds", "Sybase / SQL Server (jTDS)", "jdbc:jtds:", 1433,
            listOf(UrlForm("sqlserver", "SQL Server", "jdbc:jtds:sqlserver:", true, ParamStyle.SEMICOLON, example = "jdbc:jtds:sqlserver://localhost:1433/mydb"), UrlForm("sybase", "Sybase ASE", "jdbc:jtds:sybase:", true, ParamStyle.SEMICOLON, example = "jdbc:jtds:sybase://localhost:5000/mydb")),
            "net.sourceforge.jtds.jdbc.Driver", false, listOf(SqlOption("ssl", "off, request, require, authenticate", "require"), SqlOption("useNTLMv2", "Use NTLMv2", "true")),
            driverSource = "https://jtds.sourceforge.net/ (LGPL: not bundled)"),
        SqlDialect("firebird", "Firebird", "jdbc:firebirdsql:", 3050,
            listOf(UrlForm("host", "Host", "jdbc:firebirdsql:", true, pathLabel = "Database path/alias", example = "jdbc:firebirdsql://localhost:3050/employee")),
            "org.firebirdsql.jdbc.FBDriver", false, listOf(SqlOption("encoding", "Connection character set", "UTF8"), SqlOption("wireCrypt", "enabled, required, disabled", "required")),
            driverSource = "https://firebirdsql.org/en/jdbc-driver/ (LGPL / Jaybird licence: not bundled)"),
        SqlDialect("derby", "Apache Derby", "jdbc:derby:", 1527,
            listOf(UrlForm("embedded", "Embedded", "jdbc:derby:", false, ParamStyle.SEMICOLON, pathLabel = "Database directory", example = "jdbc:derby:/path/db;create=true"), UrlForm("memory", "In memory", "jdbc:derby:memory:", false, ParamStyle.SEMICOLON, pathLabel = "Name", example = "jdbc:derby:memory:test;create=true"), UrlForm("host", "Network server", "jdbc:derby:", true, ParamStyle.SEMICOLON, example = "jdbc:derby://localhost:1527/mydb;create=true")),
            "org.apache.derby.jdbc.EmbeddedDriver", false, listOf(SqlOption("create", "Create the database if missing", "true"), SqlOption("ssl", "basic, peerAuthentication", "basic")),
            fileBased = true, driverSource = "https://db.apache.org/derby/ (Apache-2.0: add derby.jar)", pagination = "OFFSET m ROWS FETCH NEXT n ROWS ONLY"),
        SqlDialect("hsqldb", "HSQLDB", "jdbc:hsqldb:", 9001,
            listOf(UrlForm("mem", "In memory", "jdbc:hsqldb:mem:", false, ParamStyle.SEMICOLON, pathLabel = "Name", example = "jdbc:hsqldb:mem:test"), UrlForm("file", "File", "jdbc:hsqldb:file:", false, ParamStyle.SEMICOLON, pathLabel = "File", example = "jdbc:hsqldb:file:/path/db"), UrlForm("hsql", "Server", "jdbc:hsqldb:hsql:", true, ParamStyle.SEMICOLON, example = "jdbc:hsqldb:hsql://localhost:9001/mydb")),
            "org.hsqldb.jdbc.JDBCDriver", false, listOf(SqlOption("shutdown", "Shut the database down when the last connection closes", "true")),
            fileBased = true, driverSource = "https://hsqldb.org/ (BSD: add hsqldb.jar)"),
        SqlDialect("bigquery", "Google BigQuery", "jdbc:bigquery:", null,
            listOf(UrlForm("raw", "Endpoint", "jdbc:bigquery:", true, ParamStyle.SEMICOLON, rawHost = true, pathLabel = "", example = "jdbc:bigquery://https://www.googleapis.com/bigquery/v2:443;ProjectId=my-project;OAuthType=3")),
            "com.simba.googlebigquery.jdbc.Driver", false, listOf(SqlOption("ProjectId", "Google Cloud project", "my-project"), SqlOption("OAuthType", "0 service account, 1 user, 2 token, 3 application default credentials", "3")),
            driverSource = "https://cloud.google.com/bigquery/docs/reference/odbc-jdbc-drivers (Google terms: not bundled)",
            notes = "Listed for completeness: the URL is edited as text; no structured form."),
        SqlDialect("other", "Other / custom", "jdbc:", null, listOf(UrlForm("raw", "JDBC URL", "jdbc:", false, ParamStyle.NONE, pathLabel = "URL", example = "jdbc:vendor://host/db")), "", false,
            notes = "Any JDBC URL: add the vendor's driver JAR (Preferences > Database drivers, or lh run --driver)."),
    )

    /** Alternative names people type (`postgres`, `mssql`, `ora`, ...) for the dialect ids. */
    val aliases: Map<String, String> = mapOf(
        "postgres" to "postgresql", "pg" to "postgresql", "psql" to "postgresql", "pgsql" to "postgresql", "postgre" to "postgresql",
        "mssql" to "sqlserver", "ms-sql" to "sqlserver", "sql-server" to "sqlserver", "sqlsrv" to "sqlserver", "tsql" to "sqlserver",
        "maria" to "mariadb", "sqlite3" to "sqlite", "ora" to "oracle", "oracledb" to "oracle",
        "crdb" to "cockroachdb", "cockroach" to "cockroachdb", "aws-redshift" to "redshift",
        "ibmdb2" to "db2", "ibm-db2" to "db2", "sf" to "snowflake", "ch" to "clickhouse",
        "fb" to "firebird", "firebirdsql" to "firebird", "hsql" to "hsqldb", "hypersql" to "hsqldb", "bq" to "bigquery", "mysql8" to "mysql",
    )

    /** The dialect with this id or alias (case-insensitive, surrounding blanks ignored), or null. */
    fun byId(id: String): SqlDialect? {
        val k = id.trim().lowercase()
        val canonical = aliases[k] ?: k
        return all.firstOrNull { it.id == canonical }
    }

    /** Dialect whose prefix starts [url] (the most specific prefix wins; PostgreSQL before CockroachDB for the shared prefix). */
    fun forUrl(url: String): SqlDialect? {
        val u = url.trim().lowercase()
        return all.filter { it.id != "other" && (u.startsWith(it.prefix) || it.forms.any { f -> u.startsWith(f.prefix.lowercase()) }) }.maxByOrNull { d -> maxOf(d.prefix.length, d.forms.maxOf { it.prefix.length }) }
            ?.let { first -> all.first { it.prefix == first.prefix } }   // the first dialect that owns this prefix
    }

    fun formOf(d: SqlDialect, url: String): UrlForm? {
        val u = url.trim().lowercase()
        if (d.id == "oracle") return if (u.startsWith("jdbc:oracle:thin:@//") || u.startsWith("jdbc:oracle:thin:@(")) d.forms[0] else d.forms.getOrNull(1)?.takeIf { u.startsWith("jdbc:oracle:") }
        return d.forms.filter { u.startsWith(it.prefix.lowercase()) }.maxByOrNull { it.prefix.length }
            // a host form whose prefix is shorter than a file form's (derby `jdbc:derby:` + `//`): decide by the `//`
            ?.let { f -> if (d.id == "derby" && f.id == "embedded" && u.startsWith("jdbc:derby://")) d.forms[2] else f }
    }

    // ---- URL <-> parts --------------------------------------------------------------------------------------------

    fun build(p: JdbcParts): String {
        val d = byId(p.dialect) ?: return ""
        val f = d.forms.firstOrNull { it.id == p.form } ?: d.forms.first()
        val params = p.extras.filter { it.first.isNotBlank() }.toMutableList()
        val sb = StringBuilder()
        if (f.oracle != null) {
            val hp = if (p.port.isBlank()) p.host else "${p.host}:${p.port}"
            return if (f.oracle == "service") "${f.prefix}$hp/${p.database}${tail(params, ParamStyle.QUERY)}" else "${f.prefix}$hp:${p.database}${tail(params, ParamStyle.QUERY)}"
        }
        sb.append(f.prefix)
        if (f.hostBased) {
            if (f.rawHost) sb.append("//").append(p.host)
            else {
                sb.append("//").append(p.host)
                if (p.port.isNotBlank()) sb.append(':').append(p.port)
                if (f.databaseParam != null) { if (p.database.isNotBlank()) params.add(0, f.databaseParam to p.database); if (f.params == ParamStyle.QUERY && d.id == "snowflake") sb.append('/') }
                else if (p.database.isNotBlank()) sb.append('/').append(p.database)
            }
        } else sb.append(p.database)
        sb.append(tail(params, f.params))
        return sb.toString()
    }

    private fun tail(params: List<Pair<String, String>>, style: ParamStyle): String {
        if (params.isEmpty()) return ""
        return when (style) {
            ParamStyle.QUERY -> "?" + params.joinToString("&") { (k, v) -> if (v.isEmpty()) k else "$k=$v" }
            ParamStyle.SEMICOLON -> params.joinToString("") { (k, v) -> ";$k=$v" }
            ParamStyle.DB2 -> ":" + params.joinToString("") { (k, v) -> "$k=$v;" }
            ParamStyle.NONE -> ""
        }
    }

    /** Parses [url] into parts; null when it is not a URL of a known dialect or does not follow its structured shape (the helper then keeps the text). */
    fun parse(url: String): JdbcParts? {
        val s = url.trim()
        val d = forUrl(s) ?: return null
        val f = formOf(d, s) ?: return null
        val rest = s.substring(f.prefix.length)
        if (f.oracle != null) {
            val (main, q) = splitQuery(rest, ParamStyle.QUERY)
            return if (f.oracle == "service") {
                val slash = main.indexOf('/'); if (slash < 0) return null
                val (h, po) = hostPort(main.substring(0, slash)); JdbcParts(d.id, f.id, h, po, main.substring(slash + 1), q)
            } else {
                val parts = main.split(':'); if (parts.size < 2) return null
                JdbcParts(d.id, f.id, parts[0], parts.getOrElse(1) { "" }, parts.drop(2).joinToString(":"), q)
            }
        }
        if (f.id == "memory" && d.id == "sqlite") return JdbcParts(d.id, f.id)
        val style = if (f.params == ParamStyle.NONE) ParamStyle.NONE else f.params
        val (main, extras0) = splitQuery(rest, style)
        var extras = extras0
        if (!f.hostBased) return JdbcParts(d.id, f.id, "", "", main, extras)
        if (f.rawHost) return JdbcParts(d.id, f.id, main.removePrefix("//"), "", "", extras)
        if (!main.startsWith("//")) return null
        val body = main.substring(2)
        val slash = body.indexOf('/')
        val hostPart = if (slash < 0) body else body.substring(0, slash)
        var db = if (slash < 0) "" else body.substring(slash + 1)
        val (h, po) = hostPort(hostPart)
        if (f.databaseParam != null) {
            val i = extras.indexOfFirst { it.first.equals(f.databaseParam, true) || it.first.equals("database", true) && d.id == "sqlserver" }
            if (i >= 0) { db = extras[i].second; extras = extras.filterIndexed { n, _ -> n != i } }
        }
        return JdbcParts(d.id, f.id, h, po, db, extras)
    }

    private fun hostPort(s: String): Pair<String, String> {
        if (s.startsWith("[")) { val e = s.indexOf(']'); if (e > 0) return s.substring(0, e + 1) to s.substring(e + 1).removePrefix(":") }
        val i = s.lastIndexOf(':')
        return if (i >= 0 && s.substring(i + 1).all { it.isDigit() }) s.substring(0, i) to s.substring(i + 1) else s to ""
    }

    private fun splitQuery(rest: String, style: ParamStyle): Pair<String, List<Pair<String, String>>> = when (style) {
        ParamStyle.QUERY -> {
            val q = rest.indexOf('?')
            if (q < 0) rest to emptyList() else rest.substring(0, q) to rest.substring(q + 1).split('&').filter { it.isNotEmpty() }.map(::kv)
        }
        ParamStyle.SEMICOLON -> {
            val q = rest.indexOf(';')
            if (q < 0) rest to emptyList() else rest.substring(0, q) to rest.substring(q + 1).split(';').filter { it.isNotEmpty() }.map(::kv)
        }
        ParamStyle.DB2 -> {
            val slash = rest.indexOf('/', 2.coerceAtMost(rest.length)).let { if (it < 0) 0 else it }
            val q = rest.indexOf(':', slash).let { c -> if (c >= 0 && rest.substring(c + 1).contains('=')) c else -1 }
            if (q < 0) rest to emptyList() else rest.substring(0, q) to rest.substring(q + 1).split(';').filter { it.isNotEmpty() }.map(::kv)
        }
        ParamStyle.NONE -> rest to emptyList()
    }

    private fun kv(s: String): Pair<String, String> { val i = s.indexOf('='); return if (i < 0) s to "" else s.substring(0, i) to s.substring(i + 1) }
}
