package lh.e2e

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GraphQlSseE2eTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun natives() { assumeTrue(lh.script.quickjs.QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform") }

    private fun fixture(env: Map<String, String>) = Fixture(tmp.resolve("col")).baseFiles(env).also {
        it.write("api/_folder.yaml", """
            format: 1
            name: API
            headers:
              - key: X-Folder
                value: "folder-{{stage}}"
            vars:
              - key: who
                value: "{{stage}}-user"
            scripts:
              pre: |
                pm.variables.set("fromFolderPre", "pre-ok");
        """)
    }

    @Test fun graphqlQueryRunsFromCollectionFilesWithInheritanceScriptsAndAssertions() {
        GraphQlHttpServer().use { gql ->
            val fx = fixture(mapOf("gqlUrl" to gql.url))
            fx.write("api/hello.req.yaml", """
                format: 1
                name: Hello
                protocol: graphql
                graphql:
                  url: "{{gqlUrl}}"
                  query: |
                    query Hello(${'$'}name: String) { hello(name: ${'$'}name) auth collection }
                  variables: '{"name": "{{who}}"}'
                  operationName: Hello
                assertions:
                  - type: status
                    op: eq
                    value: "200"
                  - type: jsonpath
                    path: ${'$'}.data.hello
                    op: eq
                    value: hello e2e-user
                scripts:
                  post: |
                    pm.test("collection header reached the server", () => pm.expect(pm.response.json().data.collection).to.eql("col-e2e"));
                    pm.test("folder pre-script variable visible", () => pm.expect(pm.variables.get("fromFolderPre")).to.eql("pre-ok"));
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(0, run.code, run.cli.all)
            val item = with(run) { item("Hello") }
            with(run) {
                assertTrue(item.passed(), run.cli.all)
                assertEquals(4, item.tests().size, item.tests().toString())
                assertTrue(item.tests().all { it["passed"]!!.text() == "true" }, item.tests().toString())
            }
            val seen = gql.seen.single()
            assertEquals("Bearer sk-live-SECRET-123", seen.headers["authorization"])
            assertEquals("col-e2e", seen.headers["x-collection"])
            assertEquals("folder-e2e", seen.headers["x-folder"])
            assertTrue("\"name\": \"e2e-user\"" in seen.body || "\"name\":\"e2e-user\"" in seen.body, seen.body)
            // the secret must not leak into any report or the console
            for (text in listOf(run.cli.out, run.cli.err, run.junit, run.json.toString())) assertFalse("sk-live-SECRET-123" in text, "secret leaked")
        }
    }

    @Test fun graphqlSubscriptionStreamsMessagesIntoTheReport() {
        GraphQlWsServer().use { ws ->
            ws.arm()
            val fx = fixture(mapOf("gqlWsUrl" to ws.url))
            fx.write("api/ticks.req.yaml", """
                format: 1
                name: Ticks
                protocol: graphql
                graphql:
                  url: "{{gqlWsUrl}}"
                  query: |
                    subscription { tick }
                  subscriptionTransport: graphql-transport-ws
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(0, run.code, run.cli.all)
            with(run) {
                val item = item("Ticks")
                assertTrue(item.passed(), run.cli.all)
                val msgs = item.messages().filter { it["direction"]!!.text() == "in" }
                assertEquals(3, msgs.size, item.toString())
            }
        }
    }

    @Test fun sseStreamRunsFromCollectionFiles() {
        SseServer().use { sse ->
            val fx = fixture(mapOf("sseUrl" to sse.url))
            fx.write("api/events.req.yaml", """
                format: 1
                name: Events
                protocol: sse
                sse:
                  url: "{{sseUrl}}"
                  maxEvents: 3
                  durationMs: 5000
                assertions:
                  - type: jsonpath
                    path: ${'$'}[2].n
                    op: eq
                    value: "3"
                  - type: message-count
                    op: eq
                    value: "3"
                scripts:
                  post: |
                    pm.test("second event carries the collection header", () => pm.expect(pm.response.json()[1].col).to.eql("col-e2e"));
            """)
            val run = fx.run("--trust", "-e", "local")
            assertEquals(0, run.code, run.cli.all)
            with(run) {
                val item = item("Events")
                assertTrue(item.passed(), run.cli.all)
                assertEquals(3, item.messages().size, item.toString())
            }
            val seen = sse.seen.single()
            assertEquals("Bearer sk-live-SECRET-123", seen.headers["authorization"])
            assertEquals("col-e2e", seen.headers["x-collection"])
        }
    }
}
