package lh.script.api

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import lh.script.api.Fixtures.run
import lh.script.api.Fixtures.s

/** Realistic Bruno snippets run through the `bru`/`req`/`res`/`test`/`expect` shim. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BruCompatTest {
    @BeforeAll fun natives() = Fixtures.requireNatives()
    private val BRU = setOf(Compat.BRU)
    private fun bru(script: String, ctx: ScriptContext = Fixtures.post(), http: HttpBridge? = null, env: Map<String, String> = emptyMap()): ScriptOutcome =
        kotlinx.coroutines.runBlocking { Fixtures.session(BRU, http, env = env).run(script, ctx, trusted = true) }
    private fun ScriptOutcome.assertAllPass(): ScriptOutcome { assertTrue(ok, "script failed: $error"); assertTrue(failedTests.isEmpty(), "failing: " + failedTests.joinToString { "${it.name}: ${it.error}" }); return this }

    @Test fun typicalPostResponseScript() {
        val o = bru("""
            test("should return 200", function () { expect(res.getStatus()).to.equal(200); expect(res.status).to.equal(200); });
            test("body fields", function () { expect(res.getBody().name).to.equal("Widget"); expect(res.body.tags).to.have.lengthOf(2); });
            test("res query", function () { expect(res('nested.ok')).to.equal(true); expect(res('tags[1]')).to.equal('b'); expect(res('missing.path')).to.be.undefined; });
            test("headers", () => { expect(res.getHeader('x-request-id')).to.equal('abc-123'); expect(res.headers['X-Request-Id']).to.equal('abc-123'); });
            test("response time", () => expect(res.getResponseTime()).to.be.below(500));
            bru.setVar("widgetId", res.body.id);
            bru.setEnvVar("lastName", res.body.name);
            bru.setGlobalEnvVar("gg", 1);
        """).assertAllPass()
        assertEquals(5, o.tests.size); assertEquals(JsonPrimitive(42), o.variables.local["widgetId"]); assertEquals(s("Widget"), o.variables.environment["lastName"]); assertEquals(JsonPrimitive(1), o.variables.global["gg"])
    }

    @Test fun preRequestMutationViaReq() {
        val ctx = Fixtures.pre(ScopedVariables(environment = mapOf("token" to s("t0"))), RequestView(name = "Create", method = "POST", url = "https://h.test/orders", headers = listOf(HeaderEntry("Content-Type", "application/json")), body = BodyView("raw", """{"qty":1}""")))
        val o = bru("""
            req.setHeader('Authorization', 'Bearer ' + bru.getEnvVar('token'));
            req.setHeader('X-Del', '1'); req.deleteHeader('X-Del');
            const body = req.getBody(); body.qty = body.qty + 1; body.ts = 'fixed'; req.setBody(body);
            req.setUrl(req.getUrl() + '?v=2'); req.setMethod('put'); req.setTimeout(5000); req.setMaxRedirects(0);
            test('read back', () => { expect(req.getMethod()).to.equal('PUT'); expect(req.getName()).to.equal('Create'); expect(req.getHeader('authorization')).to.equal('Bearer t0'); });
        """, ctx).assertAllPass()
        val r = o.request!!
        assertEquals("https://h.test/orders?v=2", r.url); assertEquals("PUT", r.method); assertEquals("""{"qty":2,"ts":"fixed"}""", r.body.raw); assertEquals(5000L, r.timeoutMs); assertEquals(0, r.maxRedirects)
        assertEquals(listOf("Content-Type", "Authorization"), r.headers.map { it.key })
    }

    @Test fun variableApiAndInterpolation() {
        val ctx = Fixtures.post(vars = ScopedVariables(environment = mapOf("host" to s("h.test")), collection = mapOf("coll" to s("C"))))
        bru("""
            bru.setVar('a', 1);
            test('vars', () => { expect(bru.getVar('a')).to.equal(1); expect(bru.hasVar('a')).to.be.true; expect(bru.getCollectionVar('coll')).to.equal('C'); expect(bru.getEnvVar('host')).to.equal('h.test'); expect(bru.interpolate('https://{{host}}/{{coll}}')).to.equal('https://h.test/C'); });
            bru.deleteVar('a'); test('deleted', () => expect(bru.getVar('a')).to.be.undefined);
            let threw = false; try { bru.setVar('bad name!', 1); } catch (e) { threw = true; } test('rejects bad names', () => expect(threw).to.be.true);
        """, ctx).assertAllPass()
    }

    @Test fun flowControlAndRunner() {
        val o = bru("bru.setNextRequest('Other'); bru.runner.skipRequest();", Fixtures.pre()).assertAllPass()
        assertEquals("Other", o.nextRequest!!.name); assertTrue(o.skipRequest)
        assertEquals(null, bru("bru.runner.stopExecution()").nextRequest!!.name)
    }

    @Test fun sendRequestAndSleep() {
        val http = Fixtures.FakeHttp()
        bru("""
            const r = await bru.sendRequest({url: 'https://x.test/a', method: 'GET'});
            await bru.sleep(10);
            test('sendRequest', () => { expect(r.status).to.equal(200); expect(r.data.ok).to.equal(true); expect(r.headers['content-type']).to.equal('application/json'); });
        """, http = http).assertAllPass()
        assertEquals(1, http.seen.size)
    }

    @Test fun processEnvIsOnlyWhatTheHostAllows() {
        bru("test('env', () => { expect(bru.getProcessEnv('API_USER')).to.equal('svc'); expect(bru.getProcessEnv('SECRET')).to.be.undefined; });", env = mapOf("API_USER" to "svc")).assertAllPass()
    }

    @Test fun lodashIsAvailableAsGlobalAndAssertWorks() {
        bru("test('lodash', () => { expect(_.map([1,2], x => x + 1)).to.eql([2,3]); assert.equal(_.get({a: {b: 1}}, 'a.b'), 1); });").assertAllPass()
    }

    @Test fun failingBruTestIsReported() {
        val o = bru("test('x', () => expect(res.status).to.equal(500))")
        assertEquals(false, o.tests.single().passed); assertTrue(o.tests.single().error!!.contains("expected 200 to equal 500"))
    }

    @Test fun bothShimsCanCoexist() {
        val o = kotlinx.coroutines.runBlocking { Fixtures.session(setOf(Compat.PM, Compat.BRU)).run("pm.test('pm', () => pm.response.to.have.status(200)); test('bru', () => expect(res.status).to.equal(200));", Fixtures.post(), trusted = true) }
        assertEquals(listOf("pm", "bru"), o.tests.map { it.name }); assertTrue(o.allPassed)
    }
}
