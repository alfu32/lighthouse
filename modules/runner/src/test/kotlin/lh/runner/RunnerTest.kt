package lh.runner

import kotlinx.coroutines.runBlocking
import lh.exec.ExecEvent
import lh.http.HttpEngineConfig
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Scripts
import lh.storage.CollectionConfig
import lh.storage.FolderMeta
import lh.storage.ScriptSource
import lh.vars.Scope
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class RunnerTest {
    @TempDir lateinit var tmp: Path

    private fun runner(hooks: ScriptHooks = NoScriptHooks, auth: AuthApplier = AuthApplier()) =
        Runner(Engines.default(HttpEngineConfig(cookieStore = null)), hooks, auth)

    @Test fun runsRequestsInCollectionOrderWithInheritedBaseUrlHeadersAndVariables() {
        TestServer().use { srv ->
            val col = buildCollection(
                tmp.resolve("c"),
                CollectionConfig(name = "c", baseUrl = srv.base, headers = listOf(KeyValue("X-Custom", "from-collection")), vars = listOf(KeyValue("who", "world"))),
                root = listOf(get("01 hello", "/echo?name={{who}}")),
            )
            val report = runBlocking { runner().run(Planner.plan(col), null) }
            assertEquals(1, report.items.size)
            val item = report.items.single()
            assertEquals(200, item.status); assertTrue(item.passed, item.error)
            val seen = srv.seen.single()
            assertEquals("name=world", seen.query)
            assertEquals("from-collection", seen.headers["x-custom"])
            assertEquals(0, report.exitCode)
        }
    }

    @Test fun environmentSecretsAndCliVarsPrecedenceAndRedaction() {
        TestServer().use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("k", "collection"))),
                root = listOf(get("01", "/echo?k={{k}}&s={{apiSecret}}")))
            val env = Environment("dev", listOf(KeyValue("k", "env"), KeyValue("apiSecret", "s3cr3t-value", secret = true)))
            val logs = mutableListOf<String>()
            val report = runBlocking {
                runner().run(Planner.plan(col), env, RunOptions(vars = mapOf("k" to "cli"), environmentName = "dev")) { e ->
                    if (e is RunEvent.Exec && e.event is ExecEvent.Log) logs += (e.event as ExecEvent.Log).text
                }
            }
            assertEquals("k=cli&s=s3cr3t-value", srv.seen.single().query) // --var (runtime) beats environment beats collection
            assertTrue(report.items.single().logs.none { "s3cr3t-value" in it })
            assertEquals("dev", report.environment)
        }
    }

    @Test fun ciSecretsAreMaskedInLogsAndErrors() {
        val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c"), root = listOf(get("01", "http://127.0.0.1:1/{{token}}")))
        val report = runBlocking { runner().run(Planner.plan(col), null, RunOptions(secrets = mapOf("token" to "hunter2-hunter2"))) }
        val item = report.items.single()
        assertNotNull(item.error)
        assertFalse(item.error!!.contains("hunter2-hunter2"), item.error)
        assertFalse(item.logs.any { "hunter2-hunter2" in it })
    }

    @Test fun unresolvedVariablesAreWarned() {
        TestServer().use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo?x={{nope}}")))
            val item = runBlocking { runner().run(Planner.plan(col), null) }.items.single()
            assertTrue(item.logs.any { "unresolved variable(s): nope" in it }, item.logs.toString())
        }
    }

    @Test fun dataDrivenIterationsUseCsvRowsAndRunIterationScopedData() {
        TestServer().use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo?u={{user}}")))
            val data = DataFiles.parseCsv("user,role\nalice,admin\n\"bob, jr\",dev\n", ',')
            val report = runBlocking { runner().run(Planner.plan(col), null, RunOptions(data = data)) }
            assertEquals(listOf(1, 2), report.items.map { it.iteration })
            assertEquals(listOf("u=alice", "u=bob, jr"), srv.seen.map { java.net.URLDecoder.decode(it.query!!, "UTF-8") })
        }
    }

    @Test fun pathParamsAreSubstitutedAndDisabledQueryRowsIgnored() {
        TestServer().use { srv ->
            val http = HttpSpec("GET", "/echo/:id/items", pathParams = listOf(KeyValue(":id", "{{oid}}")),
                query = listOf(KeyValue("a", "1"), KeyValue("skipme", "2", enabled = false)))
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("oid", "o 7"))),
                root = listOf(get("01", "/echo/:id/items", http = http)))
            runBlocking { runner().run(Planner.plan(col), null) }
            assertEquals("/echo/o%207/items", srv.seen.single().rawPath)
            assertEquals("a=1", srv.seen.single().query)
        }
    }

    @Test fun declarativeAssertionsPassAndFailAndDisabledOnesAreSkipped() {
        TestServer().use { srv ->
            val asserts = listOf(
                Assertion("status", op = "eq", value = "200"),
                Assertion("jsonpath", path = "$.id", op = "eq", value = "42"),
                Assertion("jsonpath", path = "$.missing", op = "exists"),
                Assertion("status", op = "eq", value = "500", enabled = false),
                Assertion("time", op = "lt", value = "60000"),
            )
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo", assertions = asserts)))
            val report = runBlocking { runner().run(Planner.plan(col), null) }
            val item = report.items.single()
            assertEquals(4, item.tests.size)
            assertEquals(listOf(true, true, false, true), item.tests.map { it.passed })
            assertEquals(1, report.exitCode)
        }
    }

    @Test fun authAppliesBasicBearerAndApiKeyQuery() {
        TestServer().use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.Bearer("{{tok}}"), vars = listOf(KeyValue("tok", "abc"))),
                root = listOf(
                    get("01 inherit", "/echo"),
                    get("02 basic", "/echo").copy(auth = AuthSpec.Basic("u", "p")),
                    get("03 key", "/echo").copy(auth = AuthSpec.ApiKey("api_key", "k1", "query")),
                    get("04 none", "/echo").copy(auth = AuthSpec.NoAuth),
                ))
            runBlocking { runner().run(Planner.plan(col), null) }
            assertEquals("Bearer abc", srv.seen[0].headers["authorization"])
            assertEquals("Basic dTpw", srv.seen[1].headers["authorization"])
            assertEquals("api_key=k1", srv.seen[2].query)
            assertEquals(null, srv.seen[3].headers["authorization"])
        }
    }

    @Test fun oauthClientCredentialsTokenIsFetchedOnceAndAttached() {
        TestServer().use { srv ->
            val engines = Engines.default(HttpEngineConfig(cookieStore = null))
            val oauth = OAuthRuntime(EngineTokenHttp(engines.getValue("http")), "c")
            val cfg = mapOf("grant_type" to "client_credentials", "access_token_url" to "${srv.base}/token", "client_id" to "cid", "client_secret" to "sec", "scope" to "read")
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.OAuth2(cfg)),
                root = listOf(get("01", "/echo"), get("02", "/echo")))
            val report = runBlocking { Runner(engines, auth = AuthApplier(oauth)).run(Planner.plan(col), null) }
            assertTrue(report.passed, report.items.mapNotNull { it.error }.toString())
            assertEquals(1, srv.tokensIssued)
            assertEquals(listOf("Bearer tok-1", "Bearer tok-1"), srv.seen.filter { it.path == "/echo" }.map { it.headers["authorization"] })
            val tokenReq = srv.seen.first { it.path == "/token" }
            assertTrue("grant_type=client_credentials" in tokenReq.body && "scope=read" in tokenReq.body, tokenReq.body)
            assertEquals("Basic Y2lkOnNlYw==", tokenReq.headers["authorization"])
        }
    }

    @Test fun oauthFailureBecomesRequestError() {
        TestServer().use { srv ->
            val engines = Engines.default(HttpEngineConfig(cookieStore = null))
            val oauth = OAuthRuntime(EngineTokenHttp(engines.getValue("http")), "c")
            val cfg = mapOf("grant_type" to "client_credentials", "access_token_url" to "${srv.base}/status/401", "client_id" to "x")
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.OAuth2(cfg)), root = listOf(get("01", "/echo")))
            val item = runBlocking { Runner(engines, auth = AuthApplier(oauth)).run(Planner.plan(col), null) }.items.single()
            assertTrue(item.error!!.startsWith("auth failed"), item.error)
            assertEquals(0, srv.seen.count { it.path == "/echo" })
        }
    }

    @Test fun scriptFlowSkipNextRequestAndVariableMutationsWithFakeHooks() {
        TestServer().use { srv ->
            val s = { code: String -> Scripts(pre = code) }
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(
                get("01 first", "/echo?n=1", Scripts(post = "x")),
                get("02 skipped", "/echo?n=2", s("skip")),
                get("03 third", "/echo?n={{n}}", Scripts(pre = "y", post = "z")),
                get("04 never", "/echo?n=4"),
            ))
            val hooks = FakeHooks { c ->
                when {
                    c.requestName == "01 first" && c.phase == ScriptPhase.POST_RESPONSE -> ScriptOutcome(
                        updates = listOf(VarUpdate(Scope.RUNTIME, "n", "three")), nextRequestSet = true, nextRequest = "02 skipped",
                        tests = listOf(ScriptTest("ran", true)),
                    )
                    c.requestName == "02 skipped" && c.phase == ScriptPhase.PRE_REQUEST -> ScriptOutcome(skip = true)
                    else -> ScriptOutcome()
                }
            }
            // 02 skips and sets "next = 03" through a second hook outcome
            val hooks2 = FakeHooks { c ->
                val o = hooks.fn(c)
                if (c.requestName == "02 skipped") o.copy(nextRequestSet = true, nextRequest = "03 third")
                else if (c.requestName == "03 third" && c.phase == ScriptPhase.PRE_REQUEST) ScriptOutcome(headers = mapOf("X-From-Script" to "yes"))
                else if (c.requestName == "03 third" && c.phase == ScriptPhase.POST_RESPONSE) ScriptOutcome(nextRequestSet = true, nextRequest = null)
                else o
            }
            val report = runBlocking { runner(hooks2).run(Planner.plan(col), null, RunOptions(scriptsTrusted = true)) }
            assertEquals(listOf("01 first", "02 skipped", "03 third"), report.items.map { it.name })
            assertEquals(listOf("/echo", "/echo"), srv.seen.map { it.path })
            assertEquals("n=three", srv.seen[1].query)
            assertEquals("yes", srv.seen[1].headers["x-from-script"])
            assertTrue(report.items[0].tests.single().passed)
        }
    }

    @Test fun untrustedCollectionsDoNotRunScriptsAndWarn() {
        TestServer().use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo", Scripts(pre = "boom"))))
            val hooks = FakeHooks { ScriptOutcome(error = "should not run") }
            val item = runBlocking { runner(hooks).run(Planner.plan(col), null) }.items.single()
            assertEquals(0, hooks.calls.size)
            assertTrue(item.logs.any { "not trusted" in it })
            assertTrue(item.passed)
        }
    }

    @Test fun scriptErrorFailsTheRequestAndDoesNotSend() {
        TestServer().use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo", Scripts(pre = "x"))))
            val hooks = FakeHooks { ScriptOutcome(error = "request: ReferenceError: nope") }
            val item = runBlocking { runner(hooks).run(Planner.plan(col), null, RunOptions(scriptsTrusted = true)) }.items.single()
            assertTrue(item.error!!.contains("ReferenceError"), item.error)
            assertEquals(0, srv.seen.size)
        }
    }

    @Test fun bailStopsAfterFirstFailure() {
        TestServer().use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(
                get("01", "/echo", assertions = listOf(Assertion("status", op = "eq", value = "201"))), get("02", "/echo")))
            val report = runBlocking { runner().run(Planner.plan(col), null, RunOptions(bail = true)) }
            assertEquals(1, report.items.size)
            assertEquals(1, report.exitCode)
        }
    }

    @Test fun folderAndRequestSelection() {
        TestServer().use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base),
                root = listOf(get("01 root", "/echo?r=1")),
                folders = mapOf("users" to (FolderMeta(name = "Users", headers = listOf(KeyValue("X-Custom", "folder"))) to listOf(get("01 list", "/echo?u=1"), get("02 get", "/echo?u=2")))))
            assertEquals(2, Planner.plan(col, folder = "users").items.size)
            assertEquals(2, Planner.plan(col, folder = "Users").items.size)
            assertEquals("02 get", Planner.plan(col, request = "02 get").items.single().name)
            val report = runBlocking { runner().run(Planner.plan(col, folder = "users"), null) }
            assertEquals(listOf("folder", "folder"), srv.seen.map { it.headers["x-custom"] })
            assertEquals("users", report.items.first().folder)
            assertFailsPlan { Planner.plan(col, folder = "nope") }
            assertFailsPlan { Planner.plan(col, request = "nope") }
        }
    }

    @Test fun seedMakesDynamicVariablesReproducible() {
        TestServer().use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo?i={{\$randomInt}}&g={{\$guid}}")))
            repeat(2) { runBlocking { runner().run(Planner.plan(col), null, RunOptions(seed = 7)) } }
            assertEquals(srv.seen[0].query, srv.seen[1].query)
        }
    }

    @Test fun multipartDisabledPartsAreDropped() {
        TestServer().use { srv ->
            val http = HttpSpec("POST", "/echo", body = Body.Multipart(listOf(
                lh.model.MultipartPart("a", value = "1"), lh.model.MultipartPart("b", value = "2", enabled = false))))
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo", http = http)))
            runBlocking { runner().run(Planner.plan(col), null) }
            val body = srv.seen.single().body
            assertTrue("name=\"a\"" in body && "name=\"b\"" !in body, body)
        }
    }

    private fun assertFailsPlan(f: () -> Unit) {
        try { f(); throw AssertionError("expected PlanException") } catch (_: PlanException) {}
    }
}
