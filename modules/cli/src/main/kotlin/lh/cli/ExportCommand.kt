package lh.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.path
import lh.importers.BrunoExporter
import lh.importers.CurlExporter
import lh.importers.Exported
import lh.importers.HarExportOptions
import lh.importers.HarExporter
import lh.importers.ImportedCollection
import lh.importers.ImportedExample
import lh.importers.ImportedFolder
import lh.importers.ImportedItem
import lh.importers.ImportedRequest
import lh.importers.InsomniaExporter
import lh.importers.PostmanExporter
import lh.importers.Severity
import lh.model.KeyValue
import lh.storage.CollectionRepository
import lh.storage.FolderItem
import lh.storage.LoadedCollection
import lh.storage.RequestItem
import java.nio.file.Files
import java.nio.file.Path

/** `lh export`: writes a Lighthouse collection in another tool's format. */
class Export : CliktCommand(name = "export") {
    override fun help(context: Context) = "Export a collection as Insomnia v4, Postman v2.1, Bruno, cURL commands or HAR 1.2"
    private val collection by argument("collection", help = "collection folder").path(mustExist = true, canBeFile = false)
    private val format by option("--format", help = "target format").choice("insomnia", "postman", "bruno", "curl", "har").default("insomnia")
    private val out by option("--out", "-o", help = "output file (a folder for bruno); standard output when omitted").path()

    private val env by option("--env", "-e", help = "HAR: resolve {{variables}} with this environment (otherwise they are left as written)")
    private val includeSecrets by option("--include-secrets", help = "HAR: also write literal secrets (auth credentials, Authorization/Cookie headers, secret variables); left out by default").flag()

    override fun run() {
        val loaded = CollectionRepository().load(collection)
        val imported = Exports.toImported(loaded)
        val exported: Exported = when (format) {
            "insomnia" -> InsomniaExporter.export(imported)
            "postman" -> PostmanExporter.export(imported)
            "curl" -> CurlExporter.export(imported)
            "har" -> {
                val envModel = env?.let { name ->
                    val repo = lh.storage.EnvironmentRepository(cipher = lh.vars.SecretCipher(lh.vars.EnvKeyProvider(System.getenv())))
                    val match = repo.list(loaded.root).firstOrNull { it.equals(name, ignoreCase = true) }
                        ?: throw ConfigError("unknown environment '$name' (available: ${repo.list(loaded.root).joinToString(", ").ifEmpty { "none" }})")
                    val le = try { repo.load(loaded.root, match) } catch (e: Exception) { throw ConfigError("cannot read environment '$match': ${e.message}") }
                    if (le.secretsLocked && includeSecrets) echo("warning: environment '$match' has secret variables that could not be decrypted (set LH_MASTER_KEY); they are empty", err = true)
                    le.environment
                }
                HarExporter.export(imported, HarExportOptions(envModel, includeSecrets))
            }
            else -> {
                val dir = out ?: throw ConfigError("--out FOLDER is required for --format bruno")
                val diags = BrunoExporter.write(imported, emptyList(), dir)
                diags.forEach { echo("${it.severity.name.lowercase()}: ${it.where}: ${it.message}", err = true) }
                echo("exported ${Exports.count(imported.root)} request(s) to $dir")
                return
            }
        }
        exported.diagnostics.forEach { echo("${it.severity.name.lowercase()}: ${it.where}: ${it.message}", err = true) }
        val target = out
        if (target == null) echo(exported.text, trailingNewline = false)
        else {
            target.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            Files.writeString(target, exported.text)
            echo("exported ${Exports.count(imported.root)} request(s) to $target (${exported.diagnostics.count { it.severity == Severity.WARNING }} warning(s))", err = true)
        }
        if (exported.diagnostics.any { it.severity == Severity.ERROR }) throw ProgramResult(ExitCodes.CONFIG)
    }
}

object Exports {
    fun toImported(c: LoadedCollection): ImportedCollection {
        val cfg = c.config
        val vars = cfg.vars + (cfg.baseUrl?.takeIf { b -> cfg.vars.none { it.key == "baseUrl" } }?.let { listOf(KeyValue("baseUrl", it)) } ?: emptyList())
        fun items(list: List<lh.storage.Item>): List<ImportedItem> = list.map { i ->
            when (i) {
                is RequestItem -> ImportedRequest(i.request, i.examples.map { e ->
                    ImportedExample(e.name, e.status, e.description.orEmpty(), e.headers + listOfNotNull(e.contentType?.let { KeyValue("Content-Type", it) }.takeIf { e.headers.none { h -> h.key.equals("Content-Type", true) } }), e.body.ifEmpty { null })
                })
                is FolderItem -> ImportedFolder(i.name, i.meta.docs, items = items(i.children), headers = i.meta.headers, auth = i.meta.auth, scripts = i.meta.scripts, vars = i.meta.vars, body = i.meta.body, query = i.meta.query)
            }
        }
        return ImportedCollection(cfg.name, ImportedFolder(cfg.name, cfg.description, items = items(c.items), headers = cfg.headers, auth = cfg.auth, scripts = cfg.scripts, vars = vars, body = cfg.body, query = cfg.query))
    }

    fun count(f: ImportedFolder): Int = f.items.sumOf { if (it is ImportedFolder) count(it) else 1 }
}
