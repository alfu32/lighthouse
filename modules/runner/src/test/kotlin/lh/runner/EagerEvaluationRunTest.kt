package lh.runner

import kotlinx.coroutines.runBlocking
import lh.http.HttpEngineConfig
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.model.Scripts
import lh.model.Body
import lh.storage.CollectionConfig
import lh.storage.FolderMeta
import lh.vars.Scope
import lh.vars.SecretProvider
import lh.vars.SecretProviders
import lh.vars.SecretValue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** FR-ENV-01/13 through the runner: environment variables reach collection/folder values; evaluation is eager and shared. */
class EagerEvaluationRunTest {
    @TempDir lateinit var tmp: Path

    private fun runner(hooks: ScriptHooks = NoScriptHooks) = Runner(Engines.default(HttpEngineConfig(cookieStore = null)), hooks)

    private fun get(name: String, url: String, headers: List<KeyValue> = emptyList(), vars: List<KeyValue> = emptyList(), body: Body = Body.None) =
        Request(name = name, vars = vars, http = HttpSpec("POST", url, headers = headers, body = body))

    @Test fun environmentVariablesReachCollectionAndFolderValues() {
        TestServer().use { srv ->
            val col = buildCollection(
                tmp.resolve("c"),
                CollectionConfig(name = "c", baseUrl = "{{host}}/api", vars = listOf(KeyValue("fromCollection", "{{envOnly}}-c")), headers = listOf(KeyValue("X-Coll", "{{envOnly}}"))),
                folders = mapOf("f" to (FolderMeta(vars = listOf(KeyValue("fromFolder", "{{fromCollection}}-f")), headers = listOf(KeyValue("X-Custom", "{{fromFolder}}"))) to
                    listOf(get("in", "/echo")))),
            )
            val env = Environment("dev", listOf(KeyValue("envOnly", "E"), KeyValue("host", srv.base)))
            val report = runBlocking { runner().run(Planner.plan(col), env) }
            assertTrue(report.items.all { it.passed }, report.items.map { it.error }.toString())
            val seen = srv.seen.single { it.path == "/api/echo" }
            assertEquals("E", seen.headers["x-coll"])
            assertEquals("E-c-f", seen.headers["x-custom"])
        }
    }

    @Test fun aRequestLevelOverrideChangesTheCollectionValueThatUsesIt() {
        TestServer().use { srv ->
            val col = buildCollection(
                tmp.resolve("c"),
                CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("label", "{{who}}-label")), headers = listOf(KeyValue("X-Custom", "{{label}}"))),
                root = listOf(get("a", "/a"), get("b", "/b", vars = listOf(KeyValue("who", "request")))),
            )
            val env = Environment("dev", listOf(KeyValue("who", "env")))
            runBlocking { runner().run(Planner.plan(col), env) }
            assertEquals("env-label", srv.seen.single { it.path == "/a" }.headers["x-custom"])
            assertEquals("request-label", srv.seen.single { it.path == "/b" }.headers["x-custom"], "evaluation uses the final context of THAT request")
        }
    }

    @Test fun dynamicVariablesAreEvaluatedOncePerRequestRunAndAreFreshForTheNextOne() {
        TestServer().use { srv ->
            val col = buildCollection(
                tmp.resolve("c"),
                CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("rid", "{{\$guid}}")), headers = listOf(KeyValue("X-Custom", "{{rid}}"))),
                root = listOf(get("a", "/a", body = Body.Text("text/plain", "{{\$guid}}|{{rid}}|{{\$guid}}")), get("b", "/b")),
            )
            runBlocking { runner().run(Planner.plan(col), null) }
            val a = srv.seen.single { it.path == "/a" }
            val parts = a.body.split("|")
            assertEquals(1, (parts + a.headers["x-custom"]).toSet().size, "one value for the whole request: $parts / ${a.headers["x-custom"]}")
            assertTrue(srv.seen.single { it.path == "/b" }.headers["x-custom"] != a.headers["x-custom"], "the next request evaluates again")
        }
    }

    @Test fun aScriptThatChangesARuntimeVariableIsSeenByDependentsOfTheNextEvaluation() {
        TestServer().use { srv ->
            val hooks = FakeHooks { c ->
                if (c.requestName == "a" && c.phase == ScriptPhase.PRE_REQUEST) ScriptOutcome(updates = listOf(VarUpdate(Scope.RUNTIME, "host", "from-script")))
                else ScriptOutcome()
            }
            val col = buildCollection(
                tmp.resolve("c"),
                CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("label", "{{host}}!")), headers = listOf(KeyValue("X-Custom", "{{label}}"))),
                root = listOf(get("a", "/a").copy(scripts = Scripts(pre = "// the hook decides")), get("b", "/b")),
            )
            val env = Environment("dev", listOf(KeyValue("host", "env")))
            runBlocking { runner(hooks).run(Planner.plan(col), env, RunOptions(scriptsTrusted = true)) }
            assertEquals("from-script!", srv.seen.single { it.path == "/a" }.headers["x-custom"], "evaluated after the pre-request script ran")
            assertEquals("from-script!", srv.seen.single { it.path == "/b" }.headers["x-custom"])
        }
    }

    @Test fun aVaultReferenceNobodyUsesIsNeverResolved() {
        val resolves = AtomicInteger()
        val provider = object : SecretProvider {
            override val prefix = "kp"
            override val isUnlocked = true
            override fun resolve(ref: String): SecretValue? { resolves.incrementAndGet(); return SecretValue("vault-$ref", "test") }
        }
        TestServer().use { srv ->
            val col = buildCollection(
                tmp.resolve("c"),
                CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("unused", "{{kp:Never/Used#Password}}"), KeyValue("used", "{{kp:Used/Entry#Password}}")),
                    headers = listOf(KeyValue("X-Custom", "{{used}}"))),
                root = listOf(get("a", "/a")),
            )
            val providers = SecretProviders().register(provider)
            val report = runBlocking { runner().run(Planner.plan(col), null, RunOptions(secretProviders = providers)) }
            assertTrue(report.items.all { it.passed }, report.items.map { it.error }.toString())
            assertEquals("vault-Used/Entry#Password", srv.seen.single().headers["x-custom"])
            assertEquals(1, resolves.get(), "only the used reference was resolved, and only once")
        }
    }
}
