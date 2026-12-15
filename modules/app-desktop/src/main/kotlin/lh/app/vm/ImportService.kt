package lh.app.vm

import lh.importers.ImportResult
import lh.importers.ImportedFolder
import lh.importers.ImportedRequest
import lh.importers.Severity
import lh.model.AuthSpec
import lh.model.Environment
import lh.model.KeyValue
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import lh.storage.EnvironmentRepository
import lh.storage.Example
import lh.storage.FolderMeta
import lh.storage.Layout
import java.nio.file.Files
import java.nio.file.Path

sealed interface ImportTarget {
    /** A new collection in [dir] (created if needed). */
    data class NewCollection(val dir: Path) : ImportTarget
    /** A sub-folder of an existing collection. */
    data class IntoExisting(val root: Path) : ImportTarget
}

data class ImportOutcome(
    val root: Path?,
    val requests: Int,
    val folders: Int,
    val environments: Int,
    val messages: List<String>,
)

/** Writes the result of an importer into storage (FR-WS-09, FR-WS-11). Nothing here depends on Swing. */
class ImportService(
    private val repo: CollectionRepository = CollectionRepository(),
    private val envRepo: EnvironmentRepository = EnvironmentRepository(),
) {
    fun write(result: ImportResult, target: ImportTarget): ImportOutcome {
        val imported = result.collection ?: return ImportOutcome(null, 0, 0, 0, listOf("Nothing to import: " + (result.diagnostics.firstOrNull { it.severity == Severity.ERROR }?.message ?: "no collection found")))
        val messages = mutableListOf<String>()
        var requests = 0
        var folders = 0
        val root: Path
        val baseFolder: String
        when (target) {
            is ImportTarget.NewCollection -> {
                root = target.dir.toAbsolutePath().normalize()
                Files.createDirectories(root)
                val f = imported.root
                val config = CollectionConfig(name = imported.name, description = f.description, auth = f.auth, headers = f.headers, vars = f.vars, scripts = f.scripts, body = f.body, query = f.query)
                if (repo.isCollection(root)) throw IllegalArgumentException("a collection already exists in $root")
                repo.saveConfig(root, config)
                lh.storage.GitIgnore.ensure(root)
                baseFolder = ""
            }
            is ImportTarget.IntoExisting -> {
                root = target.root.toAbsolutePath().normalize()
                baseFolder = uniqueFolder(root, "", imported.name)
                repo.createFolder(root, baseFolder, folderMeta(imported.name, imported.root))
                folders++
            }
        }

        fun writeFolder(rel: String, folder: ImportedFolder) {
            val entryNames = mutableListOf<String>()
            for (item in folder.items) {
                when (item) {
                    is ImportedFolder -> {
                        val childRel = uniqueFolder(root, rel, item.name)
                        repo.createFolder(root, childRel, folderMeta(item.name, item))
                        folders++
                        entryNames += childRel.substringAfterLast('/')
                        writeFolder(childRel, item)
                    }
                    is ImportedRequest -> {
                        val saved = repo.createRequest(root, rel, item.request)
                        requests++
                        entryNames += saved.path.substringAfterLast('/')
                        if (item.examples.isNotEmpty()) {
                            repo.saveExamples(root, saved.path, item.examples.map { e ->
                                Example(e.name, e.status, e.headers, e.body.orEmpty(), e.headers.firstOrNull { it.key.equals("Content-Type", true) }?.value)
                            })
                        }
                    }
                }
            }
            if (entryNames.isNotEmpty()) repo.reorder(root, rel, entryNames)
        }
        writeFolder(baseFolder, imported.root)

        var envCount = 0
        for (env in result.environments) {
            try {
                envRepo.save(root, env); envCount++
            } catch (e: Exception) {
                // secrets cannot be stored without a master key: keep the variables, drop their values
                val stripped = Environment(env.name, env.vars.map { if (it.secret) KeyValue(it.key, "", it.enabled, true) else it })
                runCatching { envRepo.save(root, stripped); envCount++ }
                messages += "Environment '${env.name}': secret values were not stored (${e.message})."
            }
        }
        result.diagnostics.filter { it.severity != Severity.INFO }.forEach { messages += "${it.severity}: ${it.where}: ${it.message}" }
        return ImportOutcome(root, requests, folders, envCount, messages)
    }

    private fun folderMeta(name: String, f: ImportedFolder) =
        FolderMeta(name = name, docs = f.description, auth = f.auth, headers = f.headers, vars = f.vars, scripts = f.scripts, body = f.body, query = f.query)

    private fun uniqueFolder(root: Path, parent: String, name: String): String {
        val base = Layout.slug(name, "folder")
        var candidate = base
        var n = 2
        fun rel(c: String) = if (parent.isEmpty()) c else "$parent/$c"
        while (Files.exists(Layout.resolveInside(root, rel(candidate)))) candidate = "$base-${n++}"
        return rel(candidate)
    }
}
