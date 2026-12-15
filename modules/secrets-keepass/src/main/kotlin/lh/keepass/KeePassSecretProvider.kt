package lh.keepass

import lh.vars.SecretProvider
import lh.vars.SecretUnavailableException
import lh.vars.SecretValue
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Resolves `{{kp:...}}` references against a [KeePassDatabase] (FR-ENV-08).
 *
 * Reference grammar (after the `kp:` prefix):
 * ```
 * Group/Sub/Entry              password of the entry
 * Group/Sub/Entry#UserName     any standard or custom field (Title, UserName, Password, URL, Notes, custom...)
 * uuid:<uuid>[#Field]          entry by UUID (dashed or 32 hex digits)
 * ```
 * A `#` or `/` that is part of a name is written `\#` / `\/`. The root group name is optional.
 * A locked database, an ambiguous path or a missing field raises [SecretUnavailableException] (never the value).
 */
class KeePassSecretProvider(
    private val database: KeePassDatabase,
    override val prefix: String = "kp",
) : SecretProvider {

    override val isUnlocked: Boolean get() = !database.isLocked

    override fun lock() = database.lock()

    override fun resolve(ref: String): SecretValue? {
        if (database.isLocked) throw SecretUnavailableException("KeePass database '${database.path.fileName}' is locked")
        val (target, fieldName) = splitField(ref)
        val entries = try {
            if (target.startsWith("uuid:", ignoreCase = true)) {
                val id = parseUuid(target.substring(5).trim()) ?: throw SecretUnavailableException("Invalid UUID in KeePass reference")
                listOfNotNull(database.findEntryByUuid(id))
            } else {
                database.findEntries(target)
            }
        } catch (e: DatabaseLockedException) {
            throw SecretUnavailableException("KeePass database '${database.path.fileName}' is locked")
        }
        if (entries.isEmpty()) return null
        if (entries.size > 1) throw SecretUnavailableException("KeePass reference '$target' is ambiguous (${entries.size} entries); use uuid:<uuid>")
        val entry = entries.single()
        val value = try { entry.field(fieldName) } catch (e: DatabaseLockedException) {
            throw SecretUnavailableException("KeePass database '${database.path.fileName}' is locked")
        } ?: return null
        return SecretValue(value, "keepass:${database.path.fileName}/${entry.path}#$fieldName")
    }

    private fun splitField(ref: String): Pair<String, String> {
        var i = 0
        while (i < ref.length) {
            if (ref[i] == '\\') { i += 2; continue }
            if (ref[i] == '#') return ref.substring(0, i) to unescape(ref.substring(i + 1)).ifEmpty { "Password" }
            i++
        }
        return ref to "Password"
    }

    private fun unescape(s: String) = s.replace("\\#", "#").replace("\\\\", "\\")

    private fun parseUuid(s: String): UUID? = try {
        if (s.contains('-')) UUID.fromString(s)
        else if (s.length == 32) UUID.fromString("${s.substring(0, 8)}-${s.substring(8, 12)}-${s.substring(12, 16)}-${s.substring(16, 20)}-${s.substring(20)}")
        else null
    } catch (e: IllegalArgumentException) { null }
}

/** Credentials for unlocking a database; arrays should be zeroed by the caller via [wipe]. */
class KeePassCredentials(val password: CharArray?, val keyFile: Path?) {
    fun wipe() { password?.fill('\u0000') }
    val isEmpty: Boolean get() = password == null && keyFile == null
}

/** Non-interactive unlock sources for the CLI / CI (FR-ENV-09). Nothing is persisted. */
object KeePassUnlock {
    const val PASSWORD_ENV = "LH_KEEPASS_PASSWORD"
    const val KEYFILE_ENV = "LH_KEEPASS_KEYFILE"

    /**
     * Precedence for the password: [passwordFile] (first line), then [PASSWORD_ENV], then [readStdin].
     * Key file: [keyFile], then [KEYFILE_ENV]. Returns empty credentials when nothing is configured.
     * [warnings] receives non-fatal notes (e.g. a password file readable by others).
     */
    @JvmStatic
    fun credentials(
        keyFile: Path? = null,
        passwordFile: Path? = null,
        readStdin: (() -> CharArray?)? = null,
        env: Map<String, String> = System.getenv(),
        warnings: MutableList<String>? = null,
    ): KeePassCredentials {
        val password: CharArray? = when {
            passwordFile != null -> readPasswordFile(passwordFile, warnings)
            !env[PASSWORD_ENV].isNullOrEmpty() -> env.getValue(PASSWORD_ENV).toCharArray()
            else -> readStdin?.invoke()
        }
        val key = keyFile ?: env[KEYFILE_ENV]?.takeIf { it.isNotBlank() }?.let { Path.of(it) }
        return KeePassCredentials(password, key)
    }

    /** Opens [database] with [credentials], zeroing the password afterwards. */
    @JvmStatic
    @JvmOverloads
    fun open(database: Path, credentials: KeePassCredentials, idleLockMillis: Long = 0): KeePassDatabase {
        if (credentials.isEmpty) throw KdbxException("No KeePass credentials: set $PASSWORD_ENV, --keepass-keyfile, or --keepass-password-file")
        try {
            return KeePassDatabase.open(database, credentials.password, credentials.keyFile, idleLockMillis)
        } finally {
            credentials.wipe()
        }
    }

    private fun readPasswordFile(file: Path, warnings: MutableList<String>?): CharArray {
        runCatching {
            val perms = Files.getPosixFilePermissions(file)
            if (perms.any { it.name.startsWith("GROUP") || it.name.startsWith("OTHERS") }) {
                warnings?.add("Password file '${file.fileName}' is accessible by other users; restrict it with chmod 600")
            }
        }
        val bytes = Files.readAllBytes(file)
        try {
            var text = String(bytes, Charsets.UTF_8)
            val nl = text.indexOfFirst { it == '\n' || it == '\r' }
            if (nl >= 0) text = text.substring(0, nl)
            return text.toCharArray()
        } finally {
            bytes.fill(0)
        }
    }
}
