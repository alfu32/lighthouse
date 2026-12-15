package lh.e2e

import lh.model.LhYaml
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CodecAndCliE2eTest {
    @TempDir lateinit var tmp: Path

    /** One representative request file per protocol, exactly as a user would write it. */
    private val files = mapOf(
        "graphql" to """
            format: 1
            name: Q
            protocol: graphql
            graphql:
              url: "{{u}}"
              query: "{ hello }"
              variables: '{"a": 1}'
              operationName: Hello
              subscriptionTransport: sse
        """,
        "grpc" to """
            format: 1
            name: G
            protocol: grpc
            grpc:
              target: "{{t}}"
              service: a.B
              method: C
              protoFiles:
                - x.proto
              importPaths:
                - protos
              messages:
                - '{"n": 1}'
              metadata:
                - key: k
                  value: v
              deadlineMs: 2000
        """,
        "websocket" to """
            format: 1
            name: W
            protocol: websocket
            websocket:
              url: "{{u}}"
              subprotocols:
                - chat
              messages:
                - name: m
                  payload: hi
                  encoding: text
              expectCount: 2
        """,
        "sse" to """
            format: 1
            name: S
            protocol: sse
            sse:
              url: "{{u}}"
              maxEvents: 3
              durationMs: 1000
        """,
        "net" to """
            format: 1
            name: N
            protocol: net
            net:
              transport: tls
              host: 127.0.0.1
              port: 9000
              payload: "PING\n"
              framing: line
              readUntil: "delimiter:\n"
              tls:
                caCertPem:
                  - certs/ca.pem
              assertions:
                - type: contains
                  value: PONG
        """,
    )

    @Test fun everyProtocolRequestFileDecodesAndRoundTripsLosslessly() {
        for ((protocol, text) in files) {
            val first = LhYaml.decodeRequest(text.trimIndent() + "\n")
            assertEquals(protocol, first.protocol)
            val spec = when (protocol) { "graphql" -> first.graphql; "grpc" -> first.grpc; "websocket" -> first.websocket; "sse" -> first.sse; else -> first.net }
            assertNotNull(spec, "$protocol: the spec block must decode")
            val second = LhYaml.decodeRequest(LhYaml.encodeRequest(first))
            assertEquals(first, second, "$protocol round trip")
            assertEquals(LhYaml.encodeRequest(first), LhYaml.encodeRequest(second), "$protocol encoding is stable")
        }
    }

    /** The one place a real subprocess is started: the installed distribution's own start script (ServiceLoader across the lib directory of jars). */
    @Test fun installedDistributionFindsEveryEngineAndRunsACollection() {
        val install = System.getProperty("lh.cli.installDir")?.let { Path.of(it) }
        val script = install?.resolve(if (System.getProperty("os.name").lowercase().contains("win")) "bin/lh.bat" else "bin/lh")
        assumeTrue(script != null && Files.isRegularFile(script), "installed distribution not found at $install (run :cli:installDist); skipping the subprocess test")
        assumeTrue(lh.script.quickjs.QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")
        GraphQlHttpServer().use { gql -> SseServer().use { sse -> LineServer().use { tcp ->
            val fx = Fixture(tmp.resolve("col")).baseFiles(mapOf("gqlUrl" to gql.url, "sseUrl" to sse.url))
            fx.write("gql.req.yaml", """
                format: 1
                name: Hello
                protocol: graphql
                graphql:
                  url: "{{gqlUrl}}"
                  query: "{ hello }"
                assertions:
                  - type: jsonpath
                    path: ${'$'}.data.hello
                    op: eq
                    value: hello world
                scripts:
                  post: |
                    pm.test("script engine (native library) runs from the installed jars", () => pm.expect(pm.response.json().data.collection).to.eql("col-e2e"));
            """)
            fx.write("sse.req.yaml", """
                format: 1
                name: Events
                protocol: sse
                sse:
                  url: "{{sseUrl}}"
                  maxEvents: 3
                  durationMs: 5000
                assertions:
                  - type: message-count
                    op: eq
                    value: "3"
            """)
            fx.write("tcp.req.yaml", """
                format: 1
                name: Ping
                protocol: net
                net:
                  host: 127.0.0.1
                  port: ${tcp.port}
                  payload: "PING x\n"
                  framing: line
                  readUntil: "delimiter:\n"
                assertions:
                  - type: bodycontains
                    value: PONG x
            """)
            val reports = fx.reports
            val pb = ProcessBuilder(script!!.toString(), "run", fx.root.toString(), "--trust", "-e", "local", "-r", "json", "-o", reports.toString())
                .redirectErrorStream(true)
            pb.environment()["JAVA_HOME"] = System.getProperty("java.home")
            val proc = pb.start()
            val output = proc.inputStream.readBytes().toString(Charsets.UTF_8)
            assertTrue(proc.waitFor(120, TimeUnit.SECONDS), "lh did not finish")
            assertEquals(0, proc.exitValue(), output)
            val json = Files.readString(reports.resolve("lh-report.json"))
            for (name in listOf("Hello", "Events", "Ping")) assertTrue("\"name\": \"$name\"" in json && "\"passed\": true" in json, "$name missing in report\n$json")
            assertTrue("sk-live-SECRET-123" !in output + json, "secret leaked")
        } } }
    }
}
