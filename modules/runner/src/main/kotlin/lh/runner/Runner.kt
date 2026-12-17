package lh.runner

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import lh.auth.AuthRequest
import lh.auth.OAuthException
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.http.HttpEngine
import lh.http.HttpEngineConfig
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.MultipartPart
import lh.report.ItemResult
import lh.report.ReportCollector
import lh.report.RunReport
import lh.storage.EffectiveRequest
import lh.storage.Inheritance
import lh.storage.ProtocolInheritance
import lh.storage.RequestItem
import lh.vars.DynamicVariables
import lh.vars.EnvFile
import lh.vars.ExternalVariableSource
import lh.vars.MapSource
import lh.vars.ProcessEnvSource
import lh.vars.Redactor
import lh.vars.PinnedDynamics
import lh.vars.Scope
import lh.vars.SecretProviders
import lh.vars.VariableContext
import lh.vars.VariableStack
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.ServiceLoader

data class RunOptions(
    val environmentName: String? = null,
    /** Iteration count. Defaults to the number of data rows, or 1 without data. */
    val iterations: Int? = null,
    val data: List<Map<String, String>> = emptyList(),
    val delayMs: Long = 0,
    val bail: Boolean = false,
    /** Polled before every request: true ends the run (parallel `--bail` stopping the other groups). */
    val shouldStop: () -> Boolean = { false },
    /** Per-request total timeout (HttpOptions.timeoutMs unless the request sets its own) and script timeout. */
    val timeoutMs: Long? = null,
    /** `--var k=v`: runtime-scope values re-applied at the start of every iteration. */
    val vars: Map<String, String> = emptyMap(),
    /** CI secrets (`LH_SECRET_*`, `--secrets-file`): runtime scope, flagged secret, masked in logs and reports. */
    val secrets: Map<String, String> = emptyMap(),
    val globals: Map<String, String> = emptyMap(),
    /** Names of [globals] that are secrets (masked in logs and reports). */
    val secretGlobals: Set<String> = emptySet(),
    /** Scripts only run for trusted collections (03 §10). */
    val scriptsTrusted: Boolean = false,
    /** The collection is trusted for SQL features that run code or touch files ([lh.sql.SqlSafety]); also true whenever [scriptsTrusted] is (one trust decision). Desktop: true for scratch requests. */
    val sqlTrusted: Boolean = false,
    /** Seed for dynamic variables (`$randomInt`, `$guid`, ...), NFR-10. */
    val seed: Long? = null,
    val maxStepsPerIteration: Int = 10_000,
    /**
     * External secret providers (`{{kp:...}}`). Their lookups join every request's variable context, every value they
     * issue is redacted from logs/errors/tests, and an unresolvable provider reference aborts the run with [SecretResolutionException].
     */
    val secretProviders: SecretProviders? = null,
    /**
     * The user's own TLS settings (`~/.lighthouse/tls.yaml`), the outermost trust layer (FR-TLS-02). Null leaves them out, which keeps
     * embedded and test runs independent of the machine; `lh run` and the desktop app pass `TlsUserConfig.layer()`.
     */
    val tlsApp: lh.tls.TlsLayer? = null,
    /** Command line overrides (`--insecure`, `--cacert`, `--no-system-trust-store`): the innermost layer, wins over every request. */
    val tlsOverride: lh.model.TlsConfig? = null,
    /**
     * Keep the unmasked twin of every sent exchange in [lh.exec.Exchange.unmasked] (the desktop's "Reveal secrets"). Off by default:
     * the exchanges of reports, scripts and the CLI are masked and never carry the originals.
     */
    val keepUnmaskedExchanges: Boolean = false,
    /** Applies a collection's `proxy` block (trust and path rules). Null: collections cannot change the proxy (embedded and test runs). */
    val proxyOverrides: lh.net.ProxyOverrideProvider? = null,
)

/** A `{{prefix:reference}}` handled by a secret provider could not be resolved (locked, ambiguous or missing). The message never contains secret values. */
class SecretResolutionException(message: String) : RuntimeException(message)

sealed interface RunEvent {
    data class IterationStarted(val iteration: Int, val count: Int) : RunEvent
    data class ItemStarted(val name: String, val iteration: Int) : RunEvent
    data class Exec(val name: String, val iteration: Int, val event: ExecEvent) : RunEvent
    data class ItemFinished(val result: ItemResult) : RunEvent
    data class Finished(val report: RunReport) : RunEvent
}

/** Engines by protocol id: every ServiceLoader-registered engine, with `http` replaced by one built from [http]. */
object Engines {
    fun default(http: HttpEngineConfig = HttpEngineConfig()): Map<String, ProtocolEngine> {
        val out = linkedMapOf<String, ProtocolEngine>()
        ServiceLoader.load(ProtocolEngine::class.java).forEach { if (it.id != "http") out[it.id] = it }
        out["http"] = HttpEngine(http)
        return out
    }
}

private const val MAX_NESTED_RUNS = 3

private data class ItemControl(val skipped: Boolean = false, val nextSet: Boolean = false, val next: String? = null)

/**
 * Runs a [Plan] (FR-RUN-01..07). Pipeline per request: inherit settings, pre-request scripts (outer to inner),
 * interpolate, apply auth, protocol engine, post-response scripts (inner to outer), declarative assertions, tests.
 * Results stream as [ExecEvent]s into the reporters' `ReportCollector`; the same code serves GUI, CLI and mocks.
 */
