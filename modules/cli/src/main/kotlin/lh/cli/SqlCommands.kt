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
import lh.sql.CatalogEntry
import lh.sql.DriverCatalog
import lh.sql.DriverDownloadException
import lh.sql.DriverDownloads
import lh.sql.DriverHttp
import lh.sql.InstallResult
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
        val dl = installedDrivers(env)
        out += if (dl.isEmpty()) "sql: no downloaded drivers (lh sql driver install <database>)" else "sql: downloaded drivers loaded automatically: " + dl.joinToString(", ") { it.fileName.toString() }
        return out
    }
    private val File_sep = ", "

    /** Catalog drivers the catalog's own file name, size and SHA-256 identify in `<config>/drivers` (a stray JAR dropped there is ignored). */
    fun installedDrivers(env: Map<String, String>): List<java.nio.file.Path> = runCatching { DriverCatalog.scanInstalled(DriverCatalog.driversDir(DriverCatalog.defaultHome(env)), catalog) }.getOrDefault(emptyList())

    /** The drivers the CLI knows about. Tests replace it with entries served by a fake repository. */
    internal var catalogOverride: List<CatalogEntry>? = null
    private val catalog: List<CatalogEntry> get() = catalogOverride ?: DriverCatalog.entries

    /** Creates the downloader for [dir] (null: `<config>/drivers`). Tests replace it to point at a fake repository on 127.0.0.1. */
    internal var downloads: (java.nio.file.Path?, Map<String, String>) -> DriverDownloads = { dir, env ->
        if (dir != null) DriverDownloads.inDirectory(dir, DriverHttp.client(DriverHttp.appTrust(env))) else DriverDownloads(DriverCatalog.defaultHome(env), DriverHttp.client(DriverHttp.appTrust(env)))
    }

    private fun entryFor(name: String): CatalogEntry {
        val d = SqlDialects.byId(name) ?: throw ConfigError("unknown database '$name'. Known: ${SqlDialects.all.joinToString(", ") { it.id }}")
        return catalog.firstOrNull { it.dialect == d.id }
            ?: throw ConfigError(if (d.bundled) "${d.name} is bundled with Lighthouse: there is nothing to install" else "there is no downloadable driver for ${d.name}${d.driverSource.takeIf { it.isNotBlank() }?.let { ". Get it from $it and use --driver" }.orEmpty()}")
    }

    private fun mib(b: Long) = if (b >= 1 shl 20) "%.1f MiB".format(b / 1048576.0) else "%.0f KiB".format(b / 1024.0)

    fun driverList(out: PrintStream, env: Map<String, String>, dir: java.nio.file.Path? = null): Int {
        val d = dir ?: DriverCatalog.driversDir(DriverCatalog.defaultHome(env))
        out.println("%-12s %-32s %-14s %-14s %s".format("ID", "NAME", "VERSION", "STATE", "SOURCE"))
        for (dl in SqlDialects.all.filter { it.bundled && it.driverClass.isNotEmpty() && it.id != "cockroachdb" })
            out.println("%-12s %-32s %-14s %-14s %s".format(dl.id, dl.name, "", "bundled", "built in"))
        for (e in catalog) {
            val state = when {
                !e.downloadable -> "manual"
                DriverCatalog.looksInstalled(d, e) && e.files.all { DriverCatalog.matches(d.resolve(it.fileName), it) } -> "installed"
                DriverCatalog.looksInstalled(d, e) -> "modified"
                else -> "not installed"
            }
            out.println("%-12s %-32s %-14s %-14s %s".format(e.dialect, e.name, e.version, state, if (e.downloadable) DriverCatalog.BASE_URL + e.main!!.repositoryPath.substringBeforeLast('/') + "/" else e.manualUrl))
        }
        out.println()
        out.println("Drivers folder: $d")
        out.println("`lh run` and `lh sql test` load the installed drivers of the default folder automatically; install one with `lh sql driver install <id>`.")
        return 0
    }

    fun driverInstall(out: PrintStream, err: PrintStream, env: Map<String, String>, stdin: java.io.InputStream, name: String, dir: java.nio.file.Path?, yes: Boolean, interactive: Boolean = System.console() != null): Int {
        val e = entryFor(name)
        if (!e.downloadable) throw ConfigError("${e.name} is not on Maven Central: get it from ${e.manualUrl} and use lh run --driver <jar>")
        val dl = downloads(dir, env)
        out.println("${e.name} ${e.version}")
        dl.urlsOf(e).forEach { out.println("  from:     $it") }
        for (a in e.files) { out.println("  file:     ${a.fileName}  ${mib(a.sizeBytes)}"); out.println("  sha-256:  ${a.sha256}") }
        out.println("  licence:  ${e.licenceName} (${e.licenceUrl})")
        out.println("  into:     ${dl.driversDir}")
        out.println("The driver is code from its publisher and runs inside Lighthouse with your privileges.")
        if (!yes) {
            if (!interactive) throw ConfigError("refusing to download without confirmation: this is not a terminal. Pass --yes to install ${e.name} ${e.version}.")
            out.print("Download and install? [y/N] "); out.flush()
            val answer = stdin.bufferedReader().readLine()?.trim()?.lowercase().orEmpty()
            if (answer != "y" && answer != "yes") { out.println("cancelled; nothing was downloaded"); return ExitCodes.RUNTIME_OR_USAGE }
        }
        val res = try {
            var last = -1
            dl.install(e) { p -> if (interactive) { val pct = if (p.total > 0) (p.done * 100 / p.total).toInt() else 0; if (pct != last) { last = pct; err.print("\rdownloading ${p.fileName} $pct%"); err.flush() } } }
                .also { if (interactive) err.println() }
        } catch (x: DriverDownloadException) { throw ConfigError(x.message ?: "download failed") }
        when (res) {
            is InstallResult.AlreadyInstalled -> out.println("already installed: ${res.main}")
            is InstallResult.Installed -> out.println("installed: ${res.main}")
        }
        // The same load path as `lh run`: shows right away whether the JAR works.
        try { dl.load(e); out.println("driver loaded: ${SqlDrivers.userJars().firstOrNull()?.classNames?.joinToString(", ").orEmpty()}") }
        catch (x: Exception) { err.println("warning: ${x.message}") } finally { SqlDrivers.clearUserJars() }
        out.println(if (dir == null) "`lh run` and `lh sql test` use it automatically." else "Installed outside the default drivers folder: pass it with --driver ${res.main} (or LH_JDBC_DRIVERS).")
        return 0
    }

    fun driverRemove(out: PrintStream, env: Map<String, String>, name: String, dir: java.nio.file.Path?): Int {
        val e = entryFor(name)
        if (!e.downloadable) throw ConfigError("${e.name} has no downloaded driver")
        val removed = try { downloads(dir, env).uninstall(e) } catch (x: DriverDownloadException) { throw ConfigError(x.message ?: "cannot remove") }
        if (removed.isEmpty()) out.println("${e.name} is not installed") else removed.forEach { out.println("removed: $it") }
        return 0
    }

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
        val explicit = drivers + SqlDrivers.parsePathList(env["LH_JDBC_DRIVERS"])
        val all = explicit + installedDrivers(env)
        if (all.isNotEmpty()) {
            SqlDrivers.setUserJars(all)
            val bad = SqlDrivers.lastErrors().filterKeys { k -> explicit.any { it.toString() == k } }
            bad.takeIf { it.isNotEmpty() }?.let { throw ConfigError("cannot load JDBC driver JAR(s): " + it.entries.joinToString("; ") { e -> "${e.key}: ${e.value}" }) }
        }
        try {
            val password = when {
                passwordEnv != null -> env[passwordEnv] ?: throw ConfigError("environment variable $passwordEnv is not set")
                passwordStdin -> stdin.bufferedReader().readLine().orEmpty()
                else -> System.console()?.let { c -> user?.let { String(c.readPassword("Password for $user (empty for none): ") ?: CharArray(0)) } }.orEmpty()
            }
            val r = SqlConnectionTest.test(url, user.orEmpty(), password, safety = lh.sql.SqlSafety.Context(trusted = true, allowCode = allowCode, commandLine = true))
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


class SqlDriver : CliktCommand(name = "driver") {
    override fun help(context: Context) = "Download, list and remove JDBC drivers that are not bundled (MySQL, MariaDB, Oracle, Db2, ...). Drivers go to <config>/drivers (the per-user folder, LH_HOME or ~/.lighthouse); `lh run` and `lh sql test` load the ones that are exactly a catalog download. Nothing is downloaded unless you run `install`."
    override fun run() = Unit
}

class SqlDriverList : CliktCommand(name = "list") {
    override fun help(context: Context) = "List the bundled drivers and the catalog of downloadable ones with their installed state."
    private val dir by option("--dir", help = "drivers folder to inspect (default: <config>/drivers)").path(canBeFile = false)
    override fun run() { SqlService.driverList(System.out, System.getenv(), dir) }
}

class SqlDriverInstall : CliktCommand(name = "install") {
    override fun help(context: Context) = "Download a JDBC driver from Maven Central, verify its SHA-256 and install it. Asks for confirmation on a terminal; elsewhere --yes is required."
    private val database by argument("database", help = "database id or alias from `lh sql driver list` (mysql, mariadb, oracle, db2, ...)")
    private val dir by option("--dir", help = "install into this folder instead of <config>/drivers (then pass the JAR with --driver)").path(canBeFile = false)
    private val yes by option("--yes", "-y", help = "do not ask for confirmation").flag()
    override fun run() { val c = SqlService.driverInstall(System.out, System.err, System.getenv(), System.`in`, database, dir, yes); if (c != 0) throw ProgramResult(c) }
}

class SqlDriverRemove : CliktCommand(name = "remove") {
    override fun help(context: Context) = "Delete a downloaded driver from the drivers folder."
    private val database by argument("database", help = "database id or alias")
    private val dir by option("--dir", help = "drivers folder (default: <config>/drivers)").path(canBeFile = false)
    override fun run() { SqlService.driverRemove(System.out, System.getenv(), database, dir) }
}

fun sqlCommand(): CliktCommand = Sql().subcommands(SqlDialectsCommand(), SqlUrl(), SqlTest(), SqlDriver().subcommands(SqlDriverList(), SqlDriverInstall(), SqlDriverRemove()))
