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

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PolyfillTest {
    @BeforeAll fun natives() = Fixtures.requireNatives()

    /** Evaluates a JS expression and returns it as a string via a local variable. */
    private fun eval(expr: String, http: HttpBridge? = null): String {
        val o = run("const __v = await (async () => ($expr))(); lh.variables.set('out', typeof __v === 'string' ? __v : JSON.stringify(__v));", http = http)
        assertTrue(o.ok, "script failed for `$expr`: ${o.error}")
        return (o.variables.local["out"] as JsonPrimitive).content
    }

    // ------------------------------------------------------------------ timers
    @Test fun timersFireInOrderOfDelayAndPassArguments() {
        assertEquals("[\"b:2\",\"a:1\"]", eval("""new Promise(res => { const o = []; setTimeout((x) => o.push('a:' + x), 30, 1); setTimeout((x) => o.push('b:' + x), 5, 2); setTimeout(() => res(o), 60); })"""))
    }
    @Test fun clearTimeoutPreventsTheCallback() {
        assertEquals("[]", eval("""new Promise(res => { const o = []; const id = setTimeout(() => o.push('x'), 20); clearTimeout(id); setTimeout(() => res(o), 60); })"""))
    }
    @Test fun setIntervalRepeatsUntilCleared() {
        assertEquals("3", eval("""new Promise(res => { let n = 0; const id = setInterval(() => { if (++n === 3) { clearInterval(id); res(n); } }, 5); })"""))
    }
    @Test fun pendingTimeoutsAreAwaitedAfterTheScriptEnds() {
        val o = run("setTimeout(() => lh.variables.set('late', 'yes'), 40);")
        assertTrue(o.ok); assertEquals(JsonPrimitive("yes"), o.variables.local["late"])
    }
    @Test fun runawayIntervalsAreStoppedWhenTheScriptEnds() {
        val t0 = System.nanoTime(); val o = run("setInterval(() => {}, 1);"); assertTrue(o.ok)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 3000, "interval kept the run alive")
    }
    @Test fun timerCountIsBounded() {
        val o = run("for (let i = 0; i < 1000; i++) setTimeout(() => {}, 0);")
        assertFalse(o.ok); assertContains(o.error!!.message, "Too many timers")
    }
    @Test fun errorsThrownInsideTimerCallbacksAreReportedNotLost() {
        val o = run("setTimeout(() => { throw new Error('late failure'); }, 5);")
        assertTrue(o.ok); assertTrue(o.unhandledErrors.single().contains("late failure"))
    }

    // ------------------------------------------------------------------ encoding
    @Test fun atobBtoaRoundTripAndErrors() {
        assertEquals("aGVsbG8=", eval("btoa('hello')")); assertEquals("hello", eval("atob('aGVsbG8=')")); assertEquals("hello", eval("atob(' aGVs\\nbG8= ')"))
        assertEquals("true", eval("(() => { try { btoa('\\u20ac'); return false; } catch (e) { return e.name === 'InvalidCharacterError'; } })()"))
    }
    @Test fun textEncoderDecoderHandleUnicodeAndSurrogates() {
        assertEquals("[104,195,169,226,130,172,240,159,142,137]", eval("Array.from(new TextEncoder().encode('hé€🎉'))"))
        assertEquals("hé€🎉", eval("new TextDecoder().decode(new Uint8Array([104,195,169,226,130,172,240,159,142,137]))"))
        assertEquals("a�b", eval("new TextDecoder().decode(new Uint8Array([97,0xff,98]))"))
        assertEquals("�", eval("new TextEncoder().encode('\\uD800').length === 3 ? new TextDecoder().decode(new TextEncoder().encode('\\uD800')) : 'bad'"))
    }
    @Test fun bufferSubset() {
        assertEquals("68656c6c6f", eval("Buffer.from('hello').toString('hex')")); assertEquals("hello", eval("Buffer.from('68656c6c6f', 'hex').toString()"))
        assertEquals("aGVsbG8", eval("Buffer.from('hello').toString('base64url')")); assertEquals("hello", eval("Buffer.from('aGVsbG8=', 'base64').toString('utf8')"))
        assertEquals("[1,2,3,4]", eval("Array.from(Buffer.concat([Buffer.from([1,2]), Buffer.from([3,4])]))")); assertEquals("true", eval("Buffer.from('a').equals(Buffer.from('a')) && Buffer.isBuffer(Buffer.alloc(2))"))
        assertEquals("{\"type\":\"Buffer\",\"data\":[104,105]}", eval("Buffer.from('hi').toJSON()")); assertEquals("258", eval("Buffer.from([1,2]).readUInt16BE(0)")); assertEquals("513", eval("Buffer.from([1,2]).readUInt16LE(0)"))
        assertEquals("ab", eval("Buffer.from('xabx').slice(1,3).toString()")); assertEquals("2", eval("Buffer.from('xabx').indexOf('b')")); assertEquals("5", eval("Buffer.byteLength('héllo')".replace("é", "e")))
    }

    // ------------------------------------------------------------------ URL
    @Test fun urlParsesComponentsAndNormalizes() {
        assertEquals("""{"protocol":"https:","host":"api.example.com:8443","hostname":"api.example.com","port":"8443","pathname":"/a/c","search":"?x=1&y=2","hash":"#f","origin":"https://api.example.com:8443","user":"u","pass":"p"}""",
            eval("""(() => { const u = new URL('HTTPS://u:p@API.example.com:8443/a/b/../c?x=1&y=2#f'); return {protocol: u.protocol, host: u.host, hostname: u.hostname, port: u.port, pathname: u.pathname, search: u.search, hash: u.hash, origin: u.origin, user: u.username, pass: u.password}; })()"""))
        assertEquals("https://example.com/", eval("new URL('https://example.com:443').href")); assertEquals("https://example.com/x/y?z=1", eval("new URL('../y?z=1', 'https://example.com/x/w/').href"))
        assertEquals("https://example.com/abs", eval("new URL('/abs', 'https://example.com/x/y').href")); assertEquals("true", eval("(() => { try { new URL('nope'); return false; } catch (e) { return e instanceof TypeError; } })()"))
        assertEquals("false", eval("URL.canParse('not a url')"))
    }
    @Test fun searchParamsAreLiveAndEncode() {
        assertEquals("https://e.com/p?a=1&b=x+y&c=%26", eval("(() => { const u = new URL('https://e.com/p?a=1'); u.searchParams.append('b', 'x y'); u.searchParams.set('c', '&'); return u.href; })()"))
        assertEquals("""["1","3"]""", eval("new URLSearchParams('a=1&b=2&a=3').getAll('a')")); assertEquals("a=1&b=2", eval("new URLSearchParams({a: 1, b: 2}).toString()"))
        assertEquals("hello world", eval("new URLSearchParams('q=hello%20world').get('q')")); assertEquals("hello world", eval("new URLSearchParams('q=hello+world').get('q')"))
    }

    // ------------------------------------------------------------------ crypto & misc
    @Test fun cryptoRandomAndSubtle() {
        assertEquals("true", eval("/^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/.test(crypto.randomUUID())"))
        assertEquals("true", eval("(() => { const a = new Uint8Array(32); crypto.getRandomValues(a); return a.some(x => x !== 0); })()"))
        assertEquals("true", eval("new Set(Array.from({length: 50}, () => crypto.randomUUID())).size === 50"))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", eval("crypto.subtle.digest('SHA-256', new TextEncoder().encode('abc')).then(b => Buffer.from(b).toString('hex'))"))
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", eval("crypto.subtle.digest({name: 'SHA-1'}, new TextEncoder().encode('abc')).then(b => Buffer.from(b).toString('hex'))"))
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8", eval("""crypto.subtle.importKey('raw', new TextEncoder().encode('key'), {name: 'HMAC', hash: 'SHA-256'}, false, ['sign']).then(k => crypto.subtle.sign('HMAC', k, new TextEncoder().encode('The quick brown fox jumps over the lazy dog'))).then(b => Buffer.from(b).toString('hex'))"""))
    }
    @Test fun structuredCloneAndPerformance() {
        assertEquals("""{"a":[1,{"b":2}],"same":false}""", eval("(() => { const o = {a: [1, {b: 2}]}; const c = structuredClone(o); return {a: c.a, same: c === o}; })()"))
        assertEquals("true", eval("performance.now() >= 0"))
    }
    @Test fun fetchGoesThroughTheBridgeWithHeadersAndBody() {
        val http = Fixtures.FakeHttp { BridgeResponse(201, "Created", listOf("Content-Type" to "text/plain", "X-A" to "1"), "hello é".toByteArray(), 3, it.url) }
        assertEquals("""{"s":201,"ok":true,"t":"hello é","h":"1","ct":"text/plain"}""", eval("""fetch('https://x.test/a', {method: 'POST', headers: {'X-Req': 'r'}, body: 'payload'}).then(async r => ({s: r.status, ok: r.ok, t: await r.text(), h: r.headers.get('x-a'), ct: r.headers.get('Content-Type')}))""", http))
        val r = http.seen.single(); assertEquals("POST", r.method); assertEquals("payload", String(r.body!!)); assertTrue(r.headers.any { it.first == "x-req" && it.second == "r" })
    }
    @Test fun fetchJsonAndUrlSearchParamsBody() {
        val http = Fixtures.FakeHttp { BridgeResponse(200, "OK", listOf("content-type" to "application/json"), """{"v":1}""".toByteArray(), 1, it.url) }
        assertEquals("1", eval("fetch('https://x.test/j', {method: 'POST', body: new URLSearchParams({a: 'b c'})}).then(r => r.json()).then(j => j.v)", http))
        val r = http.seen.single(); assertEquals("a=b+c", String(r.body!!)); assertTrue(r.headers.any { it.first == "content-type" && it.second.startsWith("application/x-www-form-urlencoded") })
    }
    @Test fun sandboxHasNoNodeOrFilesystemGlobals() {
        assertEquals("""["undefined","undefined","undefined","undefined"]""", eval("[typeof process, typeof fs, typeof XMLHttpRequest, typeof std]"))
        assertEquals("true", eval("(() => { try { require('fs'); return false; } catch (e) { return /Cannot find module/.test(e.message); } })()"))
        assertEquals("true", eval("(() => { try { require('child_process'); return false; } catch (e) { return true; } })()"))
    }
}