class Runner(
    private val engines: Map<String, ProtocolEngine>,
    private val hooks: ScriptHooks = NoScriptHooks,
    private val auth: AuthApplier = AuthApplier(),
    private val assertions: AssertionEvaluator = EngineAssertions,
    private val clock: Clock = Clock.systemUTC(),
) {
    /** Access tokens obtained for MCP servers by automatic OAuth, by server URL: later requests of the run send them right away. */
    private val mcpTokens = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Mutable run-level state: global/collection/environment scopes persist across iterations (Postman semantics). */
    private class State(val plan: Plan, environment: Environment?, options: RunOptions) {
        val providers: SecretProviders? = options.secretProviders
        val globals = LinkedHashMap(options.globals)
        val collection = LinkedHashMap<String, String>().also { m -> plan.collection.config.vars.filter { it.enabled }.forEach { m[it.key] = it.value } }
        val env = LinkedHashMap<String, String>().also { m -> environment?.vars?.filter { it.enabled }?.forEach { m[it.key] = it.value } }
        val secretNames = HashSet<String>().also { s ->
            environment?.vars?.filter { it.secret }?.forEach { s += it.key }
            plan.collection.config.vars.filter { it.secret }.forEach { s += it.key }
            s += options.secrets.keys
            s += options.secretGlobals
        }
        var runtime = LinkedHashMap<String, String>()
        @Volatile var secretFailure: SecretResolutionException? = null
        var data: Map<String, String> = emptyMap()
        val dynamic: DynamicVariables = options.seed?.let { DynamicVariables(it) } ?: DynamicVariables()
        val external: List<ExternalVariableSource> = buildList {
            options.secretProviders?.let { add(it.asExternalSource()) }
            if (plan.collection.config.allowProcessEnv) add(ProcessEnvSource())
            if (plan.collection.config.loadDotEnv) {
                val f = plan.collection.root.resolve(".env")
                if (Files.isRegularFile(f)) add(MapSource(EnvFile.parse(Files.readString(f))))
            }
        }

        /**
         * Folder-scope writes made by scripts, per folder path, for the whole run. Request-scope writes live in [Overlays.request]
         * for one execution of that request. A null value is a tombstone (the script unset a variable the file defines).
         * Neither is ever written to a file.
         */
        val folderOverlays = HashMap<String, LinkedHashMap<String, String?>>()

        private fun withOverlay(rows: List<KeyValue>, ov: Map<String, String?>): List<KeyValue> =
            if (ov.isEmpty()) rows else rows.filter { it.key !in ov } + ov.mapNotNull { (k, v) -> v?.let { KeyValue(k, it, true, k in secretNames) } }

        /** The shared builder (the same one the desktop uses), so what a send sees is what the editors show. */
        fun context(eff: EffectiveRequest, ov: Overlays = Overlays(), dynamicVars: DynamicVariables = dynamic): VariableContext = VariableStack.build(
            globals = globals,
            collection = VariableStack.rows(collection, secretNames),
            environment = VariableStack.rows(env, secretNames),
            folder = withOverlay(eff.folderVars, ov.folder),
            request = withOverlay(eff.requestVars, ov.request),
            runtime = runtime,
            iterationData = data,
            secretNames = secretNames,
            external = external,
            dynamic = dynamicVars,
        )

        fun scopeView(eff: EffectiveRequest, ov: Overlays = Overlays()): Map<Scope, Map<String, String>> = mapOf(
            Scope.GLOBAL to globals, Scope.COLLECTION to collection, Scope.ENVIRONMENT to env,
            Scope.FOLDER to withOverlay(eff.folderVars, ov.folder).filter { it.enabled }.associate { it.key to it.value },
            Scope.REQUEST to withOverlay(eff.requestVars, ov.request).filter { it.enabled }.associate { it.key to it.value },
            Scope.RUNTIME to runtime, Scope.ITERATION_DATA to data,
        ).mapValues { it.value.toMap() }

        fun apply(updates: List<VarUpdate>, ov: Overlays = Overlays()) = updates.forEach { u ->
            if (u.secret && u.value != null) secretNames += u.name
            when (u.scope) {
                Scope.FOLDER -> { ov.folder[u.name] = u.value; return@forEach }
                Scope.REQUEST -> { ov.request[u.name] = u.value; return@forEach }
                else -> {}
            }
            val m = when (u.scope) { Scope.GLOBAL -> globals; Scope.COLLECTION -> collection; Scope.ENVIRONMENT -> env; Scope.RUNTIME -> runtime; else -> null } ?: return@forEach
            if (u.value == null) m.remove(u.name) else m[u.name] = u.value
        }

        fun secretValues(ov: Overlays = Overlays()): Set<String> =
            secretNames.mapNotNull { n -> ov.request[n] ?: ov.folder[n] ?: runtime[n] ?: env[n] ?: collection[n] ?: globals[n] }.toSet() + providers?.issuedValues().orEmpty()
    }

    /** The overlays one request execution reads and writes: [folder] is shared by every request of that folder for the run. */
    private class Overlays(val folder: LinkedHashMap<String, String?> = LinkedHashMap(), val request: LinkedHashMap<String, String?> = LinkedHashMap())

    suspend fun run(plan: Plan, environment: Environment?, options: RunOptions = RunOptions(), listener: (RunEvent) -> Unit = {}): RunReport {
        val started = clock.millis()
        val state = State(plan, environment, options)
        val count = options.iterations ?: options.data.size.takeIf { it > 0 } ?: 1
        val results = mutableListOf<ItemResult>()
        var stop = false
        for (iteration in 1..count) {
            if (stop) break
            state.runtime = LinkedHashMap<String, String>().also { it.putAll(options.vars); it.putAll(options.secrets) }
            state.data = if (options.data.isEmpty()) emptyMap() else options.data[(iteration - 1) % options.data.size]
            listener(RunEvent.IterationStarted(iteration, count))
            var index = 0
            var steps = 0
            while (index in plan.items.indices && !stop) {
                if (options.shouldStop()) { stop = true; break }
                if (++steps > options.maxStepsPerIteration) {
                    results += ItemResult("(runner)", iteration = iteration, error = "iteration exceeded ${options.maxStepsPerIteration} steps (setNextRequest loop?)").also { listener(RunEvent.ItemFinished(it)) }
                    stop = true; break
                }
                val item = plan.items[index]
                listener(RunEvent.ItemStarted(item.name, iteration))
                var control = ItemControl()
                val events = flow { control = executeItem(plan, item, state, options, iteration, count) { emit(it) } }
                    .onEach { listener(RunEvent.Exec(item.name, iteration, it)) }
                val result = ReportCollector.collect(item.name, events, item.path.substringBeforeLast('/', "").ifEmpty { null }, iteration)
                results += result
                listener(RunEvent.ItemFinished(result))
                state.secretFailure?.let { throw it }
                if (!result.passed && options.bail) { stop = true; break }
                if (control.nextSet) {
                    if (control.next == null) break // setNextRequest(null) ends this iteration
                    val target = plan.indexOf(control.next!!)
                    if (target < 0) {
                        results += ItemResult("setNextRequest", iteration = iteration, error = "no request named '${control.next}'").also { listener(RunEvent.ItemFinished(it)) }
                        break
                    }
                    index = target
                } else index++
                if (options.delayMs > 0 && index in plan.items.indices) delay(options.delayMs)
            }
        }
        return RunReport(plan.collection.config.name, started, results, options.environmentName).also { listener(RunEvent.Finished(it)) }
    }

    /** `bru.runRequest(path)`: runs another request of the same collection (scripts disabled, depth-limited) and returns its response. */
    private suspend fun runNested(plan: Plan, ref: String, state: State, options: RunOptions, iteration: Int, iterations: Int, depth: Int): ScriptResponseView {
        val full = Planner.plan(plan.collection)
        val idx = full.indexOf(ref)
        if (idx < 0) throw IllegalArgumentException("runRequest: no request '$ref' in this collection")
        var response: HttpResponse? = null
        var failure: String? = null
        executeItem(full, full.items[idx], state, options, iteration, iterations, depth) { e ->
            when (e) { is ExecEvent.Response -> response = e.response; is ExecEvent.Failed -> failure = e.error; else -> {} }
        }
        val r = response ?: throw IllegalStateException("runRequest '$ref' failed: ${failure ?: "no response"}")
        return ScriptResponseView(r.status, r.statusText, r.headers, String(r.body, StandardCharsets.UTF_8), r.timings.totalMs)
    }

    private suspend fun executeItem(
        plan: Plan, item: RequestItem, state: State, options: RunOptions, iteration: Int, iterations: Int,
        nested: Int = 0,
        emit: suspend (ExecEvent) -> Unit,
    ): ItemControl {
        val eff = Inheritance.resolve(plan.collection, item.path)
        // Script writes to folder/request scope (FR-JS-14) and the dynamic variables of THIS request execution: the pre-request
        // script, the interpolated request, the post-response script and the tests all see the same `{{$guid}}`.
        val overlays = Overlays(state.folderOverlays.getOrPut(item.path.substringBeforeLast('/', "")) { LinkedHashMap() })
        val pinned = PinnedDynamics(state.dynamic)
        val authSecrets = linkedSetOf<String>() // resolved secret auth fields (passwords, signing keys) of this request
        fun redactor() = Redactor(state.secretValues(overlays) + authSecrets)
        suspend fun log(level: String, text: String) = emit(ExecEvent.Log(level, redactor().redact(text)))
        suspend fun fail(msg: String, tls: lh.exec.TlsFailure? = null): ItemControl { emit(ExecEvent.Failed(redactor().redact(msg), null, tls)); emit(ExecEvent.Completed); return ItemControl() }
        // TLS trust policy (FR-TLS-02): app settings, collection, folders, request, then command line overrides.
        fun tlsPolicyFor(request: lh.model.Request): lh.model.TlsPolicy = lh.tls.TlsLayers.resolve(
            lh.storage.TlsInheritance.layers(plan.collection, item.path, request, options.tlsApp) +
                listOfNotNull(options.tlsOverride?.let { lh.tls.TlsLayer(it, null, "command line") }),
        )
        // what scripts and OAuth calls of this request use (the final policy below may differ when a trusted-certificate path holds a variable)
        val earlyTls: lh.model.TlsPolicy? = runCatching { tlsPolicyFor(eff.request) }.getOrNull()

        val protocol = eff.request.protocol
        if (!ProtocolInheritance.hasSpec(eff.request)) return fail("request '${item.name}' has no $protocol specification")
        val engine = engines[protocol] ?: return fail("no protocol engine for '$protocol'")
        val http: HttpSpec? = eff.request.http.takeIf { protocol == "http" }
        val wired = ProtocolInheritance.supportsHeaders(protocol)

        val trusted = options.scriptsTrusted && nested == 0
        if (!options.scriptsTrusted && nested == 0 && (eff.preScripts + eff.postScripts + eff.testScripts).isNotEmpty()) log("warn", "scripts skipped: collection is not trusted (pass --trust or set LH_TRUST=1)")
        fun scriptsOf(l: List<lh.storage.ScriptSource>) = if (trusted) l else emptyList()

        var nextSet = false; var next: String? = null
        suspend fun runScripts(phase: ScriptPhase, scripts: List<lh.storage.ScriptSource>, request: ScriptRequestView, response: ScriptResponseView?, tool: ScriptToolCall? = null): ScriptOutcome? {
            if (scripts.isEmpty()) return ScriptOutcome.EMPTY
            val runRequest: (suspend (String) -> ScriptResponseView)? = if (nested >= MAX_NESTED_RUNS) null else { ref -> runNested(plan, ref, state, options, iteration, iterations, nested + 1) }
            val scriptVars = ScriptVars(
                secretNames = state.secretNames.toSet(),
                origins = mapOf(
                    Scope.GLOBAL to "global", Scope.COLLECTION to "collection", Scope.ENVIRONMENT to (options.environmentName ?: "environment"),
                    Scope.FOLDER to item.path.substringBeforeLast('/', "").ifEmpty { "collection" }, Scope.REQUEST to item.path,
                    Scope.RUNTIME to "runtime", Scope.ITERATION_DATA to "iteration data",
                ),
                nameOrigins = mapOf(Scope.FOLDER to eff.sourcedVars.filter { it.origin != "request" }.associate { it.value.key to it.origin }),
                dynamic = pinned::value,
                handlesExternal = { n -> state.external.any { it.handles(n) } },
                lookupExternal = if (state.external.isEmpty()) null else { n -> state.external.firstOrNull { it.handles(n) }?.lookup(n) },
            )
            val outcome = hooks.run(ScriptCall(
                phase, item.name, item.path, request, response, state.scopeView(eff, overlays), scripts, iteration, iterations, options.timeoutMs,
                environmentName = options.environmentName.orEmpty(), collectionRoot = plan.collection.root, runRequest = runRequest, vars = scriptVars, tls = earlyTls, aiToolCall = tool,
            ))
            // A script run to answer an `ai` tool call has no side effects: only its tool result counts.
            if (tool != null) return if (outcome.error != null) outcome.copy(toolResult = "script error: ${outcome.error}", toolFailed = true) else outcome
            state.apply(outcome.updates, overlays)
            if (outcome.updates.any { it.scope == Scope.FOLDER || it.scope == Scope.REQUEST }) {
                emit(ExecEvent.Log("console", "folder/request scope changes are not persisted: they apply to this run only"))
            }
            outcome.console.forEach { emit(ExecEvent.Log("console", redactor().redact(it))) }
            if (outcome.nextRequestSet) { nextSet = true; next = outcome.nextRequest }
            if (outcome.error != null) { emit(ExecEvent.Failed(redactor().redact("script error (${phase.name.lowercase().replace('_', '-')}): ${outcome.error}"))); return null }
            return outcome
        }

        // ---- raw request as scripts see it (variables not yet interpolated) --------------------------------
        var headers: List<KeyValue> = eff.headers.filter { it.enabled }
        var urlRaw = eff.url
        var method = ProtocolInheritance.method(eff.request)
        // HTTP: own body, else the folder/collection default when the request opts in (resolved by Inheritance); SSE keeps its own body.
        var body: Body = if (protocol == "sse") eff.request.sse?.body ?: Body.None else eff.body
        val rawView = ScriptRequestView(method, urlRaw, headers.map { it.key to it.value }, if (protocol == "sql") eff.request.sql?.sql else (body as? Body.Text)?.content)

        val pre = runScripts(ScriptPhase.PRE_REQUEST, scriptsOf(eff.preScripts), rawView, null) ?: run { emit(ExecEvent.Completed); return ItemControl(nextSet = nextSet, next = next) }
        if (pre.skip) { log("info", "request skipped by script"); emit(ExecEvent.Completed); return ItemControl(skipped = true, nextSet = nextSet, next = next) }
        pre.headers.forEach { (k, v) ->
            headers = headers.filterNot { it.key.equals(k, true) } + if (v != null) listOf(KeyValue(k, v)) else emptyList()
        }
        pre.url?.let { urlRaw = it }
        pre.method?.let { method = it }
        pre.body?.let { b -> body = (body as? Body.Text)?.copy(content = b) ?: Body.Text("text/plain", b) }
        val sqlOverride: String? = if (protocol == "sql") pre.body else null   // `lh.request.sql = "..."` in a pre-request script

        // ---- interpolate -------------------------------------------------------------------------------------
        // Eager evaluation (FR-ENV-13): every variable is expanded once here, after the pre-request script had its say, and every
        // field of this request is interpolated against the same frozen view (one `{{$guid}}` for the whole request).
        val ctx = state.context(eff, overlays, pinned).freeze()
        val unresolved = linkedSetOf<String>()
        fun i(s: String): String { val r = ctx.interpolate(s); unresolved += r.unresolved; unresolved += r.cyclic; return r.text }

        var url = if (protocol == "net" || protocol == "session") urlRaw else i(urlRaw)
        if (http != null) {
            http.pathParams.filter { it.enabled }.forEach { p -> url = UrlTools.substitutePathParam(url, p.key.removePrefix(":"), i(p.value)) }
            url = UrlTools.appendQuery(url, eff.query.filter { it.enabled }.map { i(it.key) to i(it.value) })
        }

        val resolvedHeaders = headers.map { it.copy(key = i(it.key), value = i(it.value)) }
        var resolvedBody: Body = when (val b = body) {
            Body.None -> Body.None
            is Body.Text -> Body.Text(i(b.contentType), i(b.content))
            is Body.Form -> Body.Form(b.fields.filter { it.enabled }.map { it.copy(key = i(it.key), value = i(it.value)) })
            is Body.Multipart -> Body.Multipart(b.parts.filter { it.enabled }.map { p ->
                MultipartPart(i(p.name), p.value?.let(::i), p.filePath?.let { f -> UrlTools.absolute(plan.collection.root, i(f)) }, p.contentType?.let(::i))
            })
            is Body.File -> Body.File(UrlTools.absolute(plan.collection.root, i(b.path)))
        }

        // ---- auth --------------------------------------------------------------------------------------------
        // gRPC targets are `host:port`; auth sees a synthetic http URL and cannot change the target.
        // Body-signing schemes (SigV4, OAuth 1.0, Hawk, Digest auth-int) see the exact bytes that go on the wire.
        val authBody = AuthSchemes.bodyView(eff.auth, resolvedBody)
        if (wired) resolvedBody = authBody.body
        val ar = AuthRequest(method, if (protocol == "grpc") "http://$url" else url, resolvedHeaders.map { it.key to it.value }.toMutableList(), authBody.bytes, authBody.contentType)
        val challengeAuth = http != null && AuthSchemes.isChallenge(eff.auth)
        try {
            if (wired) {
                authSecrets += lh.model.AuthSecrets.values(eff.auth).map(::i).filter { it.isNotBlank() }
                auth.apply(eff.auth, ar, ::i, opaqueBody = authBody.opaque, challengeCapable = http != null, tls = earlyTls)?.let { log("warn", it) }
                // OAuth 1.0 `body` placement appends its parameters to the form body.
                val signed = ar.body
                val rb = resolvedBody
                if (signed != null && rb is Body.Text && !signed.contentEquals(authBody.bytes)) resolvedBody = rb.copy(content = String(signed, StandardCharsets.UTF_8))
            }
        } catch (e: CancellationException) { throw e
        } catch (e: OAuthException) { return fail("auth failed: ${e.message}", tlsFailureOf(e))
        } catch (e: Exception) { return fail("auth failed: ${e.message ?: e::class.simpleName}", tlsFailureOf(e)) }

        state.providers?.let { providers ->
            val bad = unresolved.filter { n -> n.contains(':') && providers.provider(n.substringBefore(':')) != null }
            if (bad.isNotEmpty()) {
                val reasons = providers.failures().associate { it.name to it.reason }
                // The collector turns exceptions into a failed item, so remember the cause and rethrow from run().
                val failure = SecretResolutionException(bad.joinToString("\n") { n ->
                    "request '${item.name}': cannot resolve secret reference {{$n}}: ${reasons[n] ?: "entry or field not found"}"
                })
                state.secretFailure = failure
                return fail(failure.message!!)
            }
        }
        if (unresolved.isNotEmpty()) log("warn", "unresolved variable(s): ${unresolved.joinToString(", ")}")

        val finalHeaders = ar.headers.map { KeyValue(it.first, it.second) }
        val finalUrl = if (protocol == "grpc") url else ar.url
        val sent: lh.model.Request = when {
            http != null -> eff.request.copy(http = http.copy(
                method = method, url = finalUrl, headers = finalHeaders, query = emptyList(), pathParams = emptyList(),
                body = resolvedBody, options = http.options.copy(timeoutMs = http.options.timeoutMs ?: options.timeoutMs),
            ))
            else -> {
                // Every other protocol: interpolate the whole spec, then put the resolved address and headers (with auth) back.
                val base0 = SpecPaths.resolve(SpecInterpolation.interpolate(eff.request, ::i), plan.collection.root)
                val base = if (sqlOverride != null) base0.copy(sql = base0.sql?.copy(sql = i(sqlOverride))) else base0
                val wiredReq = if (wired) ProtocolInheritance.withWire(base, finalUrl, finalHeaders) else base
                if (protocol == "sse") wiredReq.copy(sse = wiredReq.sse?.copy(method = method, body = resolvedBody)) else wiredReq
            }
        }
        if (protocol == "sql") sent.sql?.let { q ->
            // the resolved password and any secret-looking URL parameter are masked in logs, errors, reports and the "sent" view
            authSecrets += listOf(q.password) + lh.sql.SqlMasking.secretsInUrl(q.connection) + q.properties.filter { lh.sql.SqlMasking.isSecretName(it.key) }.map { it.value }
            authSecrets.removeAll { it.isBlank() }
        }
        // TLS trust policy (FR-TLS-02): app settings, collection, folders, request, then command line overrides.
        val tlsPolicy = try { tlsPolicyFor(sent) } catch (e: IllegalArgumentException) { return fail(e.message ?: "invalid TLS settings") }
        if (!tlsPolicy.verify) log("warn", lh.model.TlsPolicy.VERIFY_DISABLED_WARNING)
        // `ai` conversation mode: pre-request scripts that call lh.ai.onToolCall compute tool results (re-run per tool call, see docs/ai-mcp.md).
        val toolHookScripts = if (protocol == "ai" && sent.ai?.tools?.isNotEmpty() == true) scriptsOf(eff.preScripts).filter { "onToolCall" in it.code } else emptyList()
        val toolHook = if (toolHookScripts.isEmpty()) null else lh.exec.ToolCallHandler { id, name, argsJson ->
            val o = runScripts(ScriptPhase.PRE_REQUEST, toolHookScripts, rawView, null, ScriptToolCall(id, name, argsJson))
            o?.toolResult?.let { lh.exec.ToolCallAnswer(redactor().redact(it), o.toolFailed, o.console.map { c -> redactor().redact(c) }) }
        }
        val proxyOutcome = plan.collection.config.proxy?.takeIf { !it.inherits }?.let { po -> options.proxyOverrides?.resolve(po, plan.collection.root, options.sqlTrusted || options.scriptsTrusted, ::i) }
        proxyOutcome?.note?.let { log("warn", it) }
        var resolved = ResolvedRequest(sent, ctx.snapshot(), tlsPolicy, toolHook, sqlTrusted = options.sqlTrusted || options.scriptsTrusted, collectionDir = plan.collection.root.toString(), proxy = proxyOutcome?.resolver)
        val wireUrl = finalUrl; val wireMethod = method; var wireHeaders = finalHeaders; val wireBody = resolvedBody

        // ---- send --------------------------------------------------------------------------------------------
        var response: HttpResponse? = null
        var failed = false
        var completed = false
        var priorExchanges: List<lh.exec.Exchange> = emptyList() // challenge rounds answered before the exchange being delivered
        fun maskedExchanges(own: List<lh.exec.Exchange>) =
            ExchangeMasking.mask((priorExchanges + own).mapIndexed { i, x -> x.copy(index = i + 1) }, redactor(), options.keepUnmaskedExchanges)
        val frames = StreamBody.Frames()
        val sendStarted = System.nanoTime()
        suspend fun onEvent(e: ExecEvent) {
            when (e) {
                is ExecEvent.Completed -> completed = true
                is ExecEvent.Response -> {
                    val shown = e.response.copy(exchanges = maskedExchanges(e.response.exchanges))
                    response = shown
                    // rows may contain a secret that is also a variable: the copy that reaches reports and the desktop is masked, scripts and assertions read the original
                    emit(ExecEvent.Response(if (protocol == "sql") shown.copy(body = redactor().redact(String(shown.body, StandardCharsets.UTF_8)).toByteArray(Charsets.UTF_8)) else shown))
                }
                is ExecEvent.Failed -> { failed = true; emit(ExecEvent.Failed(redactor().redact(e.error), e.cause, e.tls, maskedExchanges(e.exchanges))) }
                is ExecEvent.Log -> emit(ExecEvent.Log(e.level, redactor().redact(e.text)))
                // Streamed frames carry whatever the peer sent: mask secrets before they reach reports or the console.
                is ExecEvent.Message -> {
                    if (e.direction == Direction.IN) frames.add(e.payload)
                    // Masking rule for frames (docs/spec): what we send is masked like our logs (secret variables AND resolved auth secrets);
                    // what the server sends is shown as received, like an HTTP body, and only secret variables are masked in it.
                    val mask = if (e.direction == Direction.OUT) redactor() else Redactor(state.secretValues(overlays))
                    val shown = StreamBody.redact(e.payload, mask)
                    frames.record(e.direction, shown, e.atMs, e.meta)
                    emit(ExecEvent.Message(e.direction, shown, e.atMs, e.meta))
                }
                else -> emit(e)
            }
        }
        try {
            if (challengeAuth) {
                // Digest / NTLM: the first exchange is held back; a 401 challenge is answered once, on the same kept-alive connection.
                val first = ArrayList<ExecEvent>()
                engine.execute(resolved).collect { first += it }
                val challenge = first.firstNotNullOfOrNull { (it as? ExecEvent.Response)?.response }
                if (challenge != null && auth.answerChallenge(eff.auth, ar, ::i, challenge.status, challenge.headers)) {
                    log("info", "auth: answering the server's ${if (eff.auth is lh.model.AuthSpec.Ntlm) "NTLM" else "Digest"} challenge")
                    wireHeaders = ar.headers.map { KeyValue(it.first, it.second) }
                    priorExchanges = challenge.exchanges
                    resolved = ResolvedRequest(sent.copy(http = sent.http?.copy(headers = wireHeaders)), ctx.snapshot(), tlsPolicy)
                    engine.execute(resolved).collect { onEvent(it) }
                } else first.forEach { onEvent(it) }
            } else if (protocol == "mcp" && auth.oauth != null && sent.mcp?.oauth?.auto == true && sent.mcp?.headers.orEmpty().none { it.enabled && it.key.equals("authorization", true) }) {
                // MCP authorization: a 401 starts discovery, client registration and a token, then the request is sent once more.
                val first = ArrayList<ExecEvent>()
                val knownToken = mcpTokens[sent.mcp!!.url]
                if (knownToken != null) resolved = ResolvedRequest(sent.copy(mcp = sent.mcp!!.copy(headers = sent.mcp!!.headers + KeyValue("Authorization", "Bearer $knownToken"))), ctx.snapshot(), tlsPolicy)
                engine.execute(resolved).collect { first += it }
                val denied = first.filterIsInstance<ExecEvent.Failed>().firstNotNullOfOrNull { (it.cause as? lh.mcp.McpHttpException)?.takeIf { c -> c.status == 401 } }
                if (denied != null && knownToken != null) mcpTokens.remove(sent.mcp!!.url, knownToken)
                if (denied == null) first.forEach { onEvent(it) } else {
                    val token = try { McpOAuth(auth.oauth!!).accessToken(sent.mcp!!, denied.wwwAuthenticate, tlsPolicy) { log("info", it) } }
                    catch (e: Exception) { onEvent(ExecEvent.Failed("mcp: HTTP 401 Unauthorized; automatic OAuth failed: ${e.message}", e)); null }
                    if (token != null) {
                        mcpTokens[sent.mcp!!.url] = token
                        log("info", "mcp: retrying with the OAuth access token")
                        val retry = sent.copy(mcp = sent.mcp!!.copy(headers = sent.mcp!!.headers + KeyValue("Authorization", "Bearer $token")))
                        engine.execute(ResolvedRequest(retry, ctx.snapshot(), tlsPolicy)).collect { onEvent(it) }
                    }
                }
            } else engine.execute(resolved).collect { onEvent(it) }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) { failed = true; emit(ExecEvent.Failed(redactor().redact(e.message ?: e::class.simpleName.orEmpty()), e)) }
        if (frames.dropped > 0) log("warn", "stream: ${frames.dropped} frame(s) beyond the in-memory limit were not kept for assertions and scripts")
        // A streaming engine (subscription, SSE, ...) may finish without a summary Response: the stream itself is the result.
        if (!failed && response == null && completed) {
            val elapsed = (System.nanoTime() - sendStarted) / 1_000_000
            response = HttpResponse(200, "OK (stream)", emptyList(), ByteArray(0), lh.exec.Timings(totalMs = elapsed))
                .also { emit(ExecEvent.Response(it)) }
        }
        val r = response
        if (failed || r == null) {
            if (!failed) emit(ExecEvent.Failed("no response received"))
            emit(ExecEvent.Completed)
            return ItemControl(nextSet = nextSet, next = next)
        }

        // A negotiation session exports captured variables to the runtime scope (SessionSpec.export; header set by the session engine only).
        if (protocol == "session") state.apply(r.headers.filter { it.first.startsWith("x-session-export-") }.map { VarUpdate(Scope.RUNTIME, it.first.removePrefix("x-session-export-"), it.second) }, overlays)

        // ---- post-response, assertions, tests ------------------------------------------------------------------
        val lastSent = r.exchanges.lastOrNull()?.request
        val sentView = ScriptRequestView(
            wireMethod, if (protocol == "sql") lh.sql.SqlMasking.maskUrl(wireUrl) else wireUrl, wireHeaders.map { it.key to it.value },
            if (protocol == "sql") sent.sql?.sql else (wireBody as? Body.Text)?.content,
            sent = lastSent?.let { ScriptSentView(it.method, it.url, it.httpVersion, it.headers, if (protocol == "sql") String(it.body, StandardCharsets.UTF_8) else null) },
        )
        // Engines that stream (WebSocket, SSE, subscriptions, ...) return an empty summary body: expose the received frames
        // as a JSON array instead, so `pm.response.json()`, jsonpath/body assertions and `message-count` all see the stream.
        val streamed = if (r.body.isEmpty() && frames.list.isNotEmpty()) frames.list else null
        var sqlResult: lh.sql.SqlResult? = null
        if (protocol == "sql") sqlResult = runCatching { lh.sql.SqlResult.parse(String(r.body, StandardCharsets.UTF_8)) }.getOrNull()
        val respView = if (sqlResult != null) ScriptResponseView(
            r.status, r.statusText, r.headers, lh.sql.SqlScriptView.scriptBody(sqlResult), r.timings.totalMs, messages = lh.sql.SqlScriptView.rowTexts(sqlResult),
        ) else ScriptResponseView(
            r.status, r.statusText, r.headers, streamed?.let(StreamBody::asJsonArray) ?: String(r.body, StandardCharsets.UTF_8), r.timings.totalMs,
            messages = frames.list.map { String(it, StandardCharsets.UTF_8) }, frames = frames.all.toList(),
        )
        suspend fun emitTests(tests: List<ScriptTest>) = tests.forEach { emit(ExecEvent.TestResult(redactor().redact(it.name), it.passed, it.message?.let { m -> redactor().redact(m) })) }

        val post = runScripts(ScriptPhase.POST_RESPONSE, scriptsOf(eff.postScripts), sentView, respView)
        if (post == null) { emit(ExecEvent.Completed); return ItemControl(nextSet = nextSet, next = next) }
        emitTests(post.tests)
        emitTests(assertions.evaluate(eff.request.assertions, respView))
        // A failing SQL statement fails the request unless the request itself asserts on the outcome (status or sql-state).
        if (sqlResult != null && !sqlResult.ok && eff.request.assertions.none { it.enabled && (it.type.equals("status", true) || it.type.equals("sql-state", true)) })
            emit(ExecEvent.TestResult("sql statements succeeded", false, redactor().redact(sqlResult.error?.message ?: "SQL error")))
        val tests = runScripts(ScriptPhase.TESTS, scriptsOf(eff.testScripts), sentView, respView)
        if (tests != null) emitTests(tests.tests)
        emit(ExecEvent.Completed)
        return ItemControl(nextSet = nextSet, next = next)
    }

    /**
     * The per-message script hook of an interactive session (WebSocket, SSE): after each received message the request's inherited
     * post-response and test scripts run through the same [ScriptHooks] as a run, with that message as the response body
     * (`pm.response.text()`, `response.json()`) and as the only element of the received frames. Variables the scripts set land in
     * the same scopes a run uses (the hooks' own recording makes them visible to the app); nothing else is carried over.
     * Only trusted collections run scripts ([RunOptions.scriptsTrusted]).
     */
    fun sessionScripts(plan: Plan, item: RequestItem, environment: Environment?, options: RunOptions = RunOptions()): SessionScripts =
        SessionScripts(plan, item, environment, options)

    /** What the scripts of one received message reported. */
    data class MessageScriptResult(val console: List<String> = emptyList(), val tests: List<ScriptTest> = emptyList(), val error: String? = null) {
        companion object { val EMPTY = MessageScriptResult() }
    }

    inner class SessionScripts internal constructor(private val plan: Plan, private val item: RequestItem, environment: Environment?, private val options: RunOptions) {
        private val state = State(plan, environment, options).also { s -> s.runtime = LinkedHashMap<String, String>().also { it.putAll(options.vars); it.putAll(options.secrets) } }
        private val eff = Inheritance.resolve(plan.collection, item.path)
        private val overlays = Overlays(state.folderOverlays.getOrPut(item.path.substringBeforeLast('/', "")) { LinkedHashMap() })
        private val pinned = PinnedDynamics(state.dynamic)
        private var seq = 0

        /** True when there is anything to run for a message (scripts exist and the collection is trusted). */
        val active: Boolean get() = options.scriptsTrusted && (eff.postScripts.isNotEmpty() || eff.testScripts.isNotEmpty())

        suspend fun onMessage(text: String, atMs: Long): MessageScriptResult {
            if (!active) return MessageScriptResult.EMPTY
            val request = ScriptRequestView(ProtocolInheritance.method(eff.request), eff.url, eff.headers.filter { it.enabled }.map { it.key to it.value }, null)
            val response = ScriptResponseView(200, "OK (message ${++seq})", emptyList(), text, atMs, listOf(text))
            val console = ArrayList<String>()
            val tests = ArrayList<ScriptTest>()
            var error: String? = null
            for ((phase, scripts) in listOf(ScriptPhase.POST_RESPONSE to eff.postScripts, ScriptPhase.TESTS to eff.testScripts)) {
                if (scripts.isEmpty()) continue
                val vars = ScriptVars(
                    secretNames = state.secretNames.toSet(),
                    origins = mapOf(
                        Scope.GLOBAL to "global", Scope.COLLECTION to "collection", Scope.ENVIRONMENT to (options.environmentName ?: "environment"),
                        Scope.FOLDER to item.path.substringBeforeLast('/', "").ifEmpty { "collection" }, Scope.REQUEST to item.path,
                        Scope.RUNTIME to "runtime", Scope.ITERATION_DATA to "iteration data",
                    ),
                    dynamic = pinned::value,
                    handlesExternal = { n -> state.external.any { it.handles(n) } },
                    lookupExternal = if (state.external.isEmpty()) null else { n -> state.external.firstOrNull { it.handles(n) }?.lookup(n) },
                )
                val outcome = hooks.run(ScriptCall(
                    phase, item.name, item.path, request, response, state.scopeView(eff, overlays), scripts, 1, 1, options.timeoutMs,
                    environmentName = options.environmentName.orEmpty(), collectionRoot = plan.collection.root, vars = vars,
                ))
                state.apply(outcome.updates, overlays)
                val redact = Redactor(state.secretValues(overlays))
                outcome.console.forEach { console += redact.redact(it) }
                tests += outcome.tests
                if (outcome.error != null) { error = redact.redact("script error (${phase.name.lowercase().replace('_', '-')}): ${outcome.error}"); break }
            }
            return MessageScriptResult(console, tests, error)
        }
    }
}

