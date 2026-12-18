package lh.cli

import kotlinx.coroutines.runBlocking
import lh.auth.NoBrowserLauncher
import lh.auth.SystemBrowserLauncher
import lh.exec.ExecEvent
import lh.http.HttpEngineConfig
import lh.report.ConsoleReporter
import lh.report.HtmlReporter
import lh.report.JUnitReporter
import lh.report.JsonReporter
import lh.report.Reporter
import lh.runner.AuthApplier
import lh.runner.DataFileException
import lh.runner.DataFiles
import lh.runner.CompatMode
import lh.runner.EngineHttpBridge
import lh.runner.EngineTokenHttp
import lh.runner.Engines
import lh.runner.NoScriptHooks
import lh.runner.OAuthRuntime
import lh.runner.Plan
import lh.runner.PlanException
import lh.runner.Planner
import lh.runner.RunOptions
import lh.runner.Runner
import lh.runner.ScriptHooks
import lh.runner.ScriptSessionHooks
import lh.script.quickjs.QuickJsScriptEngine
import lh.storage.CollectionNotFoundException
import lh.storage.CollectionRepository
import lh.storage.Diagnostic
import lh.storage.EnvironmentRepository
import lh.storage.GlobalsStore
import lh.vars.EnvFile
import lh.vars.EnvKeyProvider
import lh.vars.SecretCipher
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

data class RunConfig(
    val path: Path,
    val env: String? = null,
    val iterations: Int? = null,
    val data: Path? = null,
    val delayMs: Long = 0,
    val bail: Boolean = false,
    val timeoutMs: Long? = null,
    val reporters: List<String> = listOf("console"),
    val out: Path? = null,
    val vars: Map<String, String> = emptyMap(),
    val folder: String? = null,
    val request: String? = null,
    val seed: Long? = null,
    val trust: Boolean = false,
    val secretsFile: Path? = null,
    val oauthCallbackUrl: String? = null,
    val openBrowser: Boolean = false,
    val insecure: Boolean = false,
    /** `auto`, `none`, `all`, `pm`, `bru` or a comma list: which script compatibility shims to load. */
    val compat: String = "auto",
    /** Mock definitions started before the run and stopped after it. */
    val withMock: List<Path> = emptyList(),
    /** KeePass databases whose entries resolve `{{kp:Group/Entry#Field}}`. */
    val keepass: KeePassOptions = KeePassOptions(),
    /** Mock OAuth/OIDC provider config started before the run; its endpoints are `{{idp.issuer}}`, `{{idp.token_url}}`, ... */
    val withIdp: Path? = null,
    /** Run top-level folders concurrently with this many workers (1 = sequential). See [ParallelRuns]. */
    val parallel: Int = 1,
    /** `--parallel-requests N`: every request is its own isolated group (refused when scripts make requests depend on each other). */
    val parallelRequests: Int = 1,
    /** `--cacert`: extra trusted certificate files or directories for this run (FR-TLS-06). */
    val cacerts: List<Path> = emptyList(),
    /** `--no-system-trust-store`. */
    val noSystemTrustStore: Boolean = false,
    /** `--require-tls-verify`: a run in which any request has verification disabled is refused with exit code 3. */
    val requireTlsVerify: Boolean = false,
    /** `-v/--verbose`: every sent request and response head, curl style (`> ` / `< `), on stderr, secrets masked. */
    val verbose: Boolean = false,
    /** `--report-bodies`: the JSON report also carries the (masked, capped) request bodies of every exchange. */
    val reportBodies: Boolean = false,
    /** `--globals FILE`: global variables (environment-shaped YAML). Never read implicitly. */
    val globals: Path? = null,
    /** `--scripts DIR`: global script libraries (`require('x')` falls back to them, `global:x`). Never defaults to the desktop app's folder. */
    val scripts: Path? = null,
    /** `--driver JAR` (repeatable): extra JDBC driver JARs for `sql` requests, added to the ones in LH_JDBC_DRIVERS. Never read from a collection. */
    val drivers: List<Path> = emptyList(),
)

/** `lh run` without Clikt: testable, no AWT/Swing anywhere (FR-RUN-06). Returns the process exit code. */
object RunService {
    private const val SECRET_PREFIX = "LH_SECRET_"
    private const val EXIT_CONFIG = 3

