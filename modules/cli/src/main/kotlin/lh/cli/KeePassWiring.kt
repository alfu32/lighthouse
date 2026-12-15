package lh.cli

import lh.keepass.KdbxException
import lh.keepass.KeePassDatabase
import lh.keepass.KeePassSecretProvider
import lh.keepass.KeePassUnlock
import lh.vars.SecretProvider
import lh.vars.SecretProviders
import lh.vars.SecretUnavailableException
import lh.vars.SecretValue
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/** How `lh run` unlocks KeePass databases (FR-ENV-08..10). Nothing is persisted; passwords are zeroed after use. */
data class KeePassOptions(
    val databases: List<Path> = emptyList(),
    val keyFile: Path? = null,
    val passwordFile: Path? = null,
    val passwordStdin: Boolean = false,
)

/** `{{kp:...}}` over several databases: the first database that knows the reference answers; a reference found in two is ambiguous. */
internal class MultiSecretProvider(override val prefix: String, private val parts: List<SecretProvider>) : SecretProvider {
    override val isUnlocked: Boolean get() = parts.all { it.isUnlocked }
    override fun lock() = parts.forEach { it.lock() }
    override fun resolve(ref: String): SecretValue? {
        val hits = parts.mapNotNull { it.resolve(ref) }
        if (hits.size > 1) throw SecretUnavailableException("KeePass reference '$ref' exists in ${hits.size} databases; use uuid:<uuid> or open only one")
        return hits.firstOrNull()
    }
}

/** Opened databases plus the registry that exposes them to the runner. Close it to lock and zero everything. */
class KeePassSession private constructor(val providers: SecretProviders, private val databases: List<KeePassDatabase>) : AutoCloseable {
    override fun close() {
        runCatching { providers.lockAll() }
        databases.forEach { runCatching { it.close() } }
    }

    companion object {
        /**
         * Opens every database in [options]. Credential precedence per [KeePassUnlock]: password file, `LH_KEEPASS_PASSWORD`,
         * then stdin (one line, only with `--keepass-password-stdin`); key file flag, then `LH_KEEPASS_KEYFILE`.
         * Any failure is a [ConfigError] (exit 3) whose message names the database and says what to fix.
         */
        fun open(options: KeePassOptions, env: Map<String, String>, stdin: InputStream, warn: (String) -> Unit): KeePassSession? {
            if (options.databases.isEmpty()) return null
            options.passwordFile?.let { if (!Files.isRegularFile(it)) throw ConfigError("--keepass-password-file not found: $it") }
            options.keyFile?.let { if (!Files.isRegularFile(it)) throw ConfigError("--keepass-keyfile not found: $it") }
            var stdinPassword: CharArray? = null
            var stdinRead = false
            fun stdinLine(): CharArray? {
                if (!options.passwordStdin) return null
                if (!stdinRead) { stdinRead = true; stdinPassword = BufferedReader(stdin.reader(Charsets.UTF_8)).readLine()?.toCharArray() }
                return stdinPassword?.copyOf()
            }
            val opened = ArrayList<KeePassDatabase>()
            try {
                for (file in options.databases) {
                    if (!Files.isRegularFile(file)) throw ConfigError("KeePass database not found: $file")
                    val warnings = mutableListOf<String>()
                    val credentials = KeePassUnlock.credentials(
                        keyFile = options.keyFile, passwordFile = options.passwordFile,
                        readStdin = ::stdinLine, env = env, warnings = warnings,
                    )
                    warnings.distinct().forEach(warn)
                    if (credentials.isEmpty) {
                        throw ConfigError("KeePass database ${file.fileName} is locked: provide a password via LH_KEEPASS_PASSWORD, --keepass-password-file or --keepass-password-stdin, and/or a key file via --keepass-keyfile / LH_KEEPASS_KEYFILE")
                    }
                    opened += try { KeePassUnlock.open(file, credentials) } catch (e: KdbxException) {
                        throw ConfigError("KeePass database ${file.fileName} is locked: ${e.message}")
                    } catch (e: IOException) {
                        throw ConfigError("cannot read KeePass database $file: ${e.message}")
                    }
                }
            } catch (e: Throwable) {
                opened.forEach { runCatching { it.close() } }
                throw e
            } finally {
                stdinPassword?.fill('\u0000')
            }
            val provider: SecretProvider = if (opened.size == 1) KeePassSecretProvider(opened.single()) else MultiSecretProvider("kp", opened.map { KeePassSecretProvider(it) })
            return KeePassSession(SecretProviders().register(provider), opened)
        }
    }
}
