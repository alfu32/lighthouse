package lh.importers

import it.krzeminski.snakeyaml.engine.kmp.api.Load
import it.krzeminski.snakeyaml.engine.kmp.api.LoadSettings
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/** How [OpenApiImporter] reaches documents that a spec points to with `$ref`. */
data class OpenApiOptions(
    /** Directory that relative `$ref` files are resolved against (the spec's own directory). Null: relative refs are reported, not read. */
    val baseDir: Path? = null,
    /** `http(s)://` refs are fetched only when this is true (CLI `--allow-remote-refs`). */
    val allowRemoteRefs: Boolean = false,
    /** Relative/absolute/`file:` refs that resolve outside [baseDir] (after normalising and resolving symlinks) are refused unless this is true (CLI `--allow-refs-outside`). */
    val allowRefsOutside: Boolean = false,
)

/** YAML and JSON text to a JSON tree. Quoted scalars stay strings (`"12345"`), plain ones are typed by the YAML core schema. */
internal object YamlTree {
    fun parse(text: String): JsonElement {
        val t = text.trimStart('﻿').trimStart()
        if (t.startsWith("{") || t.startsWith("[")) return parser.parseToJsonElement(t)
        val load = Load(LoadSettings.builder().setCodePointLimit(64 * 1024 * 1024).setAllowDuplicateKeys(true).setMaxAliasesForCollections(200).build())
        return toJson(load.loadOne(t))
    }

    private fun toJson(v: Any?): JsonElement = when (v) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(v)
        is Int -> JsonPrimitive(v)
        is Long -> JsonPrimitive(v)
        is BigInteger -> JsonPrimitive(v.toDouble())
        is Float, is Double -> JsonPrimitive((v as Number).toDouble())
        is BigDecimal -> JsonPrimitive(v.toDouble())
        is Map<*, *> -> JsonObject(LinkedHashMap<String, JsonElement>().also { m -> v.forEach { (k, x) -> m[k.toString()] = toJson(x) } })
        is Iterable<*> -> JsonArray(v.map(::toJson))
        else -> JsonPrimitive(v.toString())
    }
}

/**
 * Resolves `$ref`s that leave the document (relative files, and http(s) when [OpenApiOptions.allowRemoteRefs]) by embedding each
 * referenced document once under `x-lh-external/dN` and pointing the refs at it, so one local-pointer resolver serves everything
 * (cycles included). Same-document refs inside an embedded document are re-based onto its embedding point.
 */
internal class RefBundler(private val options: OpenApiOptions, private val d: Diagnostics, private val source: String) {
    private class Loc(val path: Path?, val uri: URI?) {
        val key: String get() = path?.toString() ?: uri.toString()
    }

    private val embedded = LinkedHashMap<String, String>()      // location key -> d1, d2, ...
    private val docs = LinkedHashMap<String, JsonElement>()      // dN -> rewritten document
    private val failed = HashSet<String>()
    private val maxDocs = 200
    private val maxBytes = 16L * 1024 * 1024
    private val maxTotalBytes = 64L * 1024 * 1024
    private var totalBytes = 0L
    private val rootReal: Path? = options.baseDir?.let { runCatching { it.toAbsolutePath().normalize().toRealPath() }.getOrNull() ?: it.toAbsolutePath().normalize() }

    fun bundle(root: JsonObject): JsonObject {
        val start = options.baseDir?.let { Loc(it.toAbsolutePath().normalize().resolve("root-document"), null) }
        val rewritten = rewrite(root, start, "") as JsonObject
        if (docs.isEmpty()) return rewritten
        return JsonObject(LinkedHashMap(rewritten) .also { it["x-lh-external"] = JsonObject(LinkedHashMap(docs)) })
    }