    fun execute(
        cfg: RunConfig, out: PrintStream = System.out, err: PrintStream = System.err,
        environment: Map<String, String> = System.getenv(), stdin: java.io.InputStream = System.`in`,
    ): Int {
        val repo = CollectionRepository()
        val collection = try { repo.load(cfg.path) } catch (e: CollectionNotFoundException) { throw ConfigError(e.message ?: "collection not found: ${cfg.path}") }
        collection.diagnostics.forEach { err.println("${if (it.severity == Diagnostic.Severity.ERROR) "error" else "warning"}: ${it.path}: ${it.message}") }
        // A file that cannot be read is not run, and it must not look like a pass: the IDE tolerates it, a headless run (CI) does not.
        val unreadable = collection.diagnostics.count { it.severity == Diagnostic.Severity.ERROR }

        val cipher = SecretCipher(EnvKeyProvider(environment))
        val envRepo = EnvironmentRepository(cipher = cipher)
        val environmentModel = cfg.env?.let { name ->
            val names = envRepo.list(collection.root)
            val match = names.firstOrNull { it.equals(name, ignoreCase = true) }
                ?: throw ConfigError("unknown environment '$name' (available: ${names.joinToString(", ").ifEmpty { "none" }})")
            val loaded = try { envRepo.load(collection.root, match) } catch (e: Exception) { throw ConfigError("cannot read environment '$match': ${e.message}") }
            if (loaded.secretsLocked) err.println("warning: environment '$match' has secret variables that could not be decrypted (set LH_MASTER_KEY); they are empty")
            loaded.environment
        }

        val globals: Map<String, String> = cfg.globals?.let { f ->
            val loaded = GlobalsStore.read(f, envRepo)
            if (loaded.unreadable) throw ConfigError(loaded.warning ?: "cannot read globals file $f")
            if (loaded.secretsLocked) err.println("warning: globals file $f has secret variables that could not be decrypted (set LH_MASTER_KEY); they are empty")
            loaded.vars.filter { it.enabled }.associate { it.key to it.value }
        }.orEmpty()
        val secretGlobals: Set<String> = cfg.globals?.let { f -> GlobalsStore.read(f, envRepo).vars.filter { it.secret && it.enabled }.map { it.key }.toSet() }.orEmpty()

        val secrets = LinkedHashMap<String, String>()
        environment.forEach { (k, v) -> if (k.startsWith(SECRET_PREFIX) && k.length > SECRET_PREFIX.length) secrets[k.removePrefix(SECRET_PREFIX)] = v }
        cfg.secretsFile?.let { f ->
            if (!Files.isRegularFile(f)) throw ConfigError("secrets file not found: $f")
            secrets.putAll(EnvFile.parse(Files.readString(f)))
        }

        val data = try { cfg.data?.let(DataFiles::load).orEmpty() } catch (e: DataFileException) { throw ConfigError(e.message ?: "bad data file") }
        val plan: Plan = try { Planner.plan(collection, cfg.folder, cfg.request) } catch (e: PlanException) { throw ConfigError(e.message ?: "nothing to run") }

        val trusted = cfg.trust || environment["LH_TRUST"] == "1"
        val compatMode = try { CompatMode.parse(cfg.compat) } catch (e: IllegalArgumentException) { throw ConfigError(e.message ?: "bad --compat") }
        // TLS trust (FR-TLS): app settings < collection < folders < request < command line. `basePolicy` serves calls that belong
        // to no single request (OAuth token and discovery calls, requests sent by scripts).
        val tlsOptions = TlsService.withEnvironment(TlsCliOptions(cfg.insecure, cfg.cacerts, cfg.noSystemTrustStore), environment)
        val tlsOverride = TlsService.overrideLayer(tlsOptions)
        val tlsApp = TlsService.appLayer(environment)
        val tlsExtra = listOfNotNull(tlsOverride?.let { lh.tls.TlsLayer(it, null, "command line") })
        val basePolicy = try {
            lh.tls.TlsLayers.resolve(lh.storage.TlsInheritance.layers(collection.root, collection.config, emptyList(), null, tlsApp) + tlsExtra)
        } catch (e: IllegalArgumentException) { throw ConfigError(e.message ?: "invalid TLS settings") }
        if (cfg.requireTlsVerify) {
            val off = plan.items.mapNotNull { item ->
                val x = try { lh.storage.TlsInheritance.explain(collection, item.path, extra = tlsExtra, app = tlsApp) } catch (e: IllegalArgumentException) { throw ConfigError(e.message ?: "invalid TLS settings") }
                if (x.policy.verify) null else item.path to x.verifyOrigin
            }
            if (off.isNotEmpty()) throw ConfigError(
                "--require-tls-verify: TLS certificate verification is disabled for ${off.size} request(s), e.g. ${off.first().first} (set by ${off.first().second}); nothing was run",
            )
        }
        val explicitDrivers = cfg.drivers + lh.sql.SqlDrivers.parsePathList(environment["LH_JDBC_DRIVERS"])
        // Drivers installed with `lh sql driver install` (exact catalog downloads in <config>/drivers) are loaded without a flag.
        val driverJars = explicitDrivers + SqlService.installedDrivers(environment)
        if (driverJars.isNotEmpty()) {
            lh.sql.SqlDrivers.setUserJars(driverJars)
            lh.sql.SqlDrivers.lastErrors().filterKeys { k -> explicitDrivers.any { it.toString() == k } }.takeIf { it.isNotEmpty() }?.let { bad -> throw ConfigError("cannot load JDBC driver JAR(s): " + bad.entries.joinToString("; ") { "${it.key}: ${it.value}" }) }
        }
        val engines = Engines.default(HttpEngineConfig(trust = basePolicy, cookieStore = lh.http.InMemoryCookieStore()))
        var scriptEngine: QuickJsScriptEngine? = null
        var mocks: MockHost? = null
        var keepass: KeePassSession? = null
        var idp: lh.idp.MockIdp? = null
        try {
            keepass = KeePassSession.open(cfg.keepass, environment, stdin) { err.println("warning: $it") }
            val mockVars = LinkedHashMap<String, String>()
            if (cfg.withMock.isNotEmpty()) {
                // Mock JS handlers are scripts too: they only run when the collection is trusted.
                val host = MockHost(allowScripts = trusted, watch = false).also { mocks = it }
                cfg.withMock.forEach { f ->
                    val st = host.start(f)
                    err.println("mock '${st.name}' started at ${st.baseUrl}")
                    mockVars["mock.${st.name}.url"] = st.baseUrl.orEmpty()
                    mockVars.putIfAbsent("mockUrl", st.baseUrl.orEmpty())
                }
            }
            cfg.withIdp?.let { f ->
                val started = IdpService.startIdp(IdpService.load(f, null), f.toAbsolutePath().parent).also { idp = it }
                err.println("mock IdP started at ${started.baseUrl} (issuer ${started.endpoints.issuer})")
                mockVars.putAll(IdpService.variables(started))
                started.tlsMaterial?.let { m -> err.println("mock IdP serves HTTPS (certificate SHA-256 ${m.sha256}): trust the certificate of its tls block with --cacert FILE${if (m.generated) ", or use --insecure (a generated certificate cannot be exported before the run; set tls.cert and tls.key in the IdP config)" else ""}") }
                if (!started.config.autoApprove) err.println("note: the IdP config has autoApprove off; interactive grants (authorization code, device) will wait for a person")
            }
            if (cfg.parallel < 1) throw ConfigError("--parallel must be 1 or more")
            if (cfg.parallelRequests < 1) throw ConfigError("--parallel-requests must be 1 or more")
            if (cfg.parallelRequests > 1 && cfg.parallel > 1) throw ConfigError("use either --parallel (folders) or --parallel-requests (requests), not both")
            if (cfg.parallelRequests > 1) ParallelRuns.requestLevelProblem(plan)?.let { throw ConfigError(it) }
            val workers = maxOf(cfg.parallel, cfg.parallelRequests)
            val hooks: ScriptHooks = if (!trusted) NoScriptHooks else try {
                val se = QuickJsScriptEngine(poolSize = workers.coerceIn(1, 16)).also { scriptEngine = it }
                ScriptSessionHooks(se, EngineHttpBridge(engines.getValue("http")), compatMode, globalLibraries = cfg.scripts)
            } catch (e: Throwable) {
                err.println("warning: scripting unavailable (${e.message?.lineSequence()?.firstOrNull()}); run `lh doctor`. Scripts are skipped.")
                NoScriptHooks
            }
            val oauth = OAuthRuntime(
                EngineTokenHttp(engines.getValue("http"), tls = basePolicy), collection.config.name, OAuthRuntime.storeFor(collection.root, environment),
                browser = (if (cfg.openBrowser) SystemBrowserLauncher else NoBrowserLauncher).let { b -> idp?.let { MockIdpBrowser(it, b) } ?: b },
                prompt = { err.println(it) },
                pasteCallback = cfg.oauthCallbackUrl?.let { url -> if (url == "-") ({ pasteFromStdin(err) }) else ({ url }) },
                allowInsecure = environment["LH_OAUTH_ALLOW_INSECURE"] == "1",
            )
            val options = RunOptions(
                environmentName = environmentModel?.name, iterations = cfg.iterations, data = data, delayMs = cfg.delayMs, bail = cfg.bail,
                timeoutMs = cfg.timeoutMs, vars = mockVars + cfg.vars, globals = globals, secretGlobals = secretGlobals, secrets = secrets, scriptsTrusted = trusted, seed = cfg.seed, secretProviders = keepass?.providers,
                tlsApp = tlsApp, tlsOverride = tlsOverride, proxyOverrides = ProxyService.overrides,
            )
            val bailed = java.util.concurrent.atomic.AtomicBoolean(false)
            val groupOptions = if (workers > 1 && cfg.bail) options.copy(shouldStop = { bailed.get() }) else options
            val report = try { runBlocking { ParallelRuns.run(plan, workers, cfg.parallelRequests > 1) { part ->
                Runner(engines, hooks, AuthApplier(oauth)).run(part, environmentModel, groupOptions) { ev ->
                    if (cfg.bail && ev is lh.runner.RunEvent.ItemFinished && !ev.result.passed) bailed.set(true)
                    if (cfg.verbose && ev is lh.runner.RunEvent.Exec) {
                        when (val x = ev.event) {
                            is ExecEvent.Response -> printExchanges(x.response.exchanges, err)
                            is ExecEvent.Failed -> printExchanges(x.exchanges, err)
                            else -> Unit
                        }
                    }
                }
            } } } catch (e: lh.runner.SecretResolutionException) {
                throw ConfigError(e.message ?: "secret reference could not be resolved")
            }
            emit(report, cfg, out, err)
            // reports written to files or machine formats on stdout: the warning must still be seen by a person
            if (cfg.out != null || "console" !in cfg.reporters) report.tlsWarning?.let { err.println(it) }
            if (unreadable > 0) {
                err.println("error: $unreadable file(s) in the collection could not be read and were not run (exit code $EXIT_CONFIG)")
                return maxOf(report.exitCode, EXIT_CONFIG)
            }
            return report.exitCode
        } finally {
            mocks?.close()
            runCatching { idp?.close() }
            keepass?.close()
            scriptEngine?.close()
            if (driverJars.isNotEmpty()) lh.sql.SqlDrivers.clearUserJars()
            engines.values.forEach { (it as? AutoCloseable)?.close() }
        }
    }

