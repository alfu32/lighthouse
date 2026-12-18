package lh.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple as multipleArgs
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.split
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import com.github.ajalt.clikt.parameters.types.path
import lh.importers.Importers
import lh.importers.Severity
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Root command. Subcommands: run, doctor, version, import, mock. */
class Lh : CliktCommand() {
    override fun help(context: Context) = "Lighthouse: API client, test runner and mock server"
    private val proxyOpts by ProxyOptionGroup()
    override fun run() { ProxyService.install(proxyOpts) }
}

class Run : CliktCommand() {
    override fun help(context: Context) = "Run a collection headlessly. Exit codes: 0 pass, 1 test/request failures, 2 runtime or usage error, 3 configuration error."

    private val path by argument("collection", help = "collection folder (contains lighthouse.yaml)").path(mustExist = true, canBeFile = false)
    private val env by option("--env", "-e", help = "environment name")
    private val iterations by option("--iterations", "-n", help = "number of iterations (default: data rows, or 1)").int()
    private val data by option("--data", "-d", help = "CSV/TSV/JSON iteration data file").path(mustExist = true, canBeDir = false)
    private val delay by option("--delay", help = "delay between requests in ms").long().default(0)
    private val bail by option("--bail", help = "stop after the first failing request").flag()
    private val timeout by option("--timeout", help = "per-request timeout in ms").long()
    private val reporter by option("--reporter", "-r", help = "console, json, junit, html, tap or github (repeatable, or comma separated)").split(",").multiple()
    private val out by option("--out", "-o", help = "directory for non-console reports").path()
    private val vars by option("--var", help = "variable name=value (repeatable)").multiple()
    private val globalsFile by option("--globals", help = "YAML file of global variables (the shape of an environment file; secret values need LH_MASTER_KEY). The desktop app's globals file is never read implicitly").path(mustExist = true, canBeDir = false)
    private val folder by option("--folder", help = "run only this folder (path or name)")
    private val request by option("--request", help = "run only this request (path or name)")
    private val seed by option("--seed", help = "seed for dynamic variables").long()
    private val trust by option("--trust", help = "trust the collection: scripts run and SQL requests may open files outside it and, with allowCodeExecution, use database features that run code (or set LH_TRUST=1)").flag()
    private val secretsFile by option("--secrets-file", help = "KEY=VALUE file with CI secrets (also LH_SECRET_<NAME> env vars)").path(mustExist = true, canBeDir = false)
    private val oauthCallbackUrl by option("--oauth-callback-url", help = "redirected URL for the authorization code flow without a browser; `-` prints the authorization URL and reads the redirected URL from standard input")
    private val openBrowser by option("--open-browser", help = "open the system browser for interactive OAuth").flag()
    private val insecure by option("--insecure", "-k", help = "do not verify TLS certificates (or LH_TLS_INSECURE=1); reports carry a warning").flag()
    private val cacert by option("--cacert", help = "extra trusted certificate file or directory: PEM, DER, PKCS#7, PKCS#12, JKS (repeatable; or LH_CACERT)").path().multiple()
    private val noSystemTrustStore by option("--no-system-trust-store", help = "do not use the operating system's certificate store").flag()
    private val requireTlsVerify by option("--require-tls-verify", help = "refuse to run (exit 3) when certificate verification is disabled for any request").flag()
    private val verbose by option("--verbose", "-v", help = "print every sent request and response head to stderr, curl style (> and < prefixes; secrets masked)").flag()
    private val reportBodies by option("--report-bodies", help = "JSON report: include the (masked) request body of every sent exchange; headers are always included").flag()
    private val compat by option("--compat", help = "script shims: auto (detect pm./bru. use), none, all, pm, bru").default("auto")
    private val scripts by option("--scripts", help = "directory of global script libraries: require('x') finds *.js there after the collection's and folders' _scripts/ libraries, require('global:x') only there. The desktop app's own folder is never read implicitly").path(mustExist = true, canBeFile = false)
    private val keepass by option("--keepass", help = "KeePass database (.kdbx) resolving {{kp:Group/Entry#Field}} (repeatable); unlock with LH_KEEPASS_PASSWORD, --keepass-password-file or --keepass-password-stdin").path(mustExist = true, canBeDir = false).multiple()
    private val keepassKeyFile by option("--keepass-keyfile", help = "KeePass key file (or LH_KEEPASS_KEYFILE)").path()
    private val keepassPasswordFile by option("--keepass-password-file", help = "file whose first line is the KeePass master password (chmod 600)").path()
    private val keepassPasswordStdin by option("--keepass-password-stdin", help = "read the KeePass master password from the first line of stdin").flag()
    private val drivers by option("--driver", help = "JDBC driver JAR for sql requests (repeatable; also the LH_JDBC_DRIVERS path list). The JAR runs inside this process with your privileges; drivers are never read from a collection").path(mustExist = true, canBeDir = false).multiple()
    private val withMock by option("--with-mock", help = "start this *.mock.yaml before the run and stop it after (repeatable); its URL is {{mock.<name>.url}}").path(mustExist = true, canBeDir = false).multiple()

