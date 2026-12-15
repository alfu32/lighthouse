package lh.app.vm

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import lh.model.Request
import lh.storage.AtomicFileWriter
import java.nio.file.Files
import java.nio.file.Path

@Serializable
data class HistoryEntry(
    val at: Long,
    val method: String,
    val url: String,
    val status: Int? = null,
    val durationMs: Long? = null,
    val request: Request,
    val collection: String? = null,
)

/** Sent-request history (FR-HTTP-10): newest first, capped, persisted as JSON. (SQLite arrives with T1.1.5.) */
class HistoryStore(
    private val file: Path = AppDirs.historyFile,
    private val max: Int = 500,
    private val writer: AtomicFileWriter = AtomicFileWriter(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val _entries = MutableStateFlow(load())
    val entries: StateFlow<List<HistoryEntry>> = _entries

    private fun load(): List<HistoryEntry> {
        if (!Files.isRegularFile(file)) return emptyList()
        return try { json.decodeFromString<List<HistoryEntry>>(Files.readString(file)) } catch (_: Exception) { emptyList() }
    }

    @Synchronized
    fun record(request: Request, status: Int?, durationMs: Long?, collection: String? = null) {
        val http = request.http
        val e = HistoryEntry(clock(), http?.method ?: "", http?.url.orEmpty(), status, durationMs, request, collection)
        val updated = (listOf(e) + _entries.value).take(max)
        _entries.value = updated
        runCatching { Files.createDirectories(file.parent); writer.write(file, json.encodeToString(updated)) }
    }

    @Synchronized
    fun clear() {
        _entries.value = emptyList()
        runCatching { Files.deleteIfExists(file) }
    }

    fun search(query: String): List<HistoryEntry> =
        if (query.isBlank()) _entries.value else _entries.value.filter { it.url.contains(query, true) || it.method.equals(query, true) || it.request.name.contains(query, true) }
}
