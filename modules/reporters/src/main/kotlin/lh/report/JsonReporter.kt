package lh.report

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Stable machine-readable report (`--json`). The schema is `lh/report/report.schema.json` (bundled);
 * `schemaVersion` changes only with breaking changes (NFR-11).
 */
class JsonReporter(private val pretty: Boolean = true, private val includeBodies: Boolean = false) : Reporter {
    override val id = "json"
    override val fileExtension = "json"
    private val json = Json { prettyPrint = pretty; prettyPrintIndent = "  " }

    fun toJson(r: RunReport): JsonObject = buildJsonObject {
        put("schemaVersion", SCHEMA_VERSION)
        put("name", r.name)
        put("startedAt", r.startedAtEpochMs)
        put("environment", r.environment?.let(::JsonPrimitive) ?: JsonNull)
        put("passed", r.passed)
        put("warnings", JsonArray(listOfNotNull(r.tlsWarning).map(::JsonPrimitive)))
        put("summary", buildJsonObject {
            put("requests", r.items.size); put("tests", r.totalTests); put("failedTests", r.failedTests)
            put("erroredRequests", r.erroredItems); put("durationMs", r.durationMs)
            put("tlsVerifyDisabled", r.tlsVerifyDisabled)
        })
        put("items", JsonArray(r.items.map { i ->
            buildJsonObject {
                put("name", i.name)
                put("folder", i.folder?.let(::JsonPrimitive) ?: JsonNull)
                put("iteration", i.iteration)
                put("passed", i.passed)
                put("status", i.status?.let(::JsonPrimitive) ?: JsonNull)
                put("statusText", i.statusText?.let(::JsonPrimitive) ?: JsonNull)
                put("durationMs", i.durationMs)
                put("sizeBytes", i.sizeBytes?.let(::JsonPrimitive) ?: JsonNull)
                put("error", i.error?.let(::JsonPrimitive) ?: JsonNull)
                put("tests", buildJsonArray {
                    i.tests.forEach { t -> add(buildJsonObject { put("name", t.name); put("passed", t.passed); put("message", t.message?.let(::JsonPrimitive) ?: JsonNull) }) }
                })
                put("logs", JsonArray(i.logs.map(::JsonPrimitive)))
                put("tlsVerifyDisabled", i.tlsVerifyDisabled)
                if (includeBodies && i.resultBody != null) { put("resultBody", i.resultBody); put("resultBodyTruncated", i.resultBody.length >= ItemResult.RESULT_BODY_CAP) }
                if (i.exchanges.isNotEmpty()) put("exchanges", JsonArray(i.exchanges.map(::exchange)))
                if (i.messagesIn + i.messagesOut > 0) {
                    put("messagesIn", i.messagesIn); put("messagesOut", i.messagesOut)
                    put("messages", buildJsonArray {
                        i.messages.forEach { m ->
                            add(buildJsonObject {
                                put("direction", m.direction); put("atMs", m.atMs); put("sizeBytes", m.sizeBytes)
                                put("encoding", m.encoding); put("data", m.data); put("truncated", m.truncated)
                            })
                        }
                    })
                }
            }
        }))
    }

    private fun headers(h: List<Pair<String, String>>) = buildJsonArray { h.forEach { (k, v) -> add(buildJsonObject { put("name", k); put("value", v) }) } }

    /** Headers always; bodies only when the reporter was created with `includeBodies` (`--report-bodies`). Values are already masked by the runner. */
    private fun exchange(x: lh.exec.Exchange): JsonObject = buildJsonObject {
        put("index", x.index)
        put("request", buildJsonObject {
            val q = x.request
            put("method", q.method); put("url", q.url); put("httpVersion", q.httpVersion); put("headers", headers(q.headers))
            put("bodySize", q.bodySize); put("bodyTruncated", q.bodyTruncated)
            if (q.via != null) put("via", q.via)
            if (includeBodies && q.body.isNotEmpty()) put("body", String(q.body, Charsets.UTF_8))
        })
        put("response", x.response?.let { h -> buildJsonObject { put("httpVersion", h.httpVersion); put("status", h.status); put("statusText", h.statusText); put("headers", headers(h.headers)) } } ?: JsonNull)
        put("error", x.error?.let(::JsonPrimitive) ?: JsonNull)
    }

    override fun render(report: RunReport): String = json.encodeToString(JsonObject.serializer(), toJson(report))

    companion object { const val SCHEMA_VERSION = 1 }
}
