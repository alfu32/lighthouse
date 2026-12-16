package lh.storage

import lh.model.Environment
import lh.model.KeyValue
import java.nio.file.Files
import java.nio.file.Path

/**
 * The user's global variables: one file in the application configuration folder, in the shape of an environment file (name, value,
 * secret flag, enabled). It is read and written through [EnvironmentRepository], so secrets follow exactly the environment rules:
 * a secret's value is encrypted into the sibling `.secrets` file and never written to the YAML, and saving a secret without a master
 * key fails instead of falling back to plain text.
 *
 * Globals apply to every collection. They are NOT stored in a collection and `lh run` does not read this file implicitly (use
 * `--globals <file>` to pass one explicitly).
 */
class GlobalsStore(val file: Path, private val repo: EnvironmentRepository = EnvironmentRepository()) {

    /** [unreadable]: the file exists but could not be parsed; [vars] is then empty and the file must be left alone until the user edits. */
    data class Loaded(
        val vars: List<KeyValue> = emptyList(),
        val warning: String? = null,
        val unreadable: Boolean = false,
        /** Secret values exist but could not be decrypted (no key): they are empty placeholders. */
        val secretsLocked: Boolean = false,
    )

    val secretsFile: Path get() = file.resolveSibling(file.fileName.toString().removeSuffix(".yaml") + ".secrets")

    fun load(): Loaded {
        if (!Files.isRegularFile(file)) return Loaded()
        return try {
            val l = repo.loadAt(file, secretsFile)
            Loaded(
                l.environment.vars,
                warning = if (l.secretsLocked) "Secret globals could not be decrypted (no master key); their values are empty." else null,
                secretsLocked = l.secretsLocked,
            )
        } catch (e: Exception) {
            Loaded(warning = "Globals file $file could not be read (${e.message?.lineSequence()?.firstOrNull() ?: e.javaClass.simpleName}). It is left untouched until you edit the globals.", unreadable = true)
        }
    }

    /** Writes [vars]; throws (SecretsException) when a secret cannot be encrypted, leaving the files as they were. */
    fun save(vars: List<KeyValue>) = repo.saveAt(Environment("globals", vars), file, secretsFile)

    companion object {
        /** `--globals <file>` of `lh run`: plain name/value rows of an environment-shaped YAML; secret values need [repo]'s key. */
        fun read(file: Path, repo: EnvironmentRepository): Loaded = GlobalsStore(file, repo).load()
    }
}
