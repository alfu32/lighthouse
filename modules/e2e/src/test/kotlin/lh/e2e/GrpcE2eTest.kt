package lh.e2e

import lh.grpc.GrpcSchemaService
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GrpcE2eTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun natives() { assumeTrue(lh.script.quickjs.QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform") }

    private fun withServer(block: (Fixture, GrpcGreeterServer) -> Unit) {
        val fx = Fixture(tmp.resolve("col"))
        Files.createDirectories(fx.root.resolve("protos/common"))
        Files.writeString(fx.root.resolve("protos/hello.proto"), HELLO_PROTO)
        Files.writeString(fx.root.resolve("protos/common/common.proto"), COMMON_PROTO)
        val schema = GrpcSchemaService().loadProtos(listOf("hello.proto"), listOf(fx.root.resolve("protos").toString()))
        GrpcGreeterServer(schema).use { srv ->
            fx.baseFiles(mapOf("grpcTarget" to srv.target))
            block(fx, srv)
        }
    }

    @Test fun unaryAndServerStreamingFromProtoFilesRelativeToTheCollection() = withServer { fx, srv ->
        fx.write("hello.req.yaml", """
            format: 1
            name: Say hello
            protocol: grpc
            grpc:
              target: "{{grpcTarget}}"
              service: lh.e2e.Greeter
              method: SayHello
              protoFiles:
                - hello.proto
              importPaths:
                - protos
              messages:
                - '{"name": "{{stage}}"}'
            assertions:
              - type: status
                op: eq
                value: "0"
              - type: jsonpath
                path: ${'$'}.text
                op: eq
                value: hello e2e
              - type: jsonpath
                path: ${'$'}.collection
                op: eq
                value: col-e2e
            scripts:
              post: |
                pm.test("script sees the reply", () => pm.expect(pm.response.json().text).to.eql("hello e2e"));
        """)
        fx.write("countdown.req.yaml", """
            format: 1
            name: Countdown
            protocol: grpc
            grpc:
              target: "{{grpcTarget}}"
              service: lh.e2e.Greeter
              method: Countdown
              protoFiles:
                - protos/hello.proto
              importPaths:
                - protos
              messages:
                - '{"count": 3}'
            assertions:
              - type: message-count
                op: eq
                value: "3"
              - type: jsonpath
                path: ${'$'}[0].n
                op: eq
                value: "3"
        """)
        // Run from a *different* working directory than the collection: relative proto paths must resolve inside the collection.
        val run = fx.run("--trust", "-e", "local")
        assertEquals(0, run.code, run.cli.all)
        with(run) {
            assertTrue(item("Say hello").passed(), run.cli.all)
            assertTrue(item("Countdown").passed(), run.cli.all)
            assertEquals(3, item("Countdown")["messagesIn"]!!.text().toInt())
        }
        assertEquals("Bearer sk-live-SECRET-123", srv.lastMetadata!!.get(io.grpc.Metadata.Key.of("authorization", io.grpc.Metadata.ASCII_STRING_MARSHALLER)))
        for (text in listOf(run.cli.out, run.cli.err, run.junit, run.json.toString())) assertFalse("sk-live-SECRET-123" in text, "secret leaked")
    }

    @Test fun reflectionNeedsNoProtoFiles() = withServer { fx, _ ->
        fx.write("reflect.req.yaml", """
            format: 1
            name: Via reflection
            protocol: grpc
            grpc:
              target: "{{grpcTarget}}"
              service: lh.e2e.Greeter
              method: SayHello
              useReflection: true
              messages:
                - '{"name": "reflected"}'
            assertions:
              - type: jsonpath
                path: ${'$'}.text
                op: eq
                value: hello reflected
        """)
        val run = fx.run("--trust", "-e", "local")
        assertEquals(0, run.code, run.cli.all)
        with(run) { assertTrue(item("Via reflection").passed(), run.cli.all) }
    }

    @Test fun grpcErrorStatusFailsAnAssertionAndExitsWithOne() = withServer { fx, _ ->
        fx.write("fail.req.yaml", """
            format: 1
            name: Not found
            protocol: grpc
            grpc:
              target: "{{grpcTarget}}"
              service: lh.e2e.Greeter
              method: Fail
              protoFiles: [hello.proto]
              importPaths: [protos]
            assertions:
              - type: status
                op: eq
                value: "0"
        """)
        val run = fx.run("--trust", "-e", "local")
        assertEquals(1, run.code, run.cli.all)
        with(run) {
            val item = item("Not found")
            assertFalse(item.passed())
            assertEquals("5", item["status"]!!.text(), "NOT_FOUND maps to status 5: ${run.cli.all}")
            assertTrue(item.tests().any { it["passed"]!!.text() == "false" }, item.toString())
        }
    }
}
