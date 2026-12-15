package lh.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path

@Serializable
data class RecentEntry(val path: String, val lastOpenedEpochMs: Long)

/** Most-recently-used workspace list persisted in the user's settings directory (FR-WS-08). */
class RecentWorkspaces(
    private val file: Path,
    private val max: Int = 20,
    private val writer: AtomicFileWriter = AtomicFileWriter(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    fun list(): List<RecentEntry> {
        if (!Files.isRegularFile(file)) return emptyList()
        return try { json.decodeFromString<List<RecentEntry>>(Files.readString(file)) } catch (_: Exception) { emptyList() }
    }

    fun touch(workspace: Path) {
        val p = workspace.toAbsolutePath().normalize().toString()
        val updated = (listOf(RecentEntry(p, clock())) + list().filter { it.path != p }).take(max)
        writer.write(file, json.encodeToString(updated) + "\n")
    }

    fun remove(workspace: Path) {
        val p = workspace.toAbsolutePath().normalize().toString()
        writer.write(file, json.encodeToString(list().filter { it.path != p }) + "\n")
    }

    /** Entries whose folder no longer exists are dropped from the result. */
    fun existing(): List<RecentEntry> = list().filter { Files.isDirectory(Path.of(it.path)) }
}