    private fun rewrite(el: JsonElement, loc: Loc?, prefix: String): JsonElement = when (el) {
        is JsonObject -> {
            val ref = (el["\$ref"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (ref != null) JsonObject(LinkedHashMap(el).also { it["\$ref"] = JsonPrimitive(rewriteRef(ref, loc, prefix)) }.mapValues { (k, v) -> if (k == "\$ref") v else rewrite(v, loc, prefix) })
            else JsonObject(el.mapValues { (_, v) -> rewrite(v, loc, prefix) })
        }
        is JsonArray -> JsonArray(el.map { rewrite(it, loc, prefix) })
        else -> el
    }

    private fun rewriteRef(ref: String, loc: Loc?, prefix: String): String {
        if (ref.startsWith("#")) return if (prefix.isEmpty()) ref else "#$prefix${ref.removePrefix("#")}"
        val fileRef = ref.substringBefore('#'); val fragment = ref.substringAfter('#', "")
        val isRemote = fileRef.startsWith("http://", true) || fileRef.startsWith("https://", true)
        val target: Loc = try {
            when {
                isRemote -> if (!options.allowRemoteRefs) { d.warn(source, "remote \$ref '$ref' is not fetched; pass --allow-remote-refs to allow it"); return ref } else Loc(null, URI(fileRef))
                loc?.uri != null -> Loc(null, loc.uri.resolve(fileRef)).also {
                    if (!options.allowRemoteRefs) { d.warn(source, "remote \$ref '$ref' is not fetched; pass --allow-remote-refs to allow it"); return ref }
                }
                fileRef.startsWith("file:", true) -> Loc(Path.of(URI(fileRef)).normalize(), null)
                loc?.path != null -> Loc(loc.path.parent.resolve(java.net.URLDecoder.decode(fileRef, Charsets.UTF_8)).normalize(), null)
                else -> { d.warn(source, "external \$ref '$ref' is not resolved (no base directory)"); return ref }
            }
        } catch (e: Exception) { d.warn(source, "bad \$ref '$ref': ${e.message}"); return ref }
        if (target.path != null && !options.allowRefsOutside) {
            val real = realOrNearest(target.path)
            if (rootReal == null || !real.startsWith(rootReal)) {
                d.warn(source, "\$ref '$ref' points outside the spec's directory and is not read; pass --allow-refs-outside to allow it")
                return ref
            }
        }
        val name = embed(target, ref) ?: return ref
        return "#/x-lh-external/$name" + (if (fragment.isEmpty()) "" else fragment.removePrefix("/").let { "/$it" })
    }

    /**
     * The real path of [p]; for a file that does not exist, the real path of its nearest existing ancestor plus the rest.
     * Without this a missing file under a symlinked directory (macOS: /var -> /private/var) would look like it is outside the root.
     */
    private fun realOrNearest(p: Path): Path {
        val abs = p.toAbsolutePath().normalize()
        var existing: Path? = abs
        while (existing != null && !Files.exists(existing)) existing = existing.parent
        if (existing == null) return abs
        val real = runCatching { existing.toRealPath() }.getOrNull() ?: return abs
        return if (existing == abs) real else real.resolve(existing.relativize(abs)).normalize()
    }

    private fun embed(target: Loc, ref: String): String? {
        embedded[target.key]?.let { return it }
        if (target.key in failed) return null
        if (embedded.size >= maxDocs) { d.warn(source, "more than $maxDocs external documents; '$ref' is not resolved"); return null }
        val text = try { read(target) } catch (e: Exception) { failed += target.key; d.warn(source, "cannot read \$ref '$ref': ${if (e is java.io.FileNotFoundException) "file not found" else e.message}"); return null }
        val parsed = try { YamlTree.parse(text) } catch (e: Exception) { failed += target.key; d.warn(source, "\$ref '$ref' is not valid YAML/JSON: ${e.message?.lineSequence()?.firstOrNull()}"); return null }
        val name = "d${embedded.size + 1}"
        embedded[target.key] = name
        docs[name] = JsonNull // placeholder keeps the order; filled once the document itself is rewritten (its own refs may point back here)
        docs[name] = rewrite(parsed, target, "/x-lh-external/$name")
        return name
    }

    private fun read(t: Loc): String {
        if (t.path != null) {
            if (!Files.isRegularFile(t.path)) throw java.io.FileNotFoundException(t.path.toString())
            if (Files.size(t.path) > maxBytes) throw java.io.IOException("larger than ${maxBytes / 1024 / 1024} MiB")
            totalBytes += Files.size(t.path)
            if (totalBytes > maxTotalBytes) throw java.io.IOException("referenced files exceed ${maxTotalBytes / 1024 / 1024} MiB in total")
            return Files.readString(t.path)
        }
        lh.net.ProxyContext.requireHttpProxySupport(t.uri!!.toString())
        val client = lh.net.ProxyContext.configure(HttpClient.newBuilder()).followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build()
        client.use {
            val r = it.send(HttpRequest.newBuilder(t.uri!!).timeout(Duration.ofSeconds(20)).header("Accept", "application/json, application/yaml, */*").GET().build(), HttpResponse.BodyHandlers.ofInputStream())
            r.body().use { body ->
                if (r.statusCode() !in 200..299) throw java.io.IOException("HTTP ${r.statusCode()}")
                val bytes = body.readNBytes((maxBytes + 1).toInt())
                if (bytes.size > maxBytes) throw java.io.IOException("larger than ${maxBytes / 1024 / 1024} MiB")
                return String(bytes, Charsets.UTF_8)
            }
        }
    }
}
