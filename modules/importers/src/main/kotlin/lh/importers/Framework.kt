package lh.importers

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import java.nio.file.Files
import java.nio.file.Path

/** Severity of an import/export finding. Nothing is silently dropped (FR-WS-11): every loss is reported. */
@Serializable
enum class Severity { INFO, WARNING, ERROR }

/** [where] is a human breadcrumb such as `Users/Create user` or a file path. */
@Serializable
data class Diagnostic(val severity: Severity, val where: String, val message: String)

class Diagnostics {
    private val items = mutableListOf<Diagnostic>()
    fun info(where: String, message: String) { items += Diagnostic(Severity.INFO, where, message) }
    fun warn(where: String, message: String) { items += Diagnostic(Severity.WARNING, where, message) }
    fun error(where: String, message: String) { items += Diagnostic(Severity.ERROR, where, message) }
    fun toList(): List<Diagnostic> = items.toList()
}

/** A saved response belonging to a request (Postman "response", Bruno "example"). Stored beside the request (FR-WS-06). */
@Serializable
data class ImportedExample(
    val name: String,
    val status: Int = 200,
    val statusText: String = "",
    val headers: List<KeyValue> = emptyList(),
    val body: String? = null,
)

@Serializable
sealed interface ImportedItem {
    val name: String
}

/** Folder (or collection root). Inheritable settings live here (FR-WS-05). */
@Serializable
@SerialName("folder")
data class ImportedFolder(
    override val name: String,
    val description: String? = null,
    /** Explicit ordering hint when the source had one (Bruno `seq`). List order is authoritative otherwise. */
    val seq: Int? = null,
    val items: List<ImportedItem> = emptyList(),
    val headers: List<KeyValue> = emptyList(),
    val auth: AuthSpec = AuthSpec.Inherit,
    val scripts: Scripts = Scripts(),
    val vars: List<KeyValue> = emptyList(),
    /** Default body for requests that opt in (`HttpSpec.inheritBody`). No source format has it; Lighthouse-native only. */
    val body: Body? = null,
    /** Default query parameters. No source format has it; Lighthouse-native only. */
    val query: List<KeyValue> = emptyList(),
) : ImportedItem

@Serializable
@SerialName("request")
data class ImportedRequest(
    val request: Request,
    val examples: List<ImportedExample> = emptyList(),
    val seq: Int? = null,
) : ImportedItem {
    override val name: String get() = request.name
}

@Serializable
data class ImportedCollection(val name: String, val root: ImportedFolder)

@Serializable
data class ImportResult(
    val format: String,
    val collection: ImportedCollection? = null,
    val environments: List<Environment> = emptyList(),
    val diagnostics: List<Diagnostic> = emptyList(),
) {
    val hasErrors: Boolean get() = diagnostics.any { it.severity == Severity.ERROR }
}

interface Importer {
    val id: String
    val displayName: String
    /** Cheap sniffing; must never throw. */
    fun supports(path: Path): Boolean
    fun import(path: Path): ImportResult
}

/** Importer for single-file text formats. */
interface TextImporter : Importer {
    fun supportsText(text: String): Boolean
    fun importText(text: String, sourceName: String = "input"): ImportResult

    override fun supports(path: Path): Boolean =
        Files.isRegularFile(path) && runCatching { supportsText(Files.readString(path)) }.getOrDefault(false)

    override fun import(path: Path): ImportResult {
        val text = try {
            Files.readString(path)
        } catch (e: Exception) {
            return ImportResult(id, diagnostics = listOf(Diagnostic(Severity.ERROR, path.toString(), "cannot read file as UTF-8 text: ${e.message}")))
        }
        return importText(text, path.fileName.toString())
    }
}

object Importers {
    val all: List<Importer> = listOf(
        BrunoImporter, HarImporter, PostmanEnvironmentImporter, PostmanCollectionImporter, InsomniaImporter, OpenApiImporter, WsdlImporter, CurlImporter,
    )

    fun detect(path: Path): Importer? = all.firstOrNull { runCatching { it.supports(path) }.getOrDefault(false) }

    /** [har] applies only when the file is a HAR capture; other formats ignore it. */
    fun import(path: Path, har: HarOptions? = null, openApi: OpenApiOptions? = null): ImportResult {
        val importer = detect(path)
            ?: return ImportResult("unknown", diagnostics = listOf(Diagnostic(Severity.ERROR, path.toString(), "unrecognized import format")))
        if (har != null && importer === HarImporter) return HarImporter.import(path, har)
        if (openApi != null && importer === OpenApiImporter) return OpenApiImporter.import(path, openApi)
        return importer.import(path)
    }
}
