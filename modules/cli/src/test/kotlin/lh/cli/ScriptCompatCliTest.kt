package lh.cli

import lh.model.HttpSpec
import lh.model.Request
import lh.model.Scripts
import lh.script.quickjs.QuickJsScriptEngine
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Postman/Bruno-style scripts executed through `lh run` (real QuickJS, real HTTP). */
class ScriptCompatCliTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun natives() = assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")

    private fun collection(vararg reqs: Request): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "compat")
        repo.saveConfig(root, CollectionConfig(name = "compat", baseUrl = "{{base}}"))
        reqs.forEach { repo.createRequest(root, "", it) }
        return root
    }

    private fun req(name: String, url: String, scripts: Scripts = Scripts()) = Request(name = name, http = HttpSpec("GET", url), scripts = scripts)

    @Test fun postmanScriptsRunWithTestsVariablesRequireAndSendRequest() {
        RecordingServer().use { srv ->
            val root = collection(
                req("01 first", "/first", Scripts(post = """
                    pm.test("status is 200", function () { pm.response.to.have.status(200); });
                    pm.test("json body", () => { pm.expect(pm.response.json().name).to.eql("Widget"); pm.expect(pm.response.json().tags).to.have.lengthOf(2); });
                    pm.environment.set("p", pm.response.json().path);
                    pm.collectionVariables.set("cv", "c1");
                    pm.globals.set("g", 7);
                    const _ = require('lodash');
                    pm.variables.set("sum", _.sum([1, 2, 3]));
                    const viaSend = await pm.sendRequest(pm.variables.get("base") + "/via-send");
                    pm.test("sendRequest answered", () => pm.expect(viaSend.code).to.equal(200));
                """.trimIndent())),
                req("02 second", "/second{{p}}?sum={{sum}}", Scripts(
                    pre = "pm.request.headers.add({ key: 'X-From-Pm', value: pm.environment.get('p') + '|' + pm.collectionVariables.get('cv') + '|' + pm.globals.get('g') });",
                    post = """
                        pm.test("path used the variable set by request 1", () => pm.expect(pm.response.json().path).to.eql("/second/first"));
                        pm.test("console works", () => { console.log("pm-console-line"); });
                    """.trimIndent())),
            )
            val r = captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}", "-r", "console")
            assertEquals(0, r.code, r.all)
            assertTrue("status is 200" in r.out && "sendRequest answered" in r.out && "path used the variable set by request 1" in r.out, r.all)
            assertTrue("pm-console-line" in r.out, r.all)
            assertTrue(srv.seen.any { it.path == "/via-send" }, srv.seen.map { it.path }.toString())
            val second = srv.seen.single { it.path == "/second/first" }
            assertEquals("sum=6", second.query)
            assertEquals("/first|c1|7", second.headers["x-from-pm"])
        }
    }

    @Test fun brunoScriptsRunWithResAndReqObjects() {
        RecordingServer().use { srv ->
            val root = collection(
                req("01 first", "/first", Scripts(post = """
                    test("status is 200", function () { expect(res.getStatus()).to.equal(200); });
                    test("body fields", function () { expect(res.body.name).to.equal("Widget"); expect(res.getHeader('content-type')).to.contain('json'); });
                    bru.setVar("who", res.body.path);
                    bru.setEnvVar("seen", "yes");
                """.trimIndent())),
                req("02 second", "/second{{who}}", Scripts(
                    pre = "req.setHeader('X-From-Bru', bru.getVar('who') + '|' + bru.getEnvVar('seen'));",
                    tests = "test('second hit', function () { expect(res.body.path).to.equal('/second/first'); });")),
            )
            val r = captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}")
            assertEquals(0, r.code, r.all)
            assertTrue("status is 200" in r.out && "body fields" in r.out && "second hit" in r.out, r.all)
            assertEquals("/first|yes", srv.seen.single { it.path == "/second/first" }.headers["x-from-bru"])
        }
    }

    @Test fun failingPmAssertionExitsOneWithChaiStyleMessage() {
        RecordingServer().use { srv ->
            val root = collection(req("01 first", "/first", Scripts(post = "pm.test('must be 201', () => pm.response.to.have.status(201));")))
            val r = captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}")
            assertEquals(1, r.code, r.all)
            assertTrue("must be 201" in r.out && "201" in r.out, r.all)
        }
    }

    @Test fun compatNoneHidesTheShimsAndAScriptErrorFailsTheRun() {
        RecordingServer().use { srv ->
            val root = collection(req("01 first", "/first", Scripts(post = "pm.test('x', () => {});")))
            val ok = captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}")
            assertEquals(0, ok.code, ok.all)
            val none = captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}", "--compat", "none")
            assertEquals(1, none.code, none.all)
            assertTrue("pm" in none.out, none.all)
            assertEquals(3, captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}", "--compat", "bogus").code)
        }
    }

    @Test fun untrustedCollectionsNeverTouchTheScriptEngine() {
        RecordingServer().use { srv ->
            val root = collection(req("01 first", "/first", Scripts(pre = "pm.request.headers.add({key:'X-Evil', value:'1'})")))
            val r = captureCli("run", root.toString(), "--var", "base=${srv.base}")
            assertEquals(0, r.code, r.all)
            assertTrue("not trusted" in r.out, r.all)
            assertTrue(srv.seen.none { "x-evil" in it.headers })
        }
    }

    @Test fun unsupportedOAuthGrantFailsWithAClearMessage() {
        RecordingServer().use { srv ->
            val root = tmp.resolve("auth")
            val repo = CollectionRepository()
            repo.create(root, "auth")
            repo.saveConfig(root, CollectionConfig(name = "auth", baseUrl = srv.base, auth = lh.model.AuthSpec.OAuth2(mapOf("grant_type" to "implicit", "client_id" to "c"))))
            repo.createRequest(root, "", req("01 first", "/first"))
            val r = captureCli("run", root.toString())
            assertEquals(1, r.code, r.all)
            assertTrue("auth failed" in r.out && "implicit" in r.out.lowercase(), r.all)
            assertTrue(srv.seen.isEmpty(), "request must not be sent without credentials")
            Files.exists(root)
        }
    }

    @Test fun scriptNetworkCallsShareTheRunsCookieJar() {
        RecordingServer().use { srv ->
            val root = collection(req("01 first", "/first", Scripts(post = """
                const viaFetch = await fetch(pm.variables.get("base") + "/via-fetch");
                pm.test("fetch ok", () => pm.expect(viaFetch.status).to.equal(200));
                await pm.sendRequest(pm.variables.get("base") + "/via-send");
            """.trimIndent())))
            val r = captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}")
            assertEquals(0, r.code, r.all)
            assertTrue(srv.seen.single { it.path == "/via-fetch" }.headers["cookie"]?.contains("sid=abc") == true, srv.seen.map { it.path to it.headers["cookie"] }.toString())
            assertTrue(srv.seen.single { it.path == "/via-send" }.headers["cookie"]?.contains("sid=abc") == true)
        }
    }

    @Test fun bruRunRequestExecutesAnotherRequestOfTheCollection() {
        RecordingServer().use { srv ->
            val root = collection(
                req("01 caller", "/caller", Scripts(post = """
                    const other = await bru.runRequest("02 other");
                    test("runRequest returned the other response", function () { expect(other.status).to.equal(200); expect(other.data.path).to.equal("/other"); });
                """.trimIndent())),
                req("02 other", "/other"),
            )
            val r = captureCli("run", root.toString(), "--trust", "--var", "base=${srv.base}", "--request", "01 caller")
            assertEquals(0, r.code, r.all)
            assertTrue("runRequest returned the other response" in r.out, r.all)
            assertEquals(listOf("/caller", "/other"), srv.seen.map { it.path })
        }
    }
}
