package lh.storage

import lh.model.Environment
import lh.model.KeyValue
import lh.model.LhYaml
import lh.vars.SecretCipher
import lh.vars.SecretsException
import java.nio.file.Files
import java.nio.file.Path

data class LoadedEnvironment(
    val environment: Environment,
    /** True when the env declares secrets that could not be decrypted (no/wrong key); values are empty placeholders. */
    val secretsLocked: Boolean = false,
    /** Secret variables whose value is stored in plain text in the tracked file (should be moved to the secrets file). */
    val plaintextSecrets: List<String> = emptyList(),
)

/**
 * Environments live in `environments/<name>.env.yaml` (FR-ENV-02). Variables flagged `secret` are written
 * to the file as empty placeholders; their values go to `environments/<name>.secrets`, encrypted (FR-ENV-03).
 * Secret values are never written in plain text: without a key, saving an env that has secret values fails.
 */
class EnvironmentRepository(
    private val writer: AtomicFileWriter = AtomicFileWriter(),
    private val cipher: SecretCipher? = null,
) {
    fun dir(root: Path): Path = root.resolve(Layout.ENV_DIR)

    fun envFile(root: Path, name: String): Path = dir(root).resolve(Layout.slug(name, "env") + Layout.ENV_SUFFIX)

    fun secretsFile(root: Path, name: String): Path = dir(root).resolve(Layout.slug(name, "env") + Layout.SECRETS_SUFFIX)

    /** Environment names (as declared inside the files), sorted. */
    fun list(root: Path): List<String> {
        val d = dir(root)
        if (!Files.isDirectory(d)) return emptyList()
        return Files.list(d).use { s ->
            s.filter { it.fileName.toString().endsWith(Layout.ENV_SUFFIX) && !AtomicFileWriter.isTemp(it) }
                .map { runCatching { LhYaml.decodeEnvironment(Files.readString(it)).name }.getOrDefault(it.fileName.toString().removeSuffix(Layout.ENV_SUFFIX)) }
                .toList()
        }.sortedBy { it.lowercase() }
    }

    fun load(root: Path, name: String): LoadedEnvironment = loadAt(envFile(root, name), secretsFile(root, name))

    /** [load] for an environment-shaped file that lives anywhere (the user's globals file): same secrets rules. */
    fun loadAt(file: Path, sf: Path): LoadedEnvironment {
        val env = LhYaml.decodeEnvironment(Files.readString(file))
        val secretVars = env.vars.filter { it.secret }
        if (secretVars.isEmpty()) return LoadedEnvironment(env)
        val plaintext = secretVars.filter { it.value.isNotEmpty() }.map { it.key }
        if (!Files.isRegularFile(sf)) return LoadedEnvironment(env, secretsLocked = false, plaintextSecrets = plaintext)
        val values: Map<String, String>? = try {
            cipher?.takeIf { it.isAvailable() }?.decrypt(Files.readString(sf))
        } catch (_: SecretsException) { null }
        if (values == null) return LoadedEnvironment(env, secretsLocked = true, plaintextSecrets = plaintext)
        val merged = env.vars.map { if (it.secret) it.copy(value = values[it.key] ?: it.value) else it }
        return LoadedEnvironment(env.copy(vars = merged), plaintextSecrets = plaintext)
    }

    fun save(root: Path, env: Environment) = saveAt(env, envFile(root, env.name), secretsFile(root, env.name))

    /** [save] for an environment-shaped file that lives anywhere: secrets are encrypted into [sf], never written to [file]. */
    fun saveAt(env: Environment, file: Path, sf: Path) {
        val secrets = env.vars.filter { it.secret && it.value.isNotEmpty() }.associate { it.key to it.value }
        if (secrets.isNotEmpty()) {
            val c = cipher?.takeIf { it.isAvailable() } ?: throw SecretsException("cannot save secret variables: no master key available (set LH_MASTER_KEY or configure a keystore)")
            // encrypt before touching any file so a failure leaves nothing half-written
            writer.write(sf, c.encrypt(secrets))
        } else {
            Files.deleteIfExists(sf)
        }
        val placeholders = env.vars.map { if (it.secret) KeyValue(it.key, "", it.enabled, secret = true) else it }
        writer.write(file, LhYaml.encodeEnvironment(env.copy(vars = placeholders)))
    }

    fun delete(root: Path, name: String) {
        Files.deleteIfExists(envFile(root, name))
        Files.deleteIfExists(secretsFile(root, name))
    }
}
