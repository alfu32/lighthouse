package lh.codegen

import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request

/**
 * Snippets for requests that are not plain HTTP (FR-GEN-S1): gRPC (`grpcurl`), WebSocket (`websocat`) and MQTT
 * (`mosquitto_pub` / `mosquitto_sub`) have their own targets; a GraphQL request is an HTTP POST, so it is converted into
 * one and every HTTP target renders it.
 */
internal object ProtocolSnippets {
    private val specific = mapOf("grpcurl" to "grpc", "websocat" to "websocket", "wscat" to "websocket", "mosquitto" to "mqtt")

    /** The protocol a target is made for; every other target is an HTTP target (also used for GraphQL). */
    fun protocolOf(target: String): String = specific[target] ?: if (target.startsWith("sql-")) "sql" else "http"

    fun appliesTo(target: String, request: Request): Boolean {
        val p = protocolOf(target)
        if (p == "sql") return SqlSnippets.appliesTo(request)
        return if (p == "http") request.http != null || request.graphql != null else request.protocol == p
    }

    /** A GraphQL request as the HTTP request it is sent as. */
    fun graphqlAsHttp(request: Request): Request? {
        val g = request.graphql ?: return null
        val fields = ArrayList<String>()
        fields += "\"query\": ${json(g.query)}"
        if (g.variables.isNotBlank() && g.variables.trim() != "{}") fields += "\"variables\": ${g.variables.trim()}"
        g.operationName?.takeIf { it.isNotBlank() }?.let { fields += "\"operationName\": ${json(it)}" }
        val body = "{\n" + fields.joinToString(",\n") { "  $it" } + "\n}"
        val http = HttpSpec(method = "POST", url = g.url, headers = g.headers, body = Body.Text("application/json", body))
        return request.copy(protocol = "http", http = http, graphql = null)
    }