    private val withIdp by option("--with-idp", help = "start a mock OAuth/OIDC provider from this config before the run and stop it after; endpoints are {{idp.issuer}}, {{idp.token_url}}, {{idp.authorization_url}}, ...").path(mustExist = true, canBeDir = false)
    private val proxyOpts by ProxyOptionGroup()
    private val parallel by option("--parallel", help = "run top-level folders concurrently with N workers; each folder gets isolated variables (default 1)").int().default(1)
    private val parallelRequests by option("--parallel-requests", help = "run individual requests concurrently with N workers, each with isolated variables; refused when a script uses setNextRequest or writes variables (default 1)").int().default(1)

    override fun run() {
        if (proxyOpts.isSet()) ProxyService.install(proxyOpts)
        val reporter = reporter.flatten().map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        reporter.firstOrNull { it !in setOf("console", "json", "junit", "html", "tap", "github") }?.let { throw UsageError("unknown reporter '$it' (console, json, junit, html, tap, github)") }
        val parsedVars = vars.associate { kv ->
            if (!kv.contains('=')) throw UsageError("--var expects name=value, got '$kv'")
            kv.substringBefore('=') to kv.substringAfter('=')
        }
        val code = RunService.execute(
            RunConfig(
                path, env, iterations, data, delay, bail, timeout, reporter.ifEmpty { listOf("console") }, out, parsedVars,
                folder, request, seed, trust, secretsFile, oauthCallbackUrl, openBrowser, insecure, compat, withMock,
                KeePassOptions(keepass, keepassKeyFile, keepassPasswordFile, keepassPasswordStdin),
                withIdp = withIdp, parallel = parallel, parallelRequests = parallelRequests,
                scripts = scripts, cacerts = cacert, noSystemTrustStore = noSystemTrustStore, requireTlsVerify = requireTlsVerify, verbose = verbose, reportBodies = reportBodies, globals = globalsFile, drivers = drivers,
            ),
        )
        if (code != 0) throw ProgramResult(code)
    }
}

class Doctor : CliktCommand() {
    override fun help(context: Context) = "Check the JVM, native libraries and cache directories (FR-RUN-11)"
    override fun run() {
        val report = try { lh.script.quickjs.QuickJsScriptEngine.doctor() } catch (e: Throwable) {
            echo("native doctor could not run: ${e.message}", err = true); throw ProgramResult(ExitCodes.RUNTIME_OR_USAGE)
        }
        echo(report.render())
        TlsService.doctorLines(System.getenv()).forEach { echo(it) }
        ProxyService.doctorLines().forEach { echo(it) }
        SqlService.doctorLines(System.getenv()).forEach { echo(it) }
        if (!report.ok) throw ProgramResult(ExitCodes.RUNTIME_OR_USAGE)
    }
}

class Version : CliktCommand() {
    override fun help(context: Context) = "Print the version"
    override fun run() = echo("lh ${Versions.current()}")
}

object Versions {
    fun current(): String = Versions::class.java.`package`?.implementationVersion ?: "0.1.0-dev"
}

