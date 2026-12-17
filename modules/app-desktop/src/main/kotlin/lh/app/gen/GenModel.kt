package lh.app.gen

import lh.app.vm.AppController
import lh.app.vm.RequestTabModel
import lh.codegen.CodeGen
import lh.codegen.DefinitionExtractor
import lh.codegen.GenerationException
import lh.codegen.OAuthDefinition
import lh.codegen.ProjectWriter
import lh.codegen.SnippetOptions
import lh.codegen.SnippetTarget
import lh.codegen.Snippets
import lh.codegen.WriteSummary
import lh.model.Body
import lh.model.Request
import lh.storage.Inheritance
import lh.vars.VariableStack
import java.nio.file.Path

/**
 * "Generate code…" without Swing (FR-GEN): snippets of the active request (draft included, inheritance and variables applied)
 * and client/server/idp projects of a collection. Secrets never reach the output unless the user ticks "include secrets"
 * for a snippet; projects only ever carry placeholders.
 */
class GenModel(private val controller: AppController, generatorsDir: Path? = null) {
    private val snippets = Snippets(generatorsDir)
    private val codegen = CodeGen(generatorsDir)

    fun snippetTargets(): List<SnippetTarget> = snippets.targets()

    /** The snippet targets that apply to the tab's request: HTTP and GraphQL get the HTTP targets, gRPC, WebSocket and MQTT their own. */
    fun snippetTargets(tab: RequestTabModel?): List<SnippetTarget> {
        if (tab == null) return snippets.targets()
        // an SQL request is judged by its effective connection (collection and folder defaults, variables), so the command-line clients are only offered for their own database
        val options = if (tab.draft.sql != null) runCatching {
            val frozen = controller.variableContext(tab, withSecrets = false).freeze()
            SnippetOptions(frozen.snapshot(), frozen.variables.values.filter { it.secret }.map { it.name }.toSet())
        }.getOrDefault(SnippetOptions()) else SnippetOptions()
        val request = if (tab.draft.sql != null) runCatching { tab.draft.copy(sql = controller.effective(tab).request.sql ?: tab.draft.sql) }.getOrDefault(tab.draft) else tab.draft
        return snippets.targetsFor(request, options).ifEmpty { snippets.targets() }
    }

    /** `client`, `server`, `idp` or `infra` → target names. */
    fun projectTargets(kind: String): List<String> = codegen.targets(kind).map { it.substringAfter('/') }

    /** Snippet of the tab's current draft. Null [target] or a non-HTTP request gives an explanatory text, never an exception. */
    fun snippet(tab: RequestTabModel, target: String, includeSecrets: Boolean = false): Result<String> = runCatching {
        val eff = controller.effective(tab)
        val http = tab.draft.http
        val frozen = controller.variableContext(tab, withSecrets = includeSecrets).freeze()
        val secretNames = frozen.variables.values.filter { it.secret }.map { it.name }.toSet()
        // an SQL request carries the connection and options of its folder and collection (the draft itself only holds what was typed in it)
        val request: Request = if (http == null) tab.draft.copy(auth = eff.auth, sql = eff.request.sql ?: tab.draft.sql) else tab.draft.copy(
            http = http.copy(url = eff.url, headers = eff.headers, query = eff.query, body = if (eff.body != Body.None) eff.body else http.body),
            auth = eff.auth,
        )
        snippets.render(request, target, SnippetOptions(frozen.snapshot(), secretNames, includeSecrets, eff.auth))
    }

    /** The OAuth definition of the collection at [root] as it is on screen (active environment applied, no secret values). */
    fun definition(root: Path): DefinitionExtractor.Result {
        val oc = controller.workspace.collection(root) ?: throw GenerationException("Open the collection first.")
        val c = oc.loaded
        val env = controller.workspace.loadActiveEnvironment(root)
        val vars = LinkedHashMap<String, String>()
        runCatching {
            VariableStack.build(collection = c.config.vars, environment = env?.vars.orEmpty()).freeze()
                .variables.values.filter { !it.secret && it.secretsUsed.isEmpty() }.forEach { vars[it.name] = it.value }
        }
        val requests = c.requests().map { r -> r.request.copy(auth = Inheritance.resolve(c, r.path).auth) }.toList()
        return DefinitionExtractor.fromRequests(c.config.name, requests, c.config.auth, vars)
    }

    fun definitionYaml(root: Path): String = definition(root).definition.toYaml()

    /** The requests of the collection (parameters, bodies, assertions) for typed clients, tests and OpenAPI; inheritance and the active environment applied. */
    fun apiModel(root: Path): lh.codegen.ApiModel {
        val oc = controller.workspace.collection(root) ?: throw GenerationException("Open the collection first.")
        val c = oc.loaded
        val env = controller.workspace.loadActiveEnvironment(root)
        val vars = LinkedHashMap<String, String>()
        runCatching {
            VariableStack.build(collection = c.config.vars, environment = env?.vars.orEmpty()).freeze()
                .variables.values.filter { !it.secret && it.secretsUsed.isEmpty() }.forEach { vars[it.name] = it.value }
        }
        val entries = c.requests().filter { it.request.http != null }.map { item ->
            val eff = Inheritance.resolve(c, item.path)
            val http = item.request.http!!
            lh.codegen.ApiModel.Entry(
                item.path.substringBeforeLast('/', ""),
                item.request.copy(http = http.copy(url = eff.url, headers = eff.headers, query = eff.query, body = if (eff.body != Body.None) eff.body else http.body), auth = eff.auth),
            )
        }.toList()
        return lh.codegen.ApiModel.fromRequests(entries, vars)
    }

    /** Generates into [out], keeping protected regions of files that are already there. */
    fun generateProject(root: Path, kind: String, target: String, out: Path, options: Map<String, String> = emptyMap()): Result<WriteSummary> = runCatching {
        val def: OAuthDefinition = definition(root).definition
        ProjectWriter.write(codegen.run(kind, def, target, options, apiModel(root)), out)
    }

    companion object {
        /** `k=v` lines (or `k=v, k2=v2`) → options; blank lines and `#` comments are skipped. Throws on a line without `=`. */
        fun parseOptions(text: String): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            text.lines().flatMap { it.split(',') }.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.forEach { kv ->
                require(kv.contains('=')) { "Option '$kv' is not key=value" }
                out[kv.substringBefore('=').trim()] = kv.substringAfter('=').trim()
            }
            return out
        }

        fun describe(kind: String, target: String, out: Path, s: WriteSummary): String = buildString {
            append("$kind/$target → $out\n")
            append("${s.written.size} file(s) written, ${s.unchanged.size} unchanged, ${s.keptRegions} protected region(s) kept, ${s.orphans.size} orphaned\n")
            s.written.forEach { append("  wrote      $it\n") }
            s.unchanged.forEach { append("  unchanged  $it\n") }
            s.orphans.forEach { append("  warning: $it\n") }
        }
    }
}
