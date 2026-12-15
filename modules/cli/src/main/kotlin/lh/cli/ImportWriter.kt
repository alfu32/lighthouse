package lh.cli

import lh.importers.ImportResult
import lh.importers.ImportedFolder
import lh.importers.ImportedRequest
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import lh.storage.EnvironmentRepository
import lh.storage.Example
import lh.storage.FolderMeta
import lh.vars.EnvKeyProvider
import lh.vars.SecretCipher
import lh.vars.SecretsException
import java.nio.file.Path

/** Writes an [ImportResult] as a Lighthouse collection through the storage module. */
object ImportWriter {
    data class Written(val requests: Int, val environments: Int)

    fun write(result: ImportResult, target: Path, warn: (String) -> Unit = {}): Written {
        val repo = CollectionRepository()
        var requests = 0
        val c = result.collection
        if (c != null) {
            if (repo.isCollection(target)) throw ConfigError("a collection already exists in $target")
            repo.create(target, c.name)
            val root = c.root
            repo.saveConfig(target, CollectionConfig(name = c.name, description = root.description, auth = root.auth, headers = root.headers, vars = root.vars, scripts = root.scripts, body = root.body, query = root.query))
            requests += writeFolder(repo, target, "", root)
        } else if (!repo.isCollection(target)) {
            repo.create(target, target.fileName?.toString() ?: "collection")
        }
        val envRepo = EnvironmentRepository(cipher = SecretCipher(EnvKeyProvider()))
        result.environments.forEach { env ->
            try { envRepo.save(target, env) } catch (e: SecretsException) {
                warn("environment '${env.name}': secret values not saved (${e.message}); saved with empty placeholders")
                envRepo.save(target, env.copy(vars = env.vars.map { if (it.secret) it.copy(value = "") else it }))
            }
        }
        return Written(requests, result.environments.size)
    }

    private fun writeFolder(repo: CollectionRepository, root: Path, folderPath: String, folder: ImportedFolder): Int {
        var count = 0
        val entryNames = mutableListOf<String>()
        for (item in folder.items) when (item) {
            is ImportedRequest -> {
                val created = repo.createRequest(root, folderPath, item.request)
                entryNames += created.path.substringAfterLast('/')
                if (item.examples.isNotEmpty()) {
                    repo.saveExamples(root, created.path, item.examples.map { Example(it.name, it.status, it.headers, it.body.orEmpty()) })
                }
                count++
            }
            is ImportedFolder -> {
                val path = repo.newFolderPath(folderPath, item.name)
                repo.createFolder(root, path, FolderMeta(name = item.name, docs = item.description, auth = item.auth, headers = item.headers, vars = item.vars, scripts = item.scripts, body = item.body, query = item.query))
                entryNames += path.substringAfterLast('/')
                count += writeFolder(repo, root, path, item)
            }
        }
        if (entryNames.isNotEmpty()) repo.reorder(root, folderPath, entryNames)
        return count
    }

    private fun CollectionRepository.newFolderPath(parent: String, name: String): String {
        val slug = lh.storage.Layout.slug(name, "folder")
        return if (parent.isEmpty()) slug else "$parent/$slug"
    }
}