    /**
     * curl -v style: `> ` request line, headers and a body note, `< ` response head, one block per exchange (redirect hops and challenge
     * rounds each get theirs). The runner already masked the secrets; this never sees the originals.
     */
    internal fun printExchanges(list: List<lh.exec.Exchange>, err: PrintStream) {
        val text = buildString {
            for (x in list) {
                val q = x.request
                val target = runCatching { java.net.URI(q.url).let { u -> (u.rawPath.ifEmpty { "/" }) + (u.rawQuery?.let { "?$it" } ?: "") } }.getOrDefault(q.url)
                append("> ${q.method} $target ${q.httpVersion}\n")
                q.headers.forEach { (k, v) -> append("> $k: $v\n") }
                append(">\n")
                if (q.bodySize > 0) append("* request body: ${q.bodySize} bytes${if (q.bodyTruncated) " (shown shortened)" else ""}\n")
                val h = x.response
                if (h != null) {
                    append("< ${h.httpVersion} ${h.status} ${h.statusText}".trimEnd() + "\n")
                    h.headers.forEach { (k, v) -> append("< $k: $v\n") }
                    append("<\n")
                } else append("* no response: ${x.error ?: "none received"}\n")
                x.notes.forEach { append("* note: $it\n") }
            }
        }
        synchronized(err) { err.print(text); err.flush() }
    }

