package lh.script.api

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Persistent "trust this collection" decisions (03 §10: imported collections are untrusted until approved).
 * Keyed by the SHA-256 of the collection's real path; stored as a plain text list, one hash per line.
 */
class ScriptTrust(private val file: Path) {
    private fun key(root: Path): String = MessageDigest.getInstance("SHA-256").digest(root.toRealPath().toString().toByteArray()).joinToString("") { "%02x".format(it) }
    private fun read(): Set<String> = if (Files.isRegularFile(file)) Files.readAllLines(file).map { it.trim() }.filter { it.isNotEmpty() }.toSet() else emptySet()
    private fun write(keys: Set<String>) {
        file.parent?.let { Files.createDirectories(it) }
        val tmp = Files.createTempFile(file.parent ?: Path.of("."), "trust", ".tmp")
        Files.write(tmp, keys.sorted())
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    @Synchronized fun isTrusted(collectionRoot: Path): Boolean = key(collectionRoot) in read()
    @Synchronized fun trust(collectionRoot: Path) = write(read() + key(collectionRoot))
    @Synchronized fun revoke(collectionRoot: Path) = write(read() - key(collectionRoot))

    companion object {
        /** CLI/CI resolution: an explicit flag wins, then `LH_TRUST=1`, then the stored decision. */
        fun resolve(explicit: Boolean?, root: Path?, store: ScriptTrust?, env: Map<String, String> = System.getenv()): Boolean =
            explicit ?: (env["LH_TRUST"] == "1").takeIf { it } ?: (root != null && store?.isTrusted(root) == true)
    }
}
