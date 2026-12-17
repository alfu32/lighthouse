package lh.codegen

import lh.model.AuthSpec
import lh.model.GraphQlSpec
import lh.model.GrpcSpec
import lh.model.KeyValue
import lh.model.MqttAction
import lh.model.MqttSpec
import lh.model.Request
import lh.model.WebSocketSpec
import lh.model.WsMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProtocolSnippetsTest {
    private val snippets = Snippets()
    private val opts = SnippetOptions(variables = mapOf("host" to "api.example.com", "token" to "tok-123"), secretNames = setOf("token"))

    private val grpc = Request(
        name = "grpc", protocol = "grpc", auth = AuthSpec.Bearer("{{token}}"),
        grpc = GrpcSpec(
            target = "{{host}}:443", service = "orders.OrderService", method = "Create", tls = true, deadlineMs = 2500,
            messages = listOf("{\"name\": \"it's \\\"quoted\\\"\", \"price\": \"\$5\"}"), metadata = listOf(KeyValue("x-trace", "a'b")),
        ),
    )
    private val grpcStream = grpc.copy(grpc = grpc.grpc!!.copy(messages = listOf("{\"a\":1}", "{\"a\":2}"), tls = false, protoFiles = listOf("orders.proto"), importPaths = listOf("protos")))
    private val ws = Request(
        name = "ws", protocol = "websocket",
        websocket = WebSocketSpec(
            url = "wss://{{host}}/stream?x=1", headers = listOf(KeyValue("Origin", "https://a.example")), subprotocols = listOf("chat"),
            messages = listOf(WsMessage("a", "hello 'world' \$HOME"), WsMessage("b", "aGk=", "base64"), WsMessage("c", "6869", "hex")),
        ),
    )
    private val mqtt = Request(
        name = "mqtt", protocol = "mqtt",
        mqtt = MqttSpec(
            url = "mqtts://{{host}}", username = "ada", password = "literal-pw", clientId = "c'1", version = "5",
            actions = listOf(
                MqttAction("subscribe", topic = "sensors/+/temp", qos = 1),
                MqttAction("publish", topic = "sensors/1/temp", payload = "it's 21°", qos = 1, retain = true),
                MqttAction("publish", topic = "bin", payload = "AAE=", payloadEncoding = "base64"),
            ),
        ),
    )
    private val graphql = Request(
        name = "gql", protocol = "graphql",
        graphql = GraphQlSpec(url = "https://{{host}}/graphql", query = "query(\$id: ID!) {\n  order(id: \$id) { id note }\n}", variables = "{\"id\": \"7\"}", operationName = "Q", headers = listOf(KeyValue("X-A", "b"))),
    )

    @Test
    fun protocolTargetsMatchTheirGoldenFiles(): Unit {
        Golden.check("snippet/grpcurl.txt", listOf(grpc, grpcStream).joinToString("\n") { "#####\n" + snippets.render(it, "grpcurl", opts) })
        Golden.check("snippet/websocat.txt", snippets.render(ws, "websocat", opts) + "\n")
        Golden.check("snippet/wscat.txt", snippets.render(ws, "wscat", opts) + "\n")
        Golden.check("snippet/mosquitto.txt", snippets.render(mqtt, "mosquitto", opts) + "\n")
        Golden.check("snippet/graphql-curl.txt", snippets.render(graphql, "curl", opts) + "\n")
        Golden.check("snippet/graphql-javascript-fetch.txt", snippets.render(graphql, "javascript-fetch", opts) + "\n")
    }

    @Test
    fun shellQuotingSurvivesQuotesAndDollars(): Unit {
        val g = snippets.render(grpc, "grpcurl", opts)
        assertTrue("-d '{\"name\": \"it'\\''s \\\"quoted\\\"\", \"price\": \"\$5\"}'" in g, g)
        assertTrue("-H 'x-trace: a'\\''b'" in g && "-H 'authorization: Bearer {{token}}'" in g && "tok-123" !in g, g)
        assertTrue("-max-time 2.5" in g && "-plaintext" !in g)
        assertTrue("<<'LH_MESSAGES'" in snippets.render(grpcStream, "grpcurl", opts) && "-plaintext" in snippets.render(grpcStream, "grpcurl", opts))
        val w = snippets.render(ws, "websocat", opts)
        assertTrue("printf '%s\\n' 'hello '\\''world'\\'' \$HOME'" in w && "base64 -d" in w && "xxd -r -p" in w && "--protocol 'chat'" in w, w)
        val wsc = snippets.render(ws, "wscat", opts)
        assertTrue("printf '%s\\n' 'hello '\\''world'\\'' \$HOME'" in wsc && "base64 -d" in wsc && "--subprotocol 'chat'" in wsc && "wscat --no-color" in wsc && "--connect '" in wsc, wsc)
        val m = snippets.render(mqtt, "mosquitto", opts)
        assertTrue("-m 'it'\\''s 21°'" in m && "-i 'c'\\''1'" in m && "-r" in m && "mosquitto_sub" in m, m)
        assertFalse("literal-pw" in m, "a literal MQTT password stays hidden")
        assertTrue("literal-pw" in snippets.render(mqtt, "mosquitto", opts.copy(includeSecrets = true)))
    }

    @Test
    fun graphqlRequestsRenderWithEveryHttpTarget(): Unit {
        val curl = snippets.render(graphql, "curl", opts)
        assertTrue("--request POST" in curl && "\"operationName\": \"Q\"" in curl && "order(id: \$id)" in curl && "\\n" in curl.substringAfter("--data-raw"), curl)
        for (t in snippets.targetsFor(graphql)) snippets.render(graphql, t.id, opts)
        assertTrue(snippets.targetsFor(graphql).none { it.protocol != "http" })
    }

    @Test
    fun targetsFollowTheProtocolOfTheRequest(): Unit {
        assertEquals(listOf("grpcurl"), snippets.targetsFor(grpc).map { it.id })
        assertEquals(listOf("websocat", "wscat"), snippets.targetsFor(ws).map { it.id })
        assertEquals(listOf("mosquitto"), snippets.targetsFor(mqtt).map { it.id })
        assertFailsWith<GenerationException> { snippets.render(grpc, "curl", opts) }
        assertFailsWith<GenerationException> { snippets.render(ws, "grpcurl", opts) }
    }

    /** Opt in (-Plh.codegen.verify=true): the shell snippets parse with `bash -n`. Skipped when bash is missing. */
    @Test
    fun protocolSnippetsParseAsShell(): Unit {
        org.junit.jupiter.api.Assumptions.assumeTrue(Tools.verify, "set -Plh.codegen.verify=true")
        val bash = Tools.find("bash")
        org.junit.jupiter.api.Assumptions.assumeTrue(bash != null, "bash not installed")
        val dir = java.nio.file.Files.createTempDirectory("lh-proto-syn")
        try {
            for ((req, target) in listOf(grpc to "grpcurl", grpcStream to "grpcurl", ws to "websocat", ws to "wscat", mqtt to "mosquitto")) {
                val f = dir.resolve("${target}-${req.name}.sh"); java.nio.file.Files.writeString(f, snippets.render(req, target, opts))
                val r = Tools.run(dir, bash!!, "-n", f.toString())
                assertTrue(r.ok, "$target: ${r.output}")
            }
            println("protocol snippets syntax-checked with bash -n: grpcurl, websocat, wscat, mosquitto")
        } finally { Tools.deleteTree(dir) }
    }
}

/** An SQL request renders with the SQL targets only (see SqlSnippetsTest for those); an HTTP target is a clear error, not a crash. */
class SqlSnippetTest {
    @kotlin.test.Test
    fun httpTargetsAreRefusedWithAMessage() {
        val sql = lh.model.Request(name = "q", protocol = "sql", sql = lh.model.SqlSpec(connection = "jdbc:h2:mem:x", sql = "select 1"))
        val snippets = Snippets()
        kotlin.test.assertTrue(snippets.targetsFor(sql).isNotEmpty() && snippets.targetsFor(sql).all { it.protocol == "sql" })
        val e = kotlin.test.assertFailsWith<GenerationException> { snippets.render(sql, "curl") }
        kotlin.test.assertTrue("sql" in e.message.orEmpty())
    }
}
