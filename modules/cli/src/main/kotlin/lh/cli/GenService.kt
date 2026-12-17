package lh.cli

import lh.codegen.ApiModel
import lh.codegen.CodeGen
import lh.codegen.DefinitionExtractor
import lh.codegen.FileTree
import lh.codegen.GenerationException
import lh.codegen.OAuthDefinition
import lh.codegen.SnippetOptions
import lh.codegen.Snippets
import lh.model.Body
import lh.storage.CollectionNotFoundException
import lh.storage.CollectionRepository
import lh.storage.EnvironmentRepository
import lh.storage.Inheritance
import lh.storage.LoadedCollection
import lh.storage.RequestItem
import lh.vars.EnvKeyProvider
import lh.vars.SecretCipher
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/** What `lh gen client|server|idp` did to the output directory. */
data class GenSummary(val written: List<String>, val unchanged: List<String>, val keptRegions: Int, val diagnostics: List<String>)

/** `lh gen ...` without Clikt (testable in-process). Never prints or writes secret values unless explicitly asked for a snippet. */
object GenService {
    private fun load(path: Path): LoadedCollection =
        try { CollectionRepository().load(path) } catch (e: CollectionNotFoundException) { throw ConfigError(e.message ?: "collection not found: $path") }

    private class Env(val vars: Map<String, String>, val secretNames: Set<String>)

    private fun environment(c: LoadedCollection, name: String?, environment: Map<String, String>, err: PrintStream): lh.model.Environment? {
        if (name == null) return null
        val repo = EnvironmentRepository(cipher = SecretCipher(EnvKeyProvider(environment)))
        val names = repo.list(c.root)
        val match = names.firstOrNull { it.equals(name, ignoreCase = true) }
            ?: throw ConfigError("unknown environment '$name' (available: ${names.joinToString(", ").ifEmpty { "none" }})")
        val loaded = try { repo.load(c.root, match) } catch (e: Exception) { throw ConfigError("cannot read environment '$match': ${e.message}") }
        if (loaded.secretsLocked) err.println("warning: environment '$match' has secret variables that could not be decrypted; they are left as placeholders")
        return loaded.environment
    }

    fun findRequest(c: LoadedCollection, ref: String): RequestItem {
        val all = c.requests().toList()
        val norm = ref.replace('\\', '/').trim('/')
        all.firstOrNull { it.path == norm || it.path == "$norm.req.yaml" || it.path.removeSuffix(".req.yaml") == norm }?.let { return it }
        // "folder/Request name"
        all.filter { (it.path.substringBeforeLast('/', "") + "/" + it.name).trim('/').equals(norm, ignoreCase = true) }.singleOrNull()?.let { return it }
        val byName = all.filter { it.name.equals(ref, ignoreCase = true) }
        if (byName.size == 1) return byName.single()
        if (byName.size > 1) throw ConfigError("request name '$ref' is ambiguous: ${byName.joinToString(", ") { it.path }}")
        throw ConfigError("no request '$ref' in ${c.root} (try one of: ${all.take(8).joinToString(", ") { it.path }}${if (all.size > 8) ", ..." else ""})")
    }

    fun snippetTargets(generators: Path? = null) = Snippets(generators).targets()

    /** Renders one request as a code snippet with collection/folder inheritance and variables applied. */
    fun snippet(
        collection: Path, requestRef: String, target: String, envName: String? = null, includeSecrets: Boolean = false,
        generators: Path? = null, err: PrintStream = System.err, environment: Map<String, String> = System.getenv(),
    ): String {
        val c = load(collection)
        val item = findRequest(c, requestRef)
        val eff = Inheritance.resolve(c, item.path)
        val http = item.request.http
        val env = environment(c, envName, environment, err)
        val frozen = eff.variableContext(env).freeze()
        val secretNames = frozen.variables.values.filter { it.secret }.map { it.name }.toSet()
        // gRPC, WebSocket and MQTT requests have their own targets (grpcurl, websocat, mosquitto); GraphQL renders with the HTTP ones
        val request = if (http == null) eff.request.copy(auth = eff.auth) else item.request.copy(
            http = http.copy(url = eff.url, headers = eff.headers, query = eff.query, body = if (eff.body != Body.None) eff.body else http.body),
            auth = eff.auth,
        )
        return try {
            Snippets(generators).render(request, target, SnippetOptions(frozen.snapshot(), secretNames, includeSecrets, eff.auth))
        } catch (e: GenerationException) { throw ConfigError(e.message ?: "cannot render snippet") }
    }

