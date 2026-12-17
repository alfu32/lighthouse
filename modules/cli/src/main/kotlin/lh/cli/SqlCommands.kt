package lh.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import lh.sql.JdbcParts
import lh.sql.SqlConnectionTest
import lh.sql.SqlDialects
import lh.sql.SqlDrivers
import java.io.PrintStream

/** `lh sql ...` and the SQL lines of `lh doctor`: no Clikt in the logic, no AWT anywhere. */
object SqlService {
    fun doctorLines(env: Map<String, String>): List<String> {
        val out = ArrayList<String>()
        out += "sql: bundled JDBC drivers: " + SqlDialects.all.filter { it.bundled && it.driverClass.isNotEmpty() }.map { it.id }.distinct().joinToString(", ") +
            " (" + SqlDrivers.bundledDriverClasses().size + " driver class(es) registered)"
        val extra = SqlDrivers.parsePathList(env["LH_JDBC_DRIVERS"])
        out += if (extra.isEmpty()) "sql: no extra driver JARs (LH_JDBC_DRIVERS unset; use lh run --driver <jar> for Oracle, MySQL, MariaDB, Db2, ...)" else "sql: LH_JDBC_DRIVERS lists ${extra.size} JAR(s): " + extra.joinToString(File_sep)
        return out
    }
    private val File_sep = ", "

    fun dialects(out: PrintStream): Int {
        out.println("%-12s %-28s %-6s %-9s %s".format("ID", "NAME", "PORT", "DRIVER", "URL TEMPLATE"))
        for (d in SqlDialects.all) out.println("%-12s %-28s %-6s %-9s %s".format(d.id, d.name, d.defaultPort ?: "-", SqlDrivers.statusFor(d).substringBefore(' '), d.forms.first().example))
        out.println()
        out.println("Bundled drivers are ready to use; add others with `lh run --driver <jar>` or LH_JDBC_DRIVERS (see docs/sql.md).")
        return 0
    }

    fun url(out: PrintStream, dialect: String, form: String?, host: String, port: String, db: String, opts: List<String>): Int {
        val d = SqlDialects.byId(dialect) ?: throw ConfigError("unknown database '$dialect'. Known: ${SqlDialects.all.joinToString(", ") { it.id }}")
        val f = form?.let { id -> d.forms.firstOrNull { it.id == id } ?: throw ConfigError("unknown form '$id' for ${d.id}. Forms: ${d.forms.joinToString(", ") { it.id }}") } ?: d.forms.first()
        val extras = opts.map { o -> if ('=' !in o) throw UsageErrorMsg("--opt expects name=value, got '$o'") else o.substringBefore('=') to o.substringAfter('=') }
        val parts = JdbcParts(d.id, f.id, host, port.ifEmpty { if (f.hostBased && f.oracle == null) d.defaultPort?.toString().orEmpty() else if (f.oracle != null) "1521" else "" }, db, extras)
        out.println(SqlDialects.build(parts))
        return 0
    }

    fun test(out: PrintStream, err: PrintStream, url: String, user: String?, passwordEnv: String?, passwordStdin: Boolean, env: Map<String, String>, stdin: java.io.InputStream, drivers: List<java.nio.file.Path>, allowCode: Boolean = false): Int {
        val all = drivers + SqlDrivers.parsePathList(env["LH_JDBC_DRIVERS"])
        if (all.isNotEmpty()) {
            SqlDrivers.setUserJars(all)
            SqlDrivers.lastErrors().takeIf { it.isNotEmpty() }?.let { throw ConfigError("cannot load JDBC driver JAR(s): " + it.entries.joinToString("; ") { e -> "${e.key}: ${e.value}" }) }
        }
        try {
            val password = when {
                passwordEnv != null -> env[passwordEnv] ?: throw ConfigError("environment variable $passwordEnv is not set")
                passwordStdin -> stdin.bufferedReader().readLine().orEmpty()
                else -> System.console()?.let { c -> user?.let { String(c.readPassword("Password for $user (empty for none): ") ?: CharArray(0)) } }.orEmpty()
            }
            val r = SqlConnectionTest.test(url, user.orEmpty(), password, safety = lh.sql.SqlSafety.Context(trusted = true, allowCode = allowCode))
            if (r.ok) {
                out.println("connected: ${r.product} ${r.productVersion}")
                out.println("driver:    ${r.driver} ${r.driverVersion} (${r.driverSource})")
                out.println("url:       ${lh.sql.SqlMasking.maskUrl(url)}")
                out.println("latency:   ${r.latencyMs} ms")
                return 0
            }
            err.println("failed (${r.category}): ${r.error}")
            return ExitCodes.TEST_FAILURES
        } finally { SqlDrivers.clearUserJars() }
    }
}

private class UsageErrorMsg(m: String) : com.github.ajalt.clikt.core.UsageError(m)

class Sql : CliktCommand(name = "sql") {
    override fun help(context: Context) = "SQL over JDBC: build a connection URL, test a connection, list databases and drivers (requests run with `lh run`)."
    override fun run() = Unit
}

class SqlDialectsCommand : CliktCommand(name = "dialects") {
    override fun help(context: Context) = "List the known databases with their default port, driver status and URL template."
    override fun run() { SqlService.dialects(System.out) }
}

class SqlUrl : CliktCommand(name = "url") {
    override fun help(context: Context) = "Print the JDBC URL for a database (non-interactive builder). Credentials do not belong in the URL: use the user and password fields."
    private val dialect by argument("database", help = "database id from `lh sql dialects` (postgresql, mysql, sqlserver, oracle, sqlite, h2, ...)")
    private val form by option("--form", help = "URL form of the database, e.g. service or sid (Oracle), mem, file or tcp (H2)")
    private val host by option("--host", help = "host name").default("")
    private val port by option("--port", help = "port (default: the database's own)").default("")
    private val db by option("--db", help = "database, service name, SID, file or in-memory name").default("")
    private val opt by option("--opt", help = "URL option name=value (repeatable), e.g. --opt sslmode=require").multiple()
    override fun run() { val c = SqlService.url(System.out, dialect, form, host, port, db, opt); if (c != 0) throw ProgramResult(c) }
}

class SqlTest : CliktCommand(name = "test") {
    override fun help(context: Context) = "Connect to a JDBC URL and print the product, driver and latency. The password comes from an environment variable or stdin, never from the command line."
    private val url by argument("jdbc-url")
    private val user by option("-u", "--user", help = "user name")
    private val passwordEnv by option("--password-env", help = "name of the environment variable holding the password")
    private val passwordStdin by option("--password-stdin", help = "read the password from the first line of stdin").flag()
    private val driver by option("--driver", help = "JDBC driver JAR (repeatable; also LH_JDBC_DRIVERS)").path(mustExist = true, canBeDir = false).multiple()
    private val allowCode by option("--allow-sql-code", help = "allow URL parameters that load or run code (H2 INIT, driver class-name properties, SQLite load_extension); refused by default").flag()
    override fun run() { val c = SqlService.test(System.out, System.err, url, user, passwordEnv, passwordStdin, System.getenv(), System.`in`, driver, allowCode); if (c != 0) throw ProgramResult(c) }
}


fun sqlCommand(): CliktCommand = Sql().subcommands(SqlDialectsCommand(), SqlUrl(), SqlTest())
