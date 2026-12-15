package lh.script.api

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import lh.script.api.Fixtures.run
import lh.script.api.Fixtures.s

/** Realistic Postman snippets (the kind found in public collections) run through the `pm.*` shim. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PmCompatTest {
    @BeforeAll fun natives() = Fixtures.requireNatives()
    private val PM = setOf(Compat.PM)
    private fun pm(script: String, ctx: ScriptContext = Fixtures.post(), http: HttpBridge? = null): ScriptOutcome = run(script, ctx, PM, http)
    private fun ScriptOutcome.assertAllPass(): ScriptOutcome { assertTrue(ok, "script failed: $error"); assertTrue(failedTests.isEmpty(), "failing: " + failedTests.joinToString { "${it.name}: ${it.error}" }); return this }

    @Test fun typicalPostResponseTests() {
        val o = pm("""
            pm.test("Status code is 200", function () { pm.response.to.have.status(200); });
            pm.test("Status text is OK", () => pm.response.to.have.status("OK"));
            pm.test("Response time is less than 200ms", function () { pm.expect(pm.response.responseTime).to.be.below(200); });
            pm.test("Content-Type is present", function () { pm.response.to.have.header("Content-Type"); });
            pm.test("Content-Type is JSON", () => pm.expect(pm.response.headers.get('Content-Type')).to.include('application/json'));
            pm.test("Body matches string", function () { pm.expect(pm.response.text()).to.include("Widget"); });
            pm.test("Your test name", function () { var jsonData = pm.response.json(); pm.expect(jsonData.name).to.eql("Widget"); pm.expect(jsonData.tags).to.be.an('array').that.includes('a'); });
            pm.test("Is successful", () => { pm.response.to.be.ok; pm.response.to.be.success; pm.response.to.not.be.error; pm.response.to.be.json; pm.response.to.have.jsonBody('id', 42); pm.response.to.have.body; });
        """).assertAllPass()
        assertEquals(8, o.tests.size)
    }

    @Test fun responseAssertionFailuresReadLikePostman() {
        val o = pm("""
            pm.test("wrong code", () => pm.response.to.have.status(404));
            pm.test("wrong header", () => pm.response.to.have.header('X-Missing'));
            pm.test("not an error", () => pm.response.to.be.error);
            pm.test("wrong json", () => pm.response.to.have.jsonBody('id', 1));
        """)
        assertEquals("AssertionError: expected response to have status code 404 but got 200", o.tests[0].error)
        assertEquals("AssertionError: expected response to have header with key 'X-Missing'", o.tests[1].error)
        assertEquals("AssertionError: expected response to be an error (4XX or 5XX) but got 200", o.tests[2].error)
        assertContains(o.tests[3].error!!, "expected JSON at 'id' to equal 1 but got 42")
    }

    @Test fun variablesAcrossAllScopes() {
        val ctx = Fixtures.post(vars = ScopedVariables(environment = mapOf("host" to s("h.test")), global = mapOf("g" to s("1")), collection = mapOf("c" to s("2"))))
        val o = pm("""
            var data = pm.response.json();
            pm.environment.set("widgetId", data.id); pm.environment.set("token", "abc"); pm.environment.unset("host");
            pm.collectionVariables.set("last", data.name); pm.globals.set("count", 5); pm.variables.set("tmp", true);
            pm.test("reads back", () => { pm.expect(pm.environment.get("widgetId")).to.equal(42); pm.expect(pm.globals.get("g")).to.eql("1"); pm.expect(pm.variables.get("c")).to.eql("2"); pm.expect(pm.environment.has("host")).to.be.false; });
            pm.test("replaceIn", () => pm.expect(pm.variables.replaceIn("{{token}}-{{c}}")).to.equal("abc-2"));
            pm.test("toObject", () => pm.expect(pm.environment.toObject()).to.eql({widgetId: 42, token: "abc"}));
        """, ctx).assertAllPass()
        assertEquals(JsonPrimitive(42), o.variables.environment["widgetId"]); assertEquals(s("Widget"), o.variables.collection["last"]); assertEquals(JsonPrimitive(5), o.variables.global["count"])
        assertFalse("host" in o.variables.environment)
    }

    @Test fun preRequestMutationAndUrlObject() {
        val ctx = Fixtures.pre(ScopedVariables(environment = mapOf("apiKey" to s("k1"))), RequestView(name = "R", method = "POST", url = "https://api.example.com:8080/v1/items?x=1&y=2", headers = listOf(HeaderEntry("Accept", "*/*"))))
        val o = pm("""
            pm.request.headers.add({key: 'X-Api-Key', value: pm.environment.get('apiKey')});
            pm.request.headers.upsert({key: 'Accept', value: 'application/json'});
            pm.request.headers.remove('X-Gone');
            pm.test("url helpers", () => {
              pm.expect(pm.request.url.getHost()).to.equal('api.example.com'); pm.expect(pm.request.url.getPath()).to.equal('/v1/items');
              pm.expect(pm.request.url.getQueryString()).to.equal('x=1&y=2'); pm.expect(pm.request.url.query.get('y')).to.equal('2'); pm.expect(pm.request.url.protocol).to.equal('https'); pm.expect(pm.request.method).to.equal('POST');
              pm.expect(pm.request.url.toString()).to.include('api.example.com');
            });
            pm.test("header list", () => { pm.expect(pm.request.headers.get('x-api-key')).to.equal('k1'); pm.expect(pm.request.headers.has('Accept')).to.be.true; });
            pm.request.url = pm.request.url.toString().replace('/v1/', '/v2/');
        """, ctx).assertAllPass()
        assertEquals("https://api.example.com:8080/v2/items?x=1&y=2", o.request!!.url)
        assertEquals(listOf("Accept" to "application/json", "X-Api-Key" to "k1"), o.request!!.headers.map { it.key to it.value })
    }

    @Test fun legacyPostmanGlobalsStillWork() {
        val o = pm("""
            postman.setEnvironmentVariable("legacy", "yes"); postman.setGlobalVariable("lg", "1");
            var jsonData = JSON.parse(responseBody);
            tests["Status code is 200"] = responseCode.code === 200;
            tests["Has name"] = jsonData.name === "Widget";
            tests["Fails"] = responseCode.code === 500;
            postman.setNextRequest("Next");
        """)
        assertEquals(listOf("Status code is 200", "Has name", "Fails"), o.tests.map { it.name }); assertEquals(listOf(true, true, false), o.tests.map { it.passed })
        assertEquals(s("yes"), o.variables.environment["legacy"]); assertEquals("Next", o.nextRequest!!.name)
    }

    @Test fun sendRequestCallbackAndPromiseStyles() {
        val http = Fixtures.FakeHttp()
        val o = pm("""
            const echo = {url: 'https://x.test/echo', method: 'POST', header: {'Content-Type': 'application/json'}, body: {mode: 'raw', raw: JSON.stringify({a: 1})}};
            await new Promise(resolve => pm.sendRequest(echo, (err, res) => { pm.test('callback ok', () => { pm.expect(err).to.be.null; pm.expect(res).to.have.property('code', 200); pm.expect(res.json().ok).to.be.true; }); resolve(); }));
            const res2 = await pm.sendRequest('https://x.test/two');
            pm.test('promise ok', () => pm.expect(res2.code).to.equal(200));
            pm.test('res.to', () => res2.to.have.status(200));
            await new Promise(resolve => pm.sendRequest('https://x.test/fail', (err, res) => { pm.environment.set('seen', 'cb'); resolve(); }));
        """, http = http).assertAllPass()
        assertEquals(2 + 1, http.seen.size); assertEquals("""{"a":1}""", String(http.seen[0].body!!)); assertTrue(http.seen[0].headers.any { it.first == "Content-Type" })
        assertEquals(s("cb"), o.variables.environment["seen"])
    }

    @Test fun sendRequestErrorsReachTheCallback() {
        val http = Fixtures.FakeHttp { throw java.io.IOException("connection refused") }
        val o = pm("""await new Promise(resolve => pm.sendRequest('https://x.test/', (err, res) => { pm.test('got error', () => { pm.expect(err).to.exist; pm.expect(err.message).to.include('connection refused'); pm.expect(res).to.be.undefined; }); resolve(); }));""", http = http).assertAllPass()
        assertEquals(1, o.tests.size)
    }

    @Test fun chainedRequestFlowPatternsFromRealCollections() {
        val o = pm("""
            // login -> token -> next request
            const body = pm.response.json();
            if (body.id) { pm.collectionVariables.set('widget_id', body.id); pm.execution.setNextRequest('Update widget'); } else { pm.execution.setNextRequest(null); }
            const expires = new Date(Date.now() + 3600 * 1000).toISOString(); pm.environment.set('expires', expires);
            _.each(body.tags, (t, i) => pm.environment.set('tag' + i, t));
            pm.test('lodash and moment globals', () => { pm.expect(_.get(body, 'nested.ok')).to.be.true; pm.expect(moment.utc('2024-01-02').format('YYYY')).to.equal('2024'); pm.expect(_.sum([1,2])).to.equal(3); });
            pm.test('CryptoJS global', () => pm.expect(CryptoJS.SHA256('abc').toString()).to.have.lengthOf(64));
            pm.test('tv4 global', () => pm.expect(tv4.validate(body, {type: 'object', required: ['id']})).to.be.true);
            pm.test('schema chai ext', () => pm.response.to.have.jsonSchema({type: 'object', properties: {id: {type: 'integer'}}, required: ['id']}));
            pm.test('btoa/atob + Buffer', () => { pm.expect(atob(btoa('user:pass'))).to.equal('user:pass'); pm.expect(Buffer.from('a').toString('base64')).to.equal('YQ=='); });
        """).assertAllPass()
        assertEquals("Update widget", o.nextRequest!!.name); assertEquals(s("a"), o.variables.environment["tag0"]); assertEquals(s("b"), o.variables.environment["tag1"]); assertEquals(JsonPrimitive(42), o.variables.collection["widget_id"])
    }

    @Test fun jsonSchemaFailureMessageListsReasons() {
        val o = pm("pm.test('schema', () => pm.response.to.have.jsonSchema({type: 'object', properties: {id: {type: 'string'}}}));")
        assertContains(o.tests.single().error!!, "expected response JSON to match schema"); assertContains(o.tests.single().error!!, "must be string")
    }

    @Test fun skipRequestAndInfoAndCookies() {
        val ctx = Fixtures.pre().copy(cookies = mapOf("sid" to "s1"), info = ScriptInfo(requestName = "Create", iteration = 1, iterationCount = 3))
        val o = pm("""
            pm.test('info', () => { pm.expect(pm.info.requestName).to.equal('Create'); pm.expect(pm.info.iteration).to.equal(1); pm.expect(pm.info.eventName).to.equal('prerequest'); });
            pm.test('cookie', () => pm.expect(pm.cookies.get('sid')).to.equal('s1'));
            if (pm.info.iteration === 1) pm.execution.skipRequest();
        """, ctx).assertAllPass()
        assertTrue(o.skipRequest)
    }

    @Test fun iterationDataIsReadable() {
        val ctx = Fixtures.post(vars = ScopedVariables(iterationData = mapOf("username" to s("alice"), "age" to JsonPrimitive(30))))
        pm("pm.test('data', () => { pm.expect(pm.iterationData.get('username')).to.equal('alice'); pm.expect(pm.variables.get('age')).to.equal(30); pm.expect(data.username).to.equal('alice'); });", ctx).assertAllPass()
    }

    @Test fun shimIsOnlyLoadedWhenEnabled() {
        val o = run("lh.variables.set('t', typeof pm + ',' + typeof bru + ',' + typeof postman)", compat = emptySet())
        assertEquals(JsonPrimitive("undefined,undefined,undefined"), o.variables.local["t"])
    }

    @Test fun pmIsAbsentResponseInPreRequest() {
        val o = pm("pm.test('no response', () => pm.expect(pm.response).to.be.undefined);", Fixtures.pre()).assertAllPass()
        assertEquals(1, o.tests.size)
    }

    @Test fun tvSchemaAndRequireStyleModulesFromPm() {
        pm("""
            const cheerioMissing = (() => { try { require('cheerio'); return false; } catch (e) { return true; } })();
            const _ = require('lodash'); const uuid = require('uuid'); const moment = require('moment'); const CryptoJS = require('crypto-js'); const xml2js = require('xml2js');
            pm.test('requires', () => { pm.expect(cheerioMissing).to.be.true; pm.expect(_.isArray([])).to.be.true; pm.expect(uuid.v4()).to.have.lengthOf(36); pm.expect(moment().isValid()).to.be.true; pm.expect(CryptoJS.MD5('').toString()).to.equal('d41d8cd98f00b204e9800998ecf8427e'); });
        """).assertAllPass()
    }
}