class Import : CliktCommand() {
    override fun help(context: Context) = "Import a Postman, Insomnia, Bruno, OpenAPI 3, WSDL, HAR or cURL file into a new Lighthouse collection"
    private val file by argument("file").path(mustExist = true, canBeDir = true)
    private val out by option("--out", "-o", help = "target collection folder").path().default(Path.of("imported-collection"))
    private val keepHeaders by option("--keep-headers", help = "HAR: keep browser-added headers (Host, Content-Length, Connection, Accept-Encoding, sec-*)").flag()
    private val keepCookies by option("--keep-cookies", help = "HAR: keep Cookie headers (their values become secret variables)").flag()
    private val onlyXhr by option("--only-xhr", help = "HAR: keep only XHR/fetch/WebSocket/EventSource entries").flag()
    private val mime by option("--mime", help = "HAR: keep entries whose response MIME type matches this glob (repeatable), e.g. application/json").multiple()
    private val urlPattern by option("--url-pattern", help = "HAR: keep entries whose URL matches this regular expression")
    private val host by option("--host", help = "HAR: keep entries for this host (repeatable; *.example.com allowed)").multiple()
    private val status by option("--status", help = "HAR: keep entries with this response status (repeatable), e.g. 200, 2xx").multiple()
    private val includeStatic by option("--include-static", help = "HAR: keep images, fonts, stylesheets and scripts (skipped by default)").flag()
    private val dedupe by option("--dedupe", help = "HAR: merge identical requests; their responses become extra examples").flag()
    private val flat by option("--flat", help = "HAR: one flat list in capture order instead of folders by page or host").flag()
    private val noResponses by option("--no-responses", help = "HAR: do not save the captured responses as examples").flag()
    private val allowRefsOutside by option("--allow-refs-outside", help = "OpenAPI/Swagger: also read file \$refs that resolve outside the spec's directory (off by default)").flag()
    private val allowRemoteRefs by option("--allow-remote-refs", help = "OpenAPI/Swagger: fetch http(s) \$ref targets (relative file refs are always read; remote ones are off by default)").flag()

    override fun run() {
        val har = lh.importers.HarOptions(
            keepAllHeaders = keepHeaders, keepCookies = keepCookies, onlyXhr = onlyXhr, mimeTypes = mime, urlPattern = urlPattern, hosts = host,
            statuses = status, includeStatic = includeStatic, dedupe = dedupe, flat = flat, includeResponses = !noResponses,
        )
        val result = Importers.import(file, har, lh.importers.OpenApiOptions(allowRemoteRefs = allowRemoteRefs, allowRefsOutside = allowRefsOutside))
        result.diagnostics.forEach { echo("${it.severity.name.lowercase()}: ${it.where}: ${it.message}", err = true) }
        if (result.hasErrors && result.collection == null && result.environments.isEmpty()) throw ProgramResult(ExitCodes.CONFIG)
        val written = ImportWriter.write(result, out) { echo(it, err = true) }
        echo("imported ${written.requests} request(s), ${written.environments} environment(s) into $out (${result.diagnostics.count { it.severity == Severity.WARNING }} warning(s))")
    }
}

/** Runs [block] with a latch that is released by Ctrl+C / SIGTERM; the hook waits for [done] so cleanup (registry, sockets) completes. */
private fun <T> untilInterrupted(block: (stop: CountDownLatch, done: CountDownLatch) -> T): T {
    val stop = CountDownLatch(1)
    val done = CountDownLatch(1)
    val hook = Thread({ stop.countDown(); done.await(5, TimeUnit.SECONDS) }, "lh-shutdown")
    Runtime.getRuntime().addShutdownHook(hook)
    try { return block(stop, done) } finally { runCatching { Runtime.getRuntime().removeShutdownHook(hook) } }
}

class Mock : CliktCommand(name = "mock") {
    override fun help(context: Context) = "Run and manage mock servers (*.mock.yaml, saved examples, OpenAPI) and the mock OAuth/OIDC provider"
    override fun run() = Unit
}

