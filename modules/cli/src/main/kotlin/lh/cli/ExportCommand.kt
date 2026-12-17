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
import lh.importers.Exports
import lh.importers.HarExportOptions
import lh.importers.HarExporter
import lh.importers.InsomniaExporter
import lh.importers.PostmanExporter
import lh.importers.SqlScriptExporter
import lh.importers.Severity
import lh.storage.CollectionRepository
import java.nio.file.Files
import java.nio.file.Path

/** `lh export`: writes a Lighthouse collection in another tool's format. */
class Export : CliktCommand(name = "export") {
    override fun help(context: Context) = "Export a collection as Insomnia v4, Postman v2.1, Bruno, cURL commands, HAR 1.2 or an SQL script (its SQL requests only)"
    private val collection by argument("collection", help = "collection folder").path(mustExist = true, canBeFile = false)
    private val format by option("--format", help = "target format").choice("insomnia", "postman", "bruno", "curl", "har", "sql").default("insomnia")
    private val out by option("--out", "-o", help = "output file (a folder for bruno); standard output when omitted").path()

    private val folder by option("--folder", help = "sql: export only the SQL requests of this folder (path inside the collection)")
    private val env by option("--env", "-e", help = "HAR: resolve {{variables}} with this environment (otherwise they are left as written)")
    private val includeSecrets by option("--include-secrets", help = "HAR: also write literal secrets (auth credentials, Authorization/Cookie headers, secret variables); left out by default").flag()

    override fun run() {
        val loaded = CollectionRepository().load(collection)
        if (folder != null && format != "sql") throw ConfigError("--folder only applies to --format sql")
        val (imported, sqlDiags) = if (format == "sql") Exports.toImported(loaded) to emptyList() else Exports.withoutSql(Exports.toImported(loaded), format.replaceFirstChar { it.uppercase() })
        val exported: Exported = when (format) {
            "sql" -> SqlScriptExporter.export(loaded, folder?.trim('/').orEmpty())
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
                (sqlDiags + diags).forEach { echo("${it.severity.name.lowercase()}: ${it.where}: ${it.message}", err = true) }
                echo("exported ${Exports.count(imported.root)} request(s) to $dir")
                return
            }
        }
        val allDiags = sqlDiags + exported.diagnostics
        allDiags.forEach { echo("${it.severity.name.lowercase()}: ${it.where}: ${it.message}", err = true) }
        val target = out
        if (target == null) echo(exported.text, trailingNewline = false)
        else {
            target.toAbsolutePath().parent?.let { Files.createDirectories(it) }
            Files.writeString(target, exported.text)
            val shown = if (format == "sql") loaded.requests().count { it.request.protocol == "sql" } else Exports.count(imported.root)
            echo("exported $shown request(s) to $target (${allDiags.count { it.severity == Severity.WARNING }} warning(s))", err = true)
        }
        if (allDiags.any { it.severity == Severity.ERROR }) throw ProgramResult(ExitCodes.CONFIG)
    }
}
