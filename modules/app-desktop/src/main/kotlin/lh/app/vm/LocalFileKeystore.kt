package lh.app.vm

import lh.vars.OsKeystore
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64

/**
 * INTERIM key store: keeps the master key for secret variables in a user-only file outside any collection
 * (so secrets are never committed). Real OS key stores (DPAPI, Keychain, Secret Service) replace it later.
 */
class LocalFileKeystore(private val file: Path = AppDirs.keystoreFile) : OsKeystore {
    override fun load(account: String): ByteArray? {
        if (!Files.isRegularFile(file)) return null
        return Files.readAllLines(file).firstOrNull { it.startsWith("$account=") }
            ?.substringAfter('=')?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
    }

    override fun store(account: String, key: ByteArray) {
        Files.createDirectories(file.parent)
        val others = if (Files.isRegularFile(file)) Files.readAllLines(file).filterNot { it.startsWith("$account=") } else emptyList()
        val text = (others + "$account=" + Base64.getEncoder().encodeToString(key)).joinToString("\n", postfix = "\n")
        if (!Files.exists(file)) {
            runCatching { Files.createFile(file, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))) }
                .onFailure { Files.createFile(file) }
        }
        Files.writeString(file, text)
    }
}