class MockRun : CliktCommand(name = "run") {
    override fun help(context: Context) = "Serve a mock in the foreground until Ctrl+C; every request is logged to stdout"
    private val file by argument("file", help = "mock definition (*.mock.yaml); with --from-examples a collection folder or an OpenAPI/Postman/Insomnia document").path(mustExist = true, canBeDir = true)
    private val noWatch by option("--no-watch", help = "do not hot-reload when the file changes").flag()
    private val daemon by option("--daemon", help = "register in ~/.lighthouse/run/mocks.json (used by `mock start`)").flag()
    private val overrides by MockOverrides()

    override fun run() {
        val code = untilInterrupted { stop, done -> MockService.serve(file, System.out, System.err, stop, daemon, !noWatch, done = done, options = overrides.toOptions()) }
        if (code != 0) throw ProgramResult(code)
    }
}

class MockStart : CliktCommand(name = "start") {
    override fun help(context: Context) = "Start a mock in the background (a detached JVM of this application) and register it"
    private val file by argument("file", help = "mock definition (*.mock.yaml); with --from-examples a collection folder or an OpenAPI/Postman/Insomnia document").path(mustExist = true, canBeDir = true)
    private val overrides by MockOverrides()
    override fun run() { MockService.start(file, System.out, options = overrides.toOptions()) }
}

class MockStop : CliktCommand(name = "stop") {
    override fun help(context: Context) = "Stop background mocks by name (or --all)"
    private val names by argument("name").multipleArgs()
    private val all by option("--all", help = "stop every background mock").flag()
    override fun run() {
        if (names.isEmpty() && !all) throw UsageError("give a mock name or --all")
        MockService.stop(names, all, System.out)
    }
}

class MockStatusCommand : CliktCommand(name = "status") {
    override fun help(context: Context) = "List background mocks"
    override fun run() { MockService.status(System.out) }
}

class MockLogs : CliktCommand(name = "logs") {
    override fun help(context: Context) = "Show the request log of a background mock"
    private val name by argument("name")
    private val lines by option("--lines", "-n", help = "number of lines").int().default(50)
    private val follow by option("--follow", "-f", help = "keep printing new lines").flag()
    override fun run() {
        untilInterrupted { stop, done -> try { MockService.logs(name, lines, follow, System.out, stop) } finally { done.countDown() } }
    }
}

fun rootCommand(): CliktCommand = Lh().subcommands(Run(), Doctor(), Version(), Import(), Export(), Mock().subcommands(MockRun(), MockStart(), MockStop(), MockStatusCommand(), MockLogs(), MockIdpCommand(), MockGenerate()), genCommand(), tlsCommand(), netCommand(), sqlCommand(), proxyCommand())

/** Parses [args] and returns the process exit code with the exit-code contract applied. */
fun runCli(args: Array<String>): Int = try {
    lh.net.ProxyContext.enableSystemProxies() // before the JDK's default ProxySelector is first used
    rootCommand().parse(args.toList())
    ExitCodes.OK
} catch (e: ProgramResult) {
    e.statusCode
} catch (e: ConfigError) {
    System.err.println("error: ${e.message}"); ExitCodes.CONFIG
} catch (e: UsageError) {
    System.err.println(e.context?.command?.getFormattedHelp(e) ?: "usage error: ${e.message}"); ExitCodes.RUNTIME_OR_USAGE
} catch (e: com.github.ajalt.clikt.core.PrintHelpMessage) {
    // `--help` is not an error (it used to print "error: null" and exit 2); bare `lh` asks for help with error=true.
    val help = e.context?.command?.getFormattedHelp() ?: ""
    if (e.error) { System.err.println(help); ExitCodes.RUNTIME_OR_USAGE } else { println(help); ExitCodes.OK }
} catch (e: com.github.ajalt.clikt.core.PrintMessage) {
    if (e.printError) { System.err.println(e.message); ExitCodes.RUNTIME_OR_USAGE } else { println(e.message); ExitCodes.OK }
} catch (e: com.github.ajalt.clikt.core.CliktError) {
    System.err.println("error: ${e.message}"); ExitCodes.RUNTIME_OR_USAGE
} catch (e: Exception) {
    System.err.println("error: ${e.message ?: e::class.simpleName}"); ExitCodes.RUNTIME_OR_USAGE
}
