package lh.runner

import kotlinx.coroutines.runBlocking
import lh.http.HttpEngineConfig
import lh.model.Environment
import lh.model.KeyValue
import lh.model.Scripts
import lh.script.quickjs.QuickJsScriptEngine
import lh.storage.CollectionConfig
import lh.storage.FolderMeta
import lh.vars.SecretProvider
import lh.vars.SecretProviders
import lh.vars.SecretValue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The scripts' `variables` API (FR-JS-14) through the runner and the real QuickJS engine. */
class ScriptVariablesRunTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun requireNatives() = assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")

    private val trusted = RunOptions(scriptsTrusted = true)

    private fun <T> withRunner(block: suspend (Runner, TestServer) -> T): T =
        TestServer().use { srv ->
            QuickJsScriptEngine(1).use { js ->
                val engines = Engines.default(HttpEngineConfig(cookieStore = null))
                runBlocking { block(Runner(engines, ScriptSessionHooks(js, EngineHttpBridge(engines.getValue("http")))), srv) }
            }
        }

    @Test fun aValueSetInAPostScriptReachesTheNextRequestAndRuntimeShadowsTheEnvironment() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(
                get("01", "/echo", Scripts(post = "variables.set('token', 'T-' + lh.response.json().id); variables.set('who', 'runtime')")),
                get("02", "/echo?t={{token}}&w={{who}}", Scripts(tests = "lh.test('seen by tests too', () => lh.expect(variables.get('token')).to.equal('T-42'))")),
            ))
            val report = runner.run(Planner.plan(col), Environment("e", listOf(KeyValue("who", "env"))), trusted)
            assertEquals("t=T-42&w=runtime", srv.seen[1].query)
            assertTrue(report.items[1].tests.single().passed, report.items[1].tests.toString() + report.items[1].error)
        }
    }

    @Test fun aPreScriptWriteIsUsedByTheRequestThatIsAboutToBeSent() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("tail", "/{{id}}"))), root = listOf(
                get("01", "/items{{tail}}", Scripts(pre = "variables.set('id', '7')")),
            ))
            val rep = runner.run(Planner.plan(col), null, trusted)
            assertEquals("/items/7", srv.seen.singleOrNull()?.path ?: rep.items.map { it.error }.toString(), "dependents are re-evaluated after the pre-request script: collection var 'tail' picked up the new 'id'")
        }
    }

    @Test fun oneGuidIsSharedByThePreScriptTheSentRequestAndThePostScript() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("corr", "{{\$guid}}"))), root = listOf(
                get("01", "/echo?id={{corr}}", Scripts(pre = "variables.set('seenInPre', variables.get('corr'))", tests = "lh.test('same in tests', () => lh.expect(variables.get('corr')).to.equal(variables.get('seenInPre')))")),
                get("02", "/echo?id={{corr}}"),
            ))
            val report = runner.run(Planner.plan(col), null, trusted)
            val first = srv.seen[0].query!!.removePrefix("id="); val second = srv.seen[1].query!!.removePrefix("id=")
            assertTrue(Regex("[0-9a-f-]{36}").matches(first), first)
            assertTrue(report.items[0].tests.single().passed, report.items[0].tests.toString() + report.items[0].error)
            assertNotEquals(first, second, "a new request execution gets a new dynamic value")
        }
    }

    @Test fun folderAndRequestScopeWritesLastForTheRunAndAreNeverWrittenToFiles() {
        withRunner { runner, srv ->
            val folder = FolderMeta(vars = listOf(KeyValue("page", "1")))
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), folders = mapOf(
                "f" to (folder to listOf(
                    get("01", "/echo?page={{page}}&only={{only}}", Scripts(pre = "variables.set('page', '2', { scope: 'folder' }); variables.set('only', 'once', { scope: 'request' })")),
                    get("02", "/echo?page={{page}}", Scripts(tests = "lh.test('request scope did not leak', () => lh.expect(variables.has('only')).to.be.false)")),
                )),
            ))
            val before = tmp.resolve("c").toFile().walkTopDown().filter { it.isFile }.associate { it.relativeTo(tmp.resolve("c").toFile()).path to it.readText() }
            val report = runner.run(Planner.plan(col), null, trusted)
            assertEquals(2, srv.seen.size, report.items.map { it.error + it.logs }.toString())
            assertEquals("page=2&only=once", srv.seen[0].query)
            assertEquals("page=2", srv.seen[1].query, "folder scope persists across the folder for the run")
            assertTrue(report.items[1].tests.single().passed, "request scope lasts for one request only: " + report.items[1].tests + report.items[1].error)
            assertTrue(report.items[0].logs.any { it.contains("not persisted") }, report.items[0].logs.toString())
            val after = tmp.resolve("c").toFile().walkTopDown().filter { it.isFile }.associate { it.relativeTo(tmp.resolve("c").toFile()).path to it.readText() }
            assertEquals(before, after, "scripts never write the collection's definition files")
        }
    }

    @Test fun scriptsSeeEverySourceThroughOneApiAndWhereReportsTheDefiningFolder() {
        withRunner { runner, srv ->
            val outer = FolderMeta(vars = listOf(KeyValue("tier", "outer"), KeyValue("svc.name", "orders")))
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("fromCol", "{{host}}/{{svc.name}}"))), folders = mapOf(
                "f" to (outer to listOf(get("01", "/echo", Scripts(tests = """
                    lh.test('env + collection + folder in one namespace', () => {
                      lh.expect(variables.get('host')).to.equal('env.test');
                      lh.expect(variables.get('fromCol')).to.equal('env.test/orders');
                      lh.expect(variables.get('svc')).to.eql({ name: 'orders' });
                      lh.expect(variables.where('tier')).to.include({ scope: 'folder', origin: 'f' });
                      lh.expect(variables.where('host')).to.include({ scope: 'environment', origin: 'dev' });
                      lh.expect(variables.where('fromCol').scope).to.equal('collection');
                    });
                """.trimIndent())))),
            ))
            val report = runner.run(Planner.plan(col), Environment("dev", listOf(KeyValue("host", "env.test"))), RunOptions(scriptsTrusted = true, environmentName = "dev"))
            assertTrue(report.items.single().tests.single().passed, report.items.single().tests.toString() + report.items.single().error)
        }
    }

    @Test fun secretsSetByScriptsAreRedactedFromReportsAndLogs() {
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(
                get("01", "/echo", Scripts(post = "variables.set('apiKey', 'hunter2-top-secret', { secret: true }); console.log('key is ' + variables.get('apiKey'))")),
                get("02", "/echo?k={{apiKey}}", Scripts(post = "console.log('again ' + variables.get('apiKey'))")),
            ))
            val report = runner.run(Planner.plan(col), null, trusted)
            val text = report.items.flatMap { it.logs }.joinToString("\n")
            assertFalse(text.contains("hunter2-top-secret"), text)
            assertEquals("k=hunter2-top-secret", srv.seen[1].query, "the secret is still used on the wire")
        }
    }

    @Test fun vaultReferencesAreOnlyResolvedWhenAScriptAsksForThem() {
        val lookups = AtomicInteger()
        val provider = object : SecretProvider {
            override val prefix = "kp"
            override val isUnlocked = true
            override fun resolve(ref: String): SecretValue? { lookups.incrementAndGet(); return SecretValue("vault-$ref", "test") }
        }
        withRunner { runner, srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("pw", "{{kp:Bank/Login#Password}}"))), root = listOf(
                get("01", "/echo", Scripts(tests = """
                    lh.test('a plain read leaves the reference alone', () => lh.expect(variables.get('pw')).to.equal('{{kp:Bank/Login#Password}}'));
                    lh.test('resolve() asks the vault', async () => lh.expect(await variables.resolve('pw')).to.equal('vault-Bank/Login#Password'));
                """.trimIndent())),
            ))
            val report = runner.run(Planner.plan(col), null, RunOptions(scriptsTrusted = true, secretProviders = SecretProviders().register(provider)))
            assertTrue(report.items.single().tests.all { it.passed }, report.items.single().tests.toString() + report.items.single().error)
            assertEquals(1, lookups.get(), "resolved once (memoized), and only because the script asked")
        }
    }
}
