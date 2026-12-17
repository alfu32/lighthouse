package lh.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import com.github.ajalt.clikt.parameters.types.path
import java.nio.file.Files

class Gen : CliktCommand(name = "gen") {
    override fun help(context: Context) = "Generate code: request snippets, the OAuth definition, client and server projects"
    override fun run() = Unit
}

class GenTargets : CliktCommand(name = "targets") {
    override fun help(context: Context) = "List snippet, client, server, idp and infra targets"
    private val generators by option("--generators", help = "directory with user templates (generators/<kind>/<name>/)").path()
    override fun run() {
        echo("snippet:")
        GenService.snippetTargets(generators).forEach { echo("  ${it.id.padEnd(24)} ${it.title}${if (it.protocol == "http") "" else "  (${it.protocol} requests)"}") }
        for (kind in listOf("client", "server", "idp", "infra")) {
            echo("$kind:")
            GenService.projectTargets(kind, generators).forEach { echo("  ${it.substringAfter('/')}") }
        }
    }
}

class GenSnippet : CliktCommand(name = "snippet") {
    override fun help(context: Context) = "Print one request as code (cURL, Kotlin, Python, ...). Secrets are hidden unless --include-secrets"
    private val collection by argument("collection", help = "collection folder").path(mustExist = true, canBeFile = false)
    private val request by option("--request", help = "request path or name").required()
    private val target by option("--target", "-t", help = "snippet target (see `lh gen targets`)").required()
    private val env by option("--env", "-e", help = "environment name")
    private val includeSecrets by option("--include-secrets", help = "inline secret values instead of placeholders").flag()
    private val out by option("--out", "-o", help = "write to this file instead of stdout").path()
    private val generators by option("--generators", help = "directory with user templates").path()
    override fun run() {
        if (GenService.snippetTargets(generators).none { it.id == target })
            throw ConfigError("unknown snippet target '$target' (available: ${GenService.snippetTargets(generators).joinToString(", ") { it.id }})")
        val text = GenService.snippet(collection, request, target, env, includeSecrets, generators)
        val o = out
        if (o != null) { o.toAbsolutePath().parent?.let(Files::createDirectories); Files.writeString(o, text); echo("wrote $o", err = true) } else echo(text, trailingNewline = !text.endsWith("\n"))
    }
}

class GenOAuthDefinition : CliktCommand(name = "oauth-definition") {
    override fun help(context: Context) = "Extract oauth.definition.yaml from the collection's OAuth settings (never contains secrets)"
    private val collection by argument("collection", help = "collection folder").path(mustExist = true, canBeFile = false)
    private val env by option("--env", "-e", help = "environment used to resolve {{variables}}")
    private val openapi by option("--openapi", help = "OpenAPI document whose security schemes are merged in").path(mustExist = true, canBeDir = false)
    private val out by option("--out", "-o", help = "write to this file instead of stdout").path()
    override fun run() {
        val yaml = GenService.oauthDefinition(collection, env, openapi).toYaml()
        val o = out
        if (o != null) { o.toAbsolutePath().parent?.let(Files::createDirectories); Files.writeString(o, yaml); echo("wrote $o", err = true) } else echo(yaml, trailingNewline = !yaml.endsWith("\n"))
    }
}

class GenProject(private val kind: String) : CliktCommand(name = kind) {
    override fun help(context: Context) = when (kind) {
        "client" -> "Generate a client project (token acquisition, refresh, a typed function per request) from a collection or oauth.definition.yaml"
        "server" -> "Generate a resource-server project (JWT validation, scope guards) from a collection or oauth.definition.yaml"
        "infra" -> "Generate infrastructure and test outputs (OpenAPI, load and API tests, CI workflows, Docker Compose, Envoy, nginx) from a collection or oauth.definition.yaml"
        else -> "Generate identity-provider configuration (Keycloak realm, client registration) from a collection or oauth.definition.yaml"
    }
    private val source by argument("source", help = "collection folder or oauth.definition.yaml").path(mustExist = true)
    private val target by option("--target", "-t", help = "target (see `lh gen targets`)").required()
    private val out by option("--out", "-o", help = "output directory").path().required()
    private val options by option("--option", help = "target option key=value (repeatable)").multiple()
    private val env by option("--env", "-e", help = "environment used to resolve {{variables}} (collection source)")
    private val collection by option("--collection", help = "collection folder whose requests (parameters, bodies, assertions) feed typed clients, tests and OpenAPI; implied when the source is a collection folder").path(mustExist = true, canBeFile = false)
    private val openapi by option("--openapi", help = "OpenAPI document merged into the definition").path(mustExist = true, canBeDir = false)
    private val generators by option("--generators", help = "directory with user templates").path()
    override fun run() {
        val opts = options.associate { kv -> if (!kv.contains('=')) throw UsageError("--option expects key=value, got '$kv'"); kv.substringBefore('=') to kv.substringAfter('=') }
        val def = GenService.definitionFrom(source, env, openapi, System.err)
        val requests = collection ?: source.takeIf { Files.isDirectory(it) }
        val api = requests?.let { GenService.apiModel(it, env, System.err) }
        val s = GenService.project(kind, def, target, out, opts, generators, api)
        s.written.forEach { echo("  wrote      $it") }
        s.unchanged.forEach { echo("  unchanged  $it") }
        s.diagnostics.forEach { echo("warning: $it", err = true) }
        echo("$kind/$target -> $out: ${s.written.size} file(s) written, ${s.unchanged.size} unchanged, ${s.keptRegions} protected region(s) kept, ${s.diagnostics.size} orphaned")
    }
}

fun genCommand(): CliktCommand = Gen().subcommands(GenTargets(), GenSnippet(), GenOAuthDefinition(), GenProject("client"), GenProject("server"), GenProject("idp"), GenProject("infra"))
