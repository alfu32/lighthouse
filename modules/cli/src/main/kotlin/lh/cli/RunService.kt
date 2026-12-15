package lh.cli

import kotlinx.coroutines.runBlocking
import lh.auth.NoBrowserLauncher
import lh.auth.SystemBrowserLauncher
import lh.http.HttpEngineConfig
import lh.http.TlsOptions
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
        val engines = Engines.default(HttpEngineConfig(tls = TlsOptions(verify = !cfg.insecure), cookieStore = lh.http.InMemoryCookieStore()))
        var scriptEngine: QuickJsScriptEngine? = null
        var mocks: MockHost? = null
        var keepass: KeePassSession? = null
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
            val hooks: ScriptHooks = if (!trusted) NoScriptHooks else try {
                scriptEngine = QuickJsScriptEngine(poolSize = 1)
                ScriptSessionHooks(scriptEngine, EngineHttpBridge(engines.getValue("http")), compatMode)
            } catch (e: Throwable) {
                err.println("warning: scripting unavailable (${e.message?.lineSequence()?.firstOrNull()}); run `lh doctor`. Scripts are skipped.")
                NoScriptHooks
            }
            val oauth = OAuthRuntime(
                EngineTokenHttp(engines.getValue("http")), collection.config.name, OAuthRuntime.storeFor(collection.root, environment),
                browser = if (cfg.openBrowser) SystemBrowserLauncher else NoBrowserLauncher,
                prompt = { err.println(it) },
                pasteCallback = cfg.oauthCallbackUrl?.let { url -> { url } },
                allowInsecure = environment["LH_OAUTH_ALLOW_INSECURE"] == "1",
            )
            val options = RunOptions(
                environmentName = environmentModel?.name, iterations = cfg.iterations, data = data, delayMs = cfg.delayMs, bail = cfg.bail,
                timeoutMs = cfg.timeoutMs, vars = mockVars + cfg.vars, secrets = secrets, scriptsTrusted = trusted, seed = cfg.seed, secretProviders = keepass?.providers,
            )
            val report = try { runBlocking { Runner(engines, hooks, AuthApplier(oauth)).run(plan, environmentModel, options) } } catch (e: lh.runner.SecretResolutionException) {
                throw ConfigError(e.message ?: "secret reference could not be resolved")
            }
            emit(report, cfg, out, err)
            if (unreadable > 0) {
                err.println("error: $unreadable file(s) in the collection could not be read and were not run (exit code $EXIT_CONFIG)")
                return maxOf(report.exitCode, EXIT_CONFIG)
            }
            return report.exitCode
        } finally {
            mocks?.close()
            keepass?.close()
            scriptEngine?.close()
            engines.values.forEach { (it as? AutoCloseable)?.close() }
        }
    }

    internal fun reporter(id: String): Reporter = when (id) {
        "console" -> ConsoleReporter()
        "json" -> JsonReporter()
        "junit" -> JUnitReporter()
        "html" -> HtmlReporter()
        else -> throw ConfigError("unknown reporter '$id' (console, json, junit, html)")
    }

    private fun emit(report: lh.report.RunReport, cfg: RunConfig, out: PrintStream, err: PrintStream) {
        val reporters = cfg.reporters.distinct().map(::reporter)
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
