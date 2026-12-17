package lh.storage

import kotlinx.serialization.Serializable
import lh.model.AuthSpec
import lh.model.Body
import lh.model.FORMAT_VERSION
import lh.model.KeyValue
import lh.model.Scripts
import java.nio.file.Path

/** On-disk layout of a workspace (FR-WS-01..06). */
object Layout {
    const val COLLECTION_FILE = "lighthouse.yaml"
    const val FOLDER_FILE = "_folder.yaml"
    const val REQUEST_SUFFIX = ".req.yaml"
    const val EXAMPLES_SUFFIX = ".examples.yaml"
    const val ENV_DIR = "environments"
    const val ENV_SUFFIX = ".env.yaml"
    const val SECRETS_SUFFIX = ".secrets"
    /** Collection-level trusted certificates (TLS); not a request folder. */
    const val CERTS_DIR = "certs"
    /** Script libraries of a collection or folder (`require('x')`); not a request folder. Global libraries live in the application configuration folder. */
    const val LIBRARIES_DIR = "_scripts"
    /** Local, git-ignored per-collection data (history, OAuth tokens). */
    const val LOCAL_DIR = ".lighthouse"
    val IGNORED_DIRS = setOf("node_modules", "build", "target", "dist")
    val GITIGNORE_LINES = listOf("*.secrets", ".lighthouse/", "*.lhtmp")

    fun isIgnoredDir(name: String, atRoot: Boolean) =
        name.startsWith(".") || name in IGNORED_DIRS || name == LIBRARIES_DIR || (atRoot && (name == ENV_DIR || name == CERTS_DIR))

    fun slug(name: String, fallback: String = "request"): String {
        val s = name.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-').take(80).trim('-')
        return s.ifEmpty { fallback }
    }

    /** Resolves [rel] under [root], rejecting traversal outside it. */
    fun resolveInside(root: Path, rel: String): Path {
        val base = root.toAbsolutePath().normalize()
        val resolved = base.resolve(rel).normalize()
        require(resolved.startsWith(base)) { "path escapes the collection: $rel" }
        return resolved
    }

    fun relativePosix(root: Path, p: Path): String =
        root.toAbsolutePath().normalize().relativize(p.toAbsolutePath().normalize()).joinToString("/") { it.toString() }
}

/** `lighthouse.yaml`: collection-level settings inherited by every request. */
@Serializable
data class CollectionConfig(
    val format: Int = FORMAT_VERSION,
    val name: String,
    val description: String? = null,
    val baseUrl: String? = null,
    val auth: AuthSpec = AuthSpec.Inherit,
    val headers: List<KeyValue> = emptyList(),
    val vars: List<KeyValue> = emptyList(),
    val scripts: Scripts = Scripts(),
    /** Opt-in `{{process.env.NAME}}` (FR-ENV-06). */
    val allowProcessEnv: Boolean = false,
    /** Opt-in `.env` file at the collection root (FR-ENV-06). */
    val loadDotEnv: Boolean = false,
    /** Default request body inherited by requests that opt in (HttpSpec.inheritBody). */
    val body: Body? = null,
    /** Default query parameters added to every HTTP request; a request's own parameter of the same name replaces them. */
    val query: List<KeyValue> = emptyList(),
    /** Collection-level TLS trust settings (FR-TLS): certificate handling and trusted certificates (paths relative to the collection). */
    val tls: lh.model.TlsConfig? = null,
    /** Connection and option defaults for the SQL requests of this collection (see [lh.model.SqlDefaults]). */
    val sql: lh.model.SqlDefaults? = null,
    /** Proxy override for this collection (FR-PROXY-07); only honoured for a trusted collection. No credentials, only `{{variables}}`. */
    val proxy: lh.net.ProxyOverride? = null,
)

/**
 * `_folder.yaml`: folder-level inheritance plus ordering. [order] maps child entry names (file or directory)
 * to a sequence number, one entry per line so concurrent edits merge cleanly (FR-WS-04).
 */
@Serializable
data class FolderMeta(
    val format: Int = FORMAT_VERSION,
    val name: String? = null,
    val docs: String? = null,
    val auth: AuthSpec = AuthSpec.Inherit,
    val headers: List<KeyValue> = emptyList(),
    val vars: List<KeyValue> = emptyList(),
    val scripts: Scripts = Scripts(),
    val order: Map<String, Int> = emptyMap(),
    /**
     * Default request body inherited by requests that opt in (HttpSpec.inheritBody). `null` inherits from the parent level;
     * an explicit [Body.None] stops inheritance at this folder.
     */
    val body: Body? = null,
    /** Default query parameters (see [CollectionConfig.query]); an inner entry replaces an outer one of the same name, a disabled entry removes it. */
    val query: List<KeyValue> = emptyList(),
    /**
     * URL fragment appended to the collection's [CollectionConfig.baseUrl] (and to the fragments of the folders above) for every
     * request in this folder: `/v2/orders`. See [BaseUrls] for the joining rules.
     */
    val baseUrl: String? = null,
    /** Folder-level TLS trust settings (FR-TLS); certificate paths are relative to the collection root. */
    val tls: lh.model.TlsConfig? = null,
    /** Connection and option defaults for the SQL requests in this folder; they override the collection's and the outer folders' (see [lh.model.SqlDefaults]). */
    val sql: lh.model.SqlDefaults? = null,
)

/** A saved response used by mocks and docs (FR-WS-06). */
@Serializable
data class Example(
    val name: String,
    val status: Int = 200,
    val headers: List<KeyValue> = emptyList(),
    val body: String = "",
    val contentType: String? = null,
    val description: String? = null,
)

@Serializable
data class ExamplesFile(val format: Int = FORMAT_VERSION, val examples: List<Example> = emptyList())

data class Diagnostic(val path: String, val message: String, val severity: Severity = Severity.WARNING) {
    enum class Severity { INFO, WARNING, ERROR }
}