    private fun json(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) when {
            c == '"' -> sb.append("\\\""); c == '\\' -> sb.append("\\\\"); c == '\n' -> sb.append("\\n"); c == '\r' -> sb.append("\\r"); c == '\t' -> sb.append("\\t")
            c < ' ' -> sb.append("\\u%04x".format(c.code))
            else -> sb.append(c)
        }
        return sb.append('"').toString()
    }

    private val placeholder = Regex("""\{\{\s*([^{}]+?)\s*}}""")
    private fun resolve(text: String, o: SnippetOptions): String = placeholder.replace(text) { m ->
        val name = m.groupValues[1]
        if (name in o.secretNames && !o.includeSecrets) m.value else o.variables[name] ?: m.value
    }
    /** A credential: hidden unless it is only a variable reference or secrets were requested. */
    private fun credential(raw: String, o: SnippetOptions, hint: String): String {
        val r = resolve(raw, o)
        return if (placeholder.containsMatchIn(raw) || o.includeSecrets) r else "<$hint>"
    }
    private fun kv(list: List<KeyValue>, o: SnippetOptions) = list.filter { it.enabled }.map { resolve(it.key, o) to (if (it.secret && !o.includeSecrets) "<redacted>" else resolve(it.value, o)) }

    private fun authHeader(request: Request, o: SnippetOptions): Pair<String, String>? {
        val auth = if (request.auth == AuthSpec.Inherit) (o.inheritedAuth ?: AuthSpec.NoAuth) else request.auth
        return when (auth) {
            is AuthSpec.Bearer -> "authorization" to "Bearer " + credential(auth.token, o, "token")
            is AuthSpec.Basic -> "authorization" to "Basic <base64(username:password)>"
            else -> null
        }
    }

    fun context(request: Request, o: SnippetOptions): Map<String, Any?> {
        val ctx = LinkedHashMap<String, Any?>()
        fun pairs(list: List<Pair<String, String>>) = list.map { (k, v) -> mapOf("name" to k, "value" to v) }
        request.grpc?.let { g ->
            val meta = kv(g.metadata, o) + listOfNotNull(authHeader(request, o))
            ctx["target"] = resolve(g.target, o)
            ctx["plaintext"] = !g.tls
            ctx["insecure"] = g.tls && g.insecureSkipVerify
            ctx["hasCaCert"] = g.caCertFile != null; ctx["caCert"] = g.caCertFile?.let { resolve(it, o) }
            ctx["hasClientCert"] = g.clientCertFile != null && g.clientKeyFile != null
            ctx["clientCert"] = g.clientCertFile?.let { resolve(it, o) }; ctx["clientKey"] = g.clientKeyFile?.let { resolve(it, o) }
            ctx["hasAuthority"] = g.authority != null; ctx["authority"] = g.authority?.let { resolve(it, o) }
            ctx["protoFiles"] = g.protoFiles.map { mapOf("value" to resolve(it, o)) }
            ctx["importPaths"] = g.importPaths.map { mapOf("value" to resolve(it, o)) }
            ctx["hasDeadline"] = g.deadlineMs != null; ctx["deadlineSec"] = g.deadlineMs?.let { String.format(java.util.Locale.ROOT, "%.3f", it / 1000.0).trimEnd('0').trimEnd('.') }
            ctx["metadata"] = pairs(meta)
            val msgs = g.messages.map { resolve(it, o) }
            ctx["singleMessage"] = msgs.size == 1; ctx["message"] = msgs.firstOrNull() ?: "{}"
            ctx["manyMessages"] = msgs.size > 1; ctx["messages"] = msgs.map { mapOf("value" to it) }
            ctx["symbol"] = listOf(resolve(g.service, o), resolve(g.method, o)).filter { it.isNotEmpty() }.joinToString("/")
            ctx["hasSymbol"] = g.service.isNotEmpty() && g.method.isNotEmpty()
        }
        request.websocket?.let { w ->
            ctx["url"] = resolve(w.url, o)
            ctx["headers"] = pairs(kv(w.headers, o) + listOfNotNull(authHeader(request, o)?.let { (k, v) -> "Authorization" to v }))
            ctx["subprotocols"] = w.subprotocols.map { mapOf("value" to resolve(it, o)) }
            ctx["hasSubprotocols"] = w.subprotocols.isNotEmpty()
            ctx["messages"] = w.messages.map { m ->
                mapOf("payload" to resolve(m.payload, o), "isText" to (m.encoding == "text"), "isBase64" to (m.encoding == "base64"), "isHex" to (m.encoding == "hex"))
            }
            ctx["idleSec"] = maxOf(1L, (w.idleTimeoutMs + 999) / 1000)
        }
        request.mqtt?.let { m ->
            val url = resolve(m.url, o)
            val m2 = Regex("""^(\w+)://([^/:?#]+|\[[^\]]+])(?::(\d+))?(/[^?#]*)?""").find(url)
            val scheme = m2?.groupValues?.get(1) ?: "mqtt"
            ctx["host"] = m2?.groupValues?.get(2) ?: url
            ctx["port"] = m2?.groupValues?.get(3)?.takeIf { it.isNotEmpty() } ?: if (scheme in setOf("mqtts", "wss")) "8883" else "1883"
            ctx["tls"] = scheme in setOf("mqtts", "wss")
            ctx["isWebSocket"] = scheme in setOf("ws", "wss")
            ctx["version"] = if (m.version == "5") "mqttv5" else "mqttv311"
            ctx["hasClientId"] = m.clientId.isNotBlank(); ctx["clientId"] = resolve(m.clientId, o)
            ctx["hasUser"] = m.username.isNotEmpty(); ctx["username"] = resolve(m.username, o)
            ctx["hasPassword"] = m.password.isNotEmpty(); ctx["password"] = credential(m.password, o, "password")
            ctx["keepAlive"] = m.keepAliveSeconds
            ctx["hasExpect"] = m.expectCount != null; ctx["expectCount"] = m.expectCount
            ctx["waitSec"] = maxOf(1L, (m.maxDurationMs + 999) / 1000)
            fun action(a: lh.model.MqttAction) = mapOf(
                "topic" to resolve(a.topic, o), "payload" to resolve(a.payload, o), "qos" to a.qos, "retain" to a.retain,
                "isText" to (a.payloadEncoding == "text"), "isBase64" to (a.payloadEncoding == "base64"), "isHex" to (a.payloadEncoding == "hex"),
            )
            ctx["publishes"] = m.actions.filter { it.type == "publish" }.map(::action)
            ctx["subscribes"] = m.actions.filter { it.type == "subscribe" }.map(::action)
            ctx["hasSubscribes"] = m.actions.any { it.type == "subscribe" }
        }
        ctx["name"] = request.name
        ctx["sh"] = lambda { it.replace("'", "'\\''") }
        return ctx
    }
}
