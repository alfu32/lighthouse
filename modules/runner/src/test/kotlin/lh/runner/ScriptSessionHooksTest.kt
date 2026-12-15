package lh.runner

import kotlinx.coroutines.runBlocking
import lh.http.HttpEngineConfig
import lh.model.Scripts
import lh.script.quickjs.QuickJsScriptEngine
import lh.storage.CollectionConfig
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The runner against the real QuickJS engine (skipped where libqjs is not bundled). */
class ScriptSessionHooksTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun requireNatives() = assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")

    private fun <T> withRunner(block: suspend (Runner, TestServer) -> T): T =
        TestServer().use { srv ->
            QuickJsScriptEngine(1).use { js ->
                val engines = Engines.default(HttpEngineConfig(cookieStore = null))
                val runner = Runner(engines, ScriptSessionHooks(js, EngineHttpBridge(engines.getValue("http"))))
                runBlocking { block(runner, srv) }
            }
        }

    private val trusted = RunOptions(scriptsTrusted = true)

    @Test fun testsPassFailAndReportMessages() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo", Scripts(tests = """
                lh.test('status is 200', () => lh.expect(lh.response.code).to.equal(200));
                lh.test('has id', () => lh.expect(lh.response.json()).to.have.property('id', 42));
                lh.test('wrong', () => lh.expect(lh.response.code).to.equal(201));
                lh.test('async ok', async () => { await Promise.resolve(); lh.expect([1,2]).to.include(2); });
                lh.test('negation', () => lh.expect('abc').to.not.include('z'));
            """.trimIndent()))))
            val item = runner.run(Planner.plan(col), null, trusted).items.single()
            assertEquals(listOf(true, true, false, true, true), item.tests.map { it.passed }, item.tests.toString())
            assertTrue(item.tests[2].message!!.contains("expected 200 to equal 201"), item.tests[2].message)
        }
    }

    @Test fun variablesFlowFromPostResponseIntoTheNextRequestAndPreScriptsMutateTheRequest() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(
                get("01 login", "/echo", Scripts(post = "lh.variables.set('token', 'T-' + lh.response.json().id); lh.environment.set('seen', 'yes')")),
                get("02 use", "/echo?t={{token}}", Scripts(pre = "lh.request.headers.set('X-Custom', 'from-' + lh.environment.get('seen')); console.log('pre for', lh.info.requestName)")),
            ))
            val report = runner.run(Planner.plan(col), null, trusted)
            assertEquals("t=T-42", srv.seen[1].query)
            assertEquals("from-yes", srv.seen[1].headers["x-custom"])
            assertTrue(report.items[1].logs.any { it.contains("pre for 02 use") }, report.items[1].logs.toString())
        }
    }

    @Test fun skipRequestAndSetNextRequestWork() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(
                get("01", "/echo?n=1", Scripts(post = "lh.setNextRequest('03')")),
                get("02", "/echo?n=2", Scripts(pre = "lh.execution.skipRequest()")),
                get("03", "/echo?n=3", Scripts(post = "lh.setNextRequest(null)")),
                get("04", "/echo?n=4"),
            ))
            val report = runner.run(Planner.plan(col), null, trusted)
            assertEquals(listOf("01", "03"), report.items.map { it.name })
            assertEquals(listOf("n=1", "n=3"), srv.seen.map { it.query })
        }
    }

    @Test fun scriptExceptionsFailTheRequestWithOriginAndNothingIsSent() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo", Scripts(pre = "undefinedFunction()"))))
            val item = runner.run(Planner.plan(col), null, trusted).items.single()
            assertTrue(item.error!!.contains("request:") && item.error!!.contains("ReferenceError"), item.error)
            assertEquals(0, srv.seen.size)
        }
    }

    @Test fun syntaxErrorsAreReportedPerScript() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo", Scripts(post = "let x = ;"))))
            val item = runner.run(Planner.plan(col), null, trusted).items.single()
            assertTrue(item.error!!.contains("SyntaxError"), item.error)
        }
    }

    @Test fun sendRequestFromScriptsGoesThroughTheEngine() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo", Scripts(post = """
                const r = await lh.sendRequest({ method: 'GET', url: lh.environment.get('base') + '/status/200' });
                lh.test('inner call worked', () => lh.expect(r.code).to.equal(200));
            """.trimIndent()))))
            val env = lh.model.Environment("e", listOf(lh.model.KeyValue("base", srv.base)))
            val item = runner.run(Planner.plan(col), env, trusted).items.single()
            assertTrue(item.tests.single().passed, item.tests.toString() + item.error)
            assertEquals(listOf("/echo", "/status/200"), srv.seen.map { it.path })
        }
    }

    @Test fun scriptsSeeScopedVariablesAndIterationData() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo", Scripts(tests = """
                lh.test('data visible', () => lh.expect(lh.iterationData.get('user')).to.equal('alice'));
                lh.test('info', () => lh.expect(lh.info.iteration).to.equal(0));
            """.trimIndent()))))
            val item = runner.run(Planner.plan(col), null, RunOptions(scriptsTrusted = true, data = listOf(mapOf("user" to "alice")))).items.single()
            assertTrue(item.tests.all { it.passed }, item.tests.toString())
            assertFalse(item.tests.isEmpty())
        }
    }
}