    internal fun reporter(id: String, bodies: Boolean = false): Reporter = when (id) {
        "console" -> ConsoleReporter()
        "json" -> JsonReporter(includeBodies = bodies)
        "junit" -> JUnitReporter()
        "html" -> HtmlReporter()
        "tap" -> lh.report.TapReporter()
        "github" -> lh.report.GitHubReporter()
        else -> throw ConfigError("unknown reporter '$id' (console, json, junit, html, tap, github)")
    }

    private fun emit(report: lh.report.RunReport, cfg: RunConfig, out: PrintStream, err: PrintStream) {
        val reporters = cfg.reporters.distinct().map { reporter(it, cfg.reportBodies) }
        for (r in reporters) {
            val text = r.render(report)
            if (cfg.out != null && r.id != "console") {
                Files.createDirectories(cfg.out)
                val f = cfg.out.resolve("lh-report.${r.fileExtension}")
                Files.writeString(f, text)
                err.println("wrote ${r.id} report: $f")
            } else {
                out.print(text); if (!text.endsWith("\n")) out.println()
            }
        }
    }
}

/** `--oauth-callback-url -`: the redirected URL is typed or piped in after the authorization URL has been printed (its `state` is only known to this run). */
internal suspend fun pasteFromStdin(err: java.io.PrintStream): String = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    err.println("Open the URL above, log in, then paste the address the browser ends up at (the redirected URL) and press Enter:")
    System.`in`.bufferedReader().readLine() ?: throw lh.auth.OAuthException("no_callback", "no redirected URL was given on standard input")
}
