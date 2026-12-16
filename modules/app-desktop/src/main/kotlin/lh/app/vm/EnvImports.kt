package lh.app.vm

import lh.importers.Importers
import lh.importers.PostmanExporter
import lh.model.Environment
import lh.model.KeyValue
import lh.model.LhYaml
import lh.vars.EnvFile
import java.nio.file.Files
import java.nio.file.Path

/** What to do when an imported environment has the name of an existing one (or imported globals meet existing globals). */
enum class Collision(val label: String) {
    REPLACE("Replace the existing one"),
    MERGE_FILE_WINS("Merge, the file's values win"),
    MERGE_EXISTING_WINS("Merge, existing values win"),
    KEEP_BOTH("Keep both (rename the new one)"),
}

/** One environment-shaped thing found in a file. [globals]: the file is a Postman globals export, which may also go to the globals. */
data class EnvCandidate(val file: String, val format: String, val env: Environment, val globals: Boolean = false) {
    val secrets: Int get() = env.vars.count { it.secret }
}

data class EnvReadResult(val candidates: List<EnvCandidate>, val problems: List<String>)

/**
 * Importing and exporting environments and globals, headless. Reading reuses the importers (Postman environment/globals,
 * Insomnia base + sub-environments, Bruno environment files) plus `.env` and Lighthouse `*.env.yaml`; nothing is parsed twice.
 */
object EnvImports {
    fun read(files: List<Path>): EnvReadResult {
        val found = ArrayList<EnvCandidate>()
        val problems = ArrayList<String>()
        for (f in files) {
            val n = f.fileName.toString()
            try {
                when {
                    n.endsWith(".yaml") || n.endsWith(".yml") ->
                        found += EnvCandidate(n, "Lighthouse environment", LhYaml.decodeEnvironment(Files.readString(f)))
                    n == ".env" || n.endsWith(".env") || n.startsWith(".env.") -> {
                        val vars = EnvFile.parse(Files.readString(f)).map { (k, v) -> KeyValue(k, v) }
                        found += EnvCandidate(n, ".env file", Environment(n.removePrefix(".").removeSuffix(".env").ifBlank { "dotenv" }.let { if (it == "env") "dotenv" else it }, vars))
                    }
                    else -> {
                        val importer = Importers.detect(f)
                        if (importer == null) { problems += "$n: not a recognized environment file"; continue }
                        val r = importer.import(f)
                        r.diagnostics.filter { it.severity == lh.importers.Severity.ERROR }.forEach { problems += "$n: ${it.message}" }
                        if (r.environments.isEmpty()) { if (r.diagnostics.none { it.severity == lh.importers.Severity.ERROR }) problems += "$n: no environment found (${importer.displayName})"; continue }
                        val globals = importer.id == "postman-environment" && Files.readString(f).replace(Regex("\\s"), "").contains("\"_postman_variable_scope\":\"globals\"")
                        r.environments.forEach { found += EnvCandidate(n, importer.displayName, it, globals) }
                    }
                }
            } catch (e: Exception) { problems += "$n: ${e.message?.lineSequence()?.firstOrNull() ?: e.javaClass.simpleName}" }
        }
        return EnvReadResult(found, problems)
    }

    /** Variables after meeting [existing]; KEEP_BOTH is not a merge (the caller renames) and returns [incoming]. */
    fun merge(existing: List<KeyValue>, incoming: List<KeyValue>, mode: Collision): List<KeyValue> = when (mode) {
        Collision.REPLACE, Collision.KEEP_BOTH -> incoming
        Collision.MERGE_FILE_WINS -> existing.filter { e -> incoming.none { it.key == e.key } } + incoming
        Collision.MERGE_EXISTING_WINS -> existing + incoming.filter { i -> existing.none { it.key == i.key } }
    }

    fun uniqueName(base: String, taken: Collection<String>): String {
        if (taken.none { it.equals(base, true) }) return base
        var i = 2
        while (taken.any { it.equals("$base ($i)", true) }) i++
        return "$base ($i)"
    }

    /** Writes [c] as an environment of [root]. Returns the name written; throws when a secret cannot be encrypted. */
    fun importEnvironment(controller: AppController, root: Path, c: EnvCandidate, mode: Collision): String {
        val ws = controller.workspace
        val names = ws.collection(root)?.environments.orEmpty()
        val existing = names.firstOrNull { it.equals(c.env.name, true) }
        val (name, vars) = when {
            existing == null -> c.env.name to c.env.vars
            mode == Collision.KEEP_BOTH -> uniqueName(c.env.name, names) to c.env.vars
            else -> existing to merge(ws.loadEnvironment(root, existing)?.vars.orEmpty(), c.env.vars, mode)
        }
        ws.envRepo.save(root, Environment(name, vars))
        ws.refreshEnvironments(root)
        controller.variablesChanged()
        return name
    }

    /** Puts [c] into the globals (merge or replace). Returns an error message, or null. */
    fun importGlobals(controller: AppController, c: EnvCandidate, mode: Collision): String? =
        controller.globals.replaceAll(merge(controller.globals.rows(), c.env.vars, if (mode == Collision.KEEP_BOTH) Collision.MERGE_EXISTING_WINS else mode)).also { controller.variablesChanged() }

    /** Postman environment JSON (`scope` environment or globals) or Lighthouse YAML. Secret values are blanked unless [includeSecrets]. */
    fun export(env: Environment, file: Path, postman: Boolean, globals: Boolean, includeSecrets: Boolean) {
        val safe = env.copy(vars = env.vars.map { if (it.secret && !includeSecrets) it.copy(value = "") else it })
        val text = if (postman) PostmanExporter.exportEnvironment(safe).text.let { if (globals) it.replace("\"_postman_variable_scope\": \"environment\"", "\"_postman_variable_scope\": \"globals\"") else it }
        else LhYaml.encodeEnvironment(safe)
        Files.writeString(file, text)
    }
}
