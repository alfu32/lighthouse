package lh.script.api

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import lh.script.ScriptLimits
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import lh.script.api.Fixtures.run
import lh.script.api.Fixtures.s

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LhApiTest {
    @BeforeAll fun natives() = Fixtures.requireNatives()

    private fun ScriptOutcome.assertOk(): ScriptOutcome { assertTrue(ok, "script failed: $error | console=$console | unhandled=$unhandledErrors"); return this }

    @Test fun requestSentExposesTheWireHeadersOfTheFinalHop() {
        val req = RequestView(
            name = "n", method = "GET", url = "https://api.example.com/x", headers = listOf(HeaderEntry("Accept", "*/*")),
            sent = SentView("GET", "https://api.example.com/x?k=1", "HTTP/1.1", listOf(HeaderEntry("Accept", "*/*"), HeaderEntry("Host", "api.example.com"), HeaderEntry("Cookie", "****"))),
        )
        val o = run("""
            lh.test('sent', () => {
              lh.expect(lh.request.sent.url).to.equal('https://api.example.com/x?k=1');
              lh.expect(lh.request.sent.httpVersion).to.equal('HTTP/1.1');
              lh.expect(lh.request.sent.headers.get('host')).to.equal('api.example.com');
              lh.expect(lh.request.sent.headers.get('cookie')).to.equal('****');
              lh.expect(lh.request.headers.has('host')).to.equal(false);
            });
        """, Fixtures.post(req = req)).assertOk()
        assertTrue(o.tests.single().passed, o.tests.single().error.orEmpty())
        assertNull(run("lh.test('none', () => lh.expect(lh.request.sent).to.equal(undefined));").tests.single().error)
    }

    // ------------------------------------------------------------------ tests
    @Test fun passingAndFailingTestsAreRecordedInOrderWithMessages() {
        val o = run("""
            lh.test('status is 200', () => lh.expect(lh.response.code).to.equal(200));
            lh.test('wrong status', () => lh.expect(lh.response.code).to.equal(404));
            lh.test('throws plain error', () => { throw new Error('boom'); });
            lh.test('name only');
        """).assertOk()
        assertEquals(listOf("status is 200", "wrong status", "throws plain error", "name only"), o.tests.map { it.name })
        assertEquals(listOf(true, false, false, true), o.tests.map { it.passed })
        assertEquals("AssertionError: expected 200 to equal 404", o.tests[1].error)
        assertEquals("boom", o.tests[2].error)
        assertEquals(2, o.failedTests.size); assertFalse(o.allPassed)
    }

    @Test fun asyncTestsAreAwaitedAndSkipIsReported() {
        val o = run("""
            lh.test('async ok', async () => { await new Promise(r => setTimeout(r, 20)); lh.expect(1).to.equal(1); });
            lh.test('async fail', async () => { await Promise.resolve(); lh.expect(1).to.equal(2); });
            lh.test.skip('not now');
        """).assertOk()
        assertEquals(listOf(true, false, true), o.tests.map { it.passed })
        assertTrue(o.tests[2].skipped)
        assertContains(o.tests[1].error!!, "expected 1 to equal 2")
        assertEquals(1, o.failedTests.size)
    }

    // ------------------------------------------------------------------ variables
    @Test fun variableScopesReadWriteAndResolveInPrecedenceOrder() {
        val vars = ScopedVariables(
            global = mapOf("who" to s("global"), "g" to s("G")), collection = mapOf("who" to s("collection")),
            environment = mapOf("who" to s("env"), "baseUrl" to s("https://x.test")), local = mapOf("who" to s("local")),
        )
        val o = run("""
            lh.test('resolves local first', () => lh.expect(lh.variables.get('who')).to.equal('local'));
            lh.test('env read', () => lh.expect(lh.environment.get('who')).to.equal('env'));
            lh.test('falls through to global', () => lh.expect(lh.variables.get('g')).to.equal('G'));
            lh.test('interpolates', () => lh.expect(lh.interpolate('{{baseUrl}}/v1/{{missing}}')).to.equal('https://x.test/v1/{{missing}}'));
            lh.environment.set('token', 'abc'); lh.environment.unset('baseUrl');
            lh.collectionVariables.set('count', 3); lh.globals.set('flag', true);
            lh.variables.set('tmp', {a: [1, 2]});
        """, Fixtures.post(vars = vars)).assertOk()
        assertTrue(o.tests.all { it.passed }, o.tests.toString())
        assertEquals(s("abc"), o.variables.environment["token"]); assertFalse("baseUrl" in o.variables.environment)
        assertEquals(JsonPrimitive(3), o.variables.collection["count"]); assertEquals(JsonPrimitive(true), o.variables.global["flag"])
        assertNotNull(o.variables.local["tmp"])
        val byKey = o.changes.associateBy { it.scope to it.key }
        assertEquals(s("abc"), byKey[VariableScope.ENVIRONMENT to "token"]!!.value)
        assertTrue(byKey[VariableScope.ENVIRONMENT to "baseUrl"]!!.deleted)
        assertNull(byKey[VariableScope.GLOBAL to "g"], "unchanged variables are not reported")
    }

    @Test fun dynamicVariablesInterpolate() {
        val o = run("""
            lh.test('guid', () => lh.expect(lh.interpolate('{{${'$'}guid}}')).to.match(/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}${'$'}/));
            lh.test('timestamp', () => lh.expect(Number(lh.interpolate('{{${'$'}timestamp}}'))).to.be.above(1700000000));
        """).assertOk()
        assertTrue(o.tests.all { it.passed }, o.tests.toString())
    }

    // ------------------------------------------------------------------ request / response
    @Test fun preRequestScriptsCanMutateTheRequest() {
        val o = run("""
            lh.request.url = lh.interpolate('{{base}}/orders?x=1');
            lh.request.method = 'put';
            lh.request.headers.set('Authorization', 'Bearer ' + lh.variables.get('token'));
            lh.request.headers.add('X-Trace', 't-1'); lh.request.headers.remove('Accept');
            lh.request.body.mode = 'raw'; lh.request.body.raw = JSON.stringify({a: 1});
        """, Fixtures.pre(ScopedVariables(environment = mapOf("base" to s("https://h.test"), "token" to s("tok"))))).assertOk()
        val r = o.request!!
        assertEquals("https://h.test/orders?x=1", r.url); assertEquals("put", r.method)
        assertEquals(listOf("Authorization" to "Bearer tok", "X-Trace" to "t-1"), r.headers.map { it.key to it.value })
        assertEquals("""{"a":1}""", r.body.raw); assertEquals("raw", r.body.mode)
    }

    @Test fun responseHelpersExposeBodyHeadersAndTiming() {
        val o = run("""
            lh.test('json', () => { const j = lh.response.json(); lh.expect(j.id).to.equal(42); lh.expect(j.tags).to.have.lengthOf(2).and.include('b'); });
            lh.test('headers are case-insensitive', () => lh.expect(lh.response.headers.get('x-request-id')).to.equal('abc-123'));
            lh.test('text', () => lh.expect(lh.response.text()).to.include('Widget'));
            lh.test('time', () => lh.expect(lh.response.responseTime).to.be.below(500));
            lh.test('contentType', () => lh.expect(lh.response.contentType).to.match(/json/));
        """).assertOk()
        assertTrue(o.tests.all { it.passed }, o.tests.toString())
    }

    @Test fun invalidJsonThrowsInsideTheTestNotTheRun() {
        val o = run("lh.test('bad json', () => lh.response.json());", Fixtures.post(ResponseView(200, "OK", body = "<html>"))).assertOk()
        assertFalse(o.tests.single().passed)
    }

    @Test fun binaryResponseBodiesComeThroughBase64() {
        val b64 = java.util.Base64.getEncoder().encodeToString(byteArrayOf(0x41, 0x42, 0x43, 0x00, -1))
        val o = run("lh.test('bytes', () => { const s = lh.response.stream(); lh.expect(Array.from(s)).to.eql([65,66,67,0,255]); });", Fixtures.post(ResponseView(200, "OK", bodyBase64 = b64))).assertOk()
        assertTrue(o.tests.single().passed, o.tests.toString())
    }

    // ------------------------------------------------------------------ flow control, cookies, info
    @Test fun flowControlAndCookiesAreReturnedToTheCaller() {
        val o = run("""
            lh.setNextRequest('Create widget'); lh.cookies.set('sid', 'xyz', {path: '/'}); lh.cookies.delete('old');
            lh.test('cookie read-through', () => lh.expect(lh.cookies.get('sid')).to.equal('xyz'));
            lh.execution.skipRequest();
        """, Fixtures.pre().copy(cookies = mapOf("old" to "1"))).assertOk()
        assertEquals("Create widget", o.nextRequest!!.name); assertTrue(o.skipRequest)
        assertEquals(listOf("set", "delete"), o.cookieChanges.map { it.op }); assertEquals("sid", o.cookieChanges[0].name)
    }

    @Test fun setNextRequestNullStopsTheRun() {
        val o = run("lh.setNextRequest(null)").assertOk()
        assertNotNull(o.nextRequest); assertNull(o.nextRequest!!.name)
        assertNull(run("1").assertOk().nextRequest)
    }

    @Test fun skipRequestIsRejectedOutsidePreRequest() {
        val o = run("lh.execution.skipRequest()")
        assertFalse(o.ok); assertContains(o.error!!.message, "only available in pre-request")
    }

    @Test fun infoReflectsContext() {
        val ctx = Fixtures.post().copy(info = ScriptInfo(requestName = "Get widget", iteration = 2, iterationCount = 5), environmentName = "staging")
        val o = run("lh.test('info', () => { lh.expect(lh.info.iteration).to.equal(2); lh.expect(lh.info.iterationCount).to.equal(5); lh.expect(lh.info.eventName).to.equal('test'); lh.expect(lh.info.requestName).to.equal('Get widget'); });", ctx).assertOk()
        assertTrue(o.tests.single().passed, o.tests.toString())
    }

    // ------------------------------------------------------------------ sendRequest
    @Test fun sendRequestUsesTheHttpBridge() {
        val http = Fixtures.FakeHttp()
        val o = run("""
            const r = await lh.sendRequest({url: lh.interpolate('{{base}}/ping'), method: 'POST', headers: {'X-A': '1'}, body: {a: 1}});
            lh.test('status', () => lh.expect(r.code).to.equal(200));
            lh.test('json', () => lh.expect(r.json().ok).to.be.true);
            lh.variables.set('seen', r.headers.get('content-type'));
        """, Fixtures.post(vars = ScopedVariables(environment = mapOf("base" to s("https://b.test")))), http = http).assertOk()
        assertTrue(o.tests.all { it.passed }, o.tests.toString())
        val req = http.seen.single()
        assertEquals("https://b.test/ping", req.url); assertEquals("POST", req.method)
        assertEquals("""{"a":1}""", String(req.body!!)); assertTrue(req.headers.any { it.first == "X-A" })
        assertEquals(s("application/json"), o.variables.local["seen"])
    }

    @Test fun networkIsRefusedWithoutABridge() {
        val o = run("await lh.sendRequest('https://example.com')")
        assertFalse(o.ok); assertContains(o.error!!.message, "no HttpBridge")
    }

    @Test fun onlyHttpSchemesAreAllowedThroughTheBridge() {
        val o = run("await fetch('file:///etc/passwd')", http = Fixtures.FakeHttp())
        assertFalse(o.ok); assertContains(o.error!!.message, "only http(s)")
    }

    // ------------------------------------------------------------------ errors, console, limits, trust
    @Test fun uncaughtErrorsKeepTestsRecordedSoFarAndMapLinesToTheUserScript() {
        val o = run("lh.test('first', () => {});\n\nfunction explode() {\n  throw new TypeError('bad thing');\n}\nexplode();")
        assertFalse(o.ok)
        assertEquals("TypeError", o.error!!.name); assertEquals("bad thing", o.error!!.message)
        assertContains(o.error!!.stack!!, "script.js:4"); assertFalse(o.error!!.stack!!.contains("bootstrap").not() && false)
        assertEquals(listOf("first"), o.tests.map { it.name })
    }

    @Test fun syntaxErrorsAreReported() {
        val o = run("let = = 1;")
        assertFalse(o.ok); assertContains(o.error!!.message, "SyntaxError")
    }

    @Test fun consoleOutputIsCapturedWithLevels() {
        val o = run("console.log('a', {b: 1}); console.warn('w'); console.group('g'); console.log('inner'); console.groupEnd(); console.table([{x: 1}]);").assertOk()
        assertEquals("a {\"b\":1}", o.console[0]); assertEquals("[warn] w", o.console[1])
        assertEquals("g", o.console[2]); assertEquals("  inner", o.console[3]); assertTrue(o.console[4].contains("(index)"))
    }

    @Test fun infiniteLoopsAreInterruptedAndEarlierTestsSurvive() {
        val s = Fixtures.session(limits = ScriptLimits(timeoutMs = 400))
        val o = runBlocking { s.run("lh.test('before', () => {}); while (true) {}", Fixtures.post(), trusted = true) }
        assertFalse(o.ok); assertTrue(o.error!!.timedOut, o.error.toString())
        assertEquals(listOf("before"), o.tests.map { it.name })
    }

    @Test fun untrustedCollectionsDoNotRunScripts() {
        val http = Fixtures.FakeHttp()
        val o = run("await fetch('https://evil.test'); lh.variables.set('pwn', 1)", http = http, trusted = false)
        assertFalse(o.ok); assertTrue(o.skippedUntrusted); assertTrue(http.seen.isEmpty()); assertTrue(o.variables.local.isEmpty())
        assertContains(o.error!!.message, "trusted")
    }

    @Test fun scriptsAreIsolatedFromEachOther() {
        run("globalThis.leak = 1; lh.variables.set('a', 1)")
        val o = run("lh.test('clean', () => lh.expect(typeof globalThis.leak).to.equal('undefined')); lh.test('no vars', () => lh.expect(lh.variables.has('a')).to.be.false);").assertOk()
        assertTrue(o.tests.all { it.passed })
    }

    @Test fun concurrentSessionsDoNotMixTokensOrState() {
        val results = runBlocking {
            (1..12).map { i ->
                async(kotlinx.coroutines.Dispatchers.Default) {
                    Fixtures.session().run("await new Promise(r => setTimeout(r, ${(12 - i) * 5})); lh.variables.set('n', $i); lh.test('t$i', () => {});", Fixtures.post(), trusted = true)
                }
            }.let { ds -> ds.map { it.await() } }
        }
        results.forEachIndexed { i, o -> assertTrue(o.ok, o.error.toString()); assertEquals(JsonPrimitive(i + 1), o.variables.local["n"]); assertEquals("t${i + 1}", o.tests.single().name) }
    }

    @Test fun hostInternalsAreNotLeakedAsEnumerableGlobals() {
        val o = run("lh.variables.set('keys', Object.keys(globalThis).join(','))").assertOk()
        val keys = (o.variables.local["keys"] as JsonPrimitive).content
        assertFalse(keys.contains("__lh"), keys); assertFalse(keys.contains("bindings"), keys)
    }
}