    /** Extracts the OAuth definition of a collection (optionally merged with an OpenAPI document). Never contains secrets. */
    fun oauthDefinition(collection: Path, envName: String? = null, openApi: Path? = null, err: PrintStream = System.err, environment: Map<String, String> = System.getenv()): OAuthDefinition {
        val c = load(collection)
        val env = environment(c, envName, environment, err)
        val requests = c.requests().toList()
        // Each request carries its effective auth, so folder-level OAuth configs are seen too.
        val effective = requests.map { r -> val e = Inheritance.resolve(c, r.path); r.request.copy(auth = e.auth) }
        val vars = LinkedHashMap<String, String>()
        runCatching {
            val ctx = lh.vars.VariableStack.build(collection = c.config.vars, environment = env?.vars.orEmpty()).freeze()
            // secret values must not be inlined into a file meant to be committed
            ctx.variables.values.filter { !it.secret && it.secretsUsed.isEmpty() }.forEach { vars[it.name] = it.value }
        }
        var res = DefinitionExtractor.fromRequests(c.config.name, effective, c.config.auth, vars)
        res.diagnostics.forEach { err.println("warning: $it") }
        if (openApi != null) {
            if (!Files.isRegularFile(openApi)) throw ConfigError("OpenAPI file not found: $openApi")
            res = DefinitionExtractor.mergeOpenApi(res.definition, Files.readString(openApi))
            res.diagnostics.forEach { err.println("warning: $it") }
        }
        return res.definition
    }

    /**
     * The collection's HTTP requests (path, parameters, bodies, assertions) for typed clients, tests and OpenAPI. Inheritance is
     * applied like for snippets; values of secret variables never reach the model.
     */
    fun apiModel(collection: Path, envName: String? = null, err: PrintStream = System.err, environment: Map<String, String> = System.getenv()): ApiModel {
        val c = load(collection)
        val env = environment(c, envName, environment, err)
        val vars = LinkedHashMap<String, String>()
        runCatching {
            val ctx = lh.vars.VariableStack.build(collection = c.config.vars, environment = env?.vars.orEmpty()).freeze()
            ctx.variables.values.filter { !it.secret && it.secretsUsed.isEmpty() }.forEach { vars[it.name] = it.value }
        }
        // SQL, gRPC and other non-HTTP requests have no path or status to build a client from: say so instead of dropping them silently
        val skipped = c.requests().toList().filter { it.request.http == null }
        if (skipped.isNotEmpty()) err.println("note: ${skipped.size} request(s) are not HTTP and are left out of the generated project (SQL requests have snippet targets, see `lh gen targets`): " + skipped.take(5).joinToString(", ") { it.request.name } + if (skipped.size > 5) ", ..." else "")
        val entries = c.requests().toList().filter { it.request.http != null }.map { item ->
            val eff = Inheritance.resolve(c, item.path)
            val http = item.request.http!!
            val request = item.request.copy(
                http = http.copy(url = eff.url, headers = eff.headers, query = eff.query, body = if (eff.body != Body.None) eff.body else http.body),
                auth = eff.auth,
            )
            ApiModel.Entry(item.path.substringBeforeLast('/', ""), request)
        }
        return ApiModel.fromRequests(entries, vars)
    }

    /** [source] is a collection folder or an `oauth.definition.yaml`. */
    fun definitionFrom(source: Path, envName: String?, openApi: Path?, err: PrintStream, environment: Map<String, String> = System.getenv()): OAuthDefinition {
        if (Files.isDirectory(source)) return oauthDefinition(source, envName, openApi, err, environment)
        if (!Files.isRegularFile(source)) throw ConfigError("not a collection folder or definition file: $source")
        var def = try { OAuthDefinition.fromYaml(Files.readString(source)) } catch (e: Exception) { throw ConfigError("cannot read OAuth definition $source: ${e.message?.lineSequence()?.firstOrNull()}") }
        if (openApi != null) def = DefinitionExtractor.mergeOpenApi(def, Files.readString(openApi)).also { r -> r.diagnostics.forEach { err.println("warning: $it") } }.definition
        return def
    }

    fun projectTargets(kind: String? = null, generators: Path? = null): List<String> = CodeGen(generators).targets(kind).filterNot { it.startsWith("snippet/") }

    /** Generates a `client`, `server` or `idp` project into [out], keeping protected regions of existing files. */
    fun project(kind: String, def: OAuthDefinition, target: String, out: Path, options: Map<String, String> = emptyMap(), generators: Path? = null, api: ApiModel? = null): GenSummary {
        val gen = CodeGen(generators)
        if ("$kind/$target" !in gen.targets(kind)) throw ConfigError("unknown $kind target '$target' (available: ${gen.targets(kind).joinToString(", ") { it.substringAfter('/') }})")
        val tree: FileTree = try { gen.run(kind, def, target, options, api) } catch (e: GenerationException) { throw ConfigError(e.message ?: "generation failed") }
        val w = lh.codegen.ProjectWriter.write(tree, out)
        return GenSummary(w.written, w.unchanged, w.keptRegions, w.orphans)
    }
}
