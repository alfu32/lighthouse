package lh.git

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import lh.model.LhYaml
import lh.model.Request

enum class Side { OURS, THEIRS }

/** A field changed differently on both sides of a merge. [base], [ours] and [theirs] are display strings (`null` = absent). */
data class FieldConflict(val path: String, val base: String?, val ours: String?, val theirs: String?)

data class RequestMergeResult(val merged: Request?, val yaml: String?, val conflicts: List<FieldConflict>) {
    val clean: Boolean get() = conflicts.isEmpty() && merged != null
}

/**
 * Three-way merge of request files at the field level (FR-GIT-03 conflict view). Header/query/variable lists merge per `key`, so two
 * people adding different headers do not conflict. Fields changed differently on both sides are reported as [FieldConflict]s; by
 * default "ours" wins for them, and [picks] chooses per field.
 */
object RequestMerge {
    private val json = Json { encodeDefaults = true; explicitNulls = false; classDiscriminator = "@type" }

    fun merge(base: String?, ours: String?, theirs: String?, picks: Map<String, Side> = emptyMap()): RequestMergeResult? = runCatching {
        merge(base?.let(LhYaml::decodeRequest), ours?.let(LhYaml::decodeRequest), theirs?.let(LhYaml::decodeRequest), picks)
    }.getOrNull()

    fun merge(base: Request?, ours: Request?, theirs: Request?, picks: Map<String, Side> = emptyMap()): RequestMergeResult {
        val conflicts = ArrayList<FieldConflict>()
        val tree = { r: Request? -> r?.let { json.encodeToJsonElement(Request.serializer(), it) } }
        val merged = node("", tree(base), tree(ours), tree(theirs), picks, conflicts)
        val request = merged?.let { json.decodeFromJsonElement(Request.serializer(), it) }
        return RequestMergeResult(request, request?.let(LhYaml::encodeRequest), conflicts)
    }

    private fun node(path: String, base: JsonElement?, ours: JsonElement?, theirs: JsonElement?, picks: Map<String, Side>, out: MutableList<FieldConflict>): JsonElement? {
        if (ours == theirs) return ours
        if (ours == base) return theirs
        if (theirs == base) return ours
        if (ours is JsonObject && theirs is JsonObject && (base == null || base is JsonObject)) {
            val b = base as? JsonObject
            val keys = (ours.keys + theirs.keys).toCollection(LinkedHashSet())
            val result = LinkedHashMap<String, JsonElement>()
            for (k in keys) node(if (path.isEmpty()) k else "$path.$k", b?.get(k), ours[k], theirs[k], picks, out)?.let { result[k] = it }
            return JsonObject(result)
        }
        if ((ours == null || ours is JsonArray) && (theirs == null || theirs is JsonArray) && (base == null || base is JsonArray)) {
            val o = keyed(ours as? JsonArray); val t = keyed(theirs as? JsonArray); val b = keyed(base as? JsonArray)
            if (o != null && t != null && b != null) {
                val keys = (o.keys + t.keys).toCollection(LinkedHashSet())
                val result = keys.mapNotNull { k -> node("$path[$k]", b[k], o[k], t[k], picks, out) }
                return JsonArray(result)
            }
        }
        out += FieldConflict(path, base?.let(::show), ours?.let(::show), theirs?.let(::show))
        return if (picks[path] == Side.THEIRS) theirs else ours
    }

    /** `key -> element` when every element is an object with a unique `key` (null array = empty); otherwise `null` (treated as atomic). */
    private fun keyed(a: JsonArray?): Map<String, JsonElement>? {
        if (a == null) return emptyMap()
        val m = LinkedHashMap<String, JsonElement>()
        for (e in a) {
            val k = ((e as? JsonObject)?.get("key") as? JsonPrimitive)?.content ?: return null
            if (m.put(k, e) != null) return null
        }
        return m
    }

    private fun show(e: JsonElement): String = if (e is JsonPrimitive && e !is JsonNull) e.content else e.toString()
}