internal object UrlTools {
    private fun enc(s: String) = URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20")

    /** Replaces a `:name` path segment (only in the path part, never in scheme/port or query). */
    fun substitutePathParam(url: String, name: String, value: String): String {
        val schemeEnd = url.indexOf("://").let { if (it >= 0) it + 3 else 0 }
        val pathStart = url.indexOf('/', schemeEnd).takeIf { it >= 0 } ?: return url
        val pathEnd = url.indexOfAny(charArrayOf('?', '#'), pathStart).takeIf { it >= 0 } ?: url.length
        val path = url.substring(pathStart, pathEnd).split('/').joinToString("/") { seg -> if (seg == ":$name") enc(value) else seg }
        return url.substring(0, pathStart) + path + url.substring(pathEnd)
    }

    fun appendQuery(url: String, query: List<Pair<String, String>>): String {
        if (query.isEmpty()) return url
        val frag = url.indexOf('#').takeIf { it >= 0 }
        val base = frag?.let { url.substring(0, it) } ?: url
        val tail = frag?.let { url.substring(it) }.orEmpty()
        val sep = if (base.contains('?')) (if (base.endsWith("?") || base.endsWith("&")) "" else "&") else "?"
        return base + sep + query.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" } + tail
    }

    fun absolute(root: Path, file: String): String = Path.of(file).let { if (it.isAbsolute) file else root.resolve(file).normalize().toString() }
}

/** The structured certificate failure carried by [t] or one of its causes (token and discovery calls report it on [OAuthException]). */
internal fun tlsFailureOf(t: Throwable): lh.exec.TlsFailure? {
    var c: Throwable? = t
    var depth = 0
    while (c != null && depth++ < 12) {
        (c as? OAuthException)?.tlsFailure?.let { return it }
        c = c.cause?.takeIf { it !== c }
    }
    return null
}
