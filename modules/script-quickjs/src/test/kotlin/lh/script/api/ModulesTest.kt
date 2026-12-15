package lh.script.api

import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import lh.script.api.Fixtures.run

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ModulesTest {
    @BeforeAll fun natives() = Fixtures.requireNatives()

    private fun eval(expr: String, preamble: String = ""): String {
        val o = run("$preamble\nconst __v = await (async () => ($expr))(); lh.variables.set('out', typeof __v === 'string' ? __v : JSON.stringify(__v));")
        assertTrue(o.ok, "script failed for `$expr`: ${o.error}")
        return (o.variables.local["out"] as JsonPrimitive).content
    }

    // ------------------------------------------------------------------ crypto-js (known-answer vectors)
    @Test fun hashesMatchKnownVectors() {
        val c = "const C = require('crypto-js');"
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", eval("C.MD5('').toString()", c))
        assertEquals("900150983cd24fb0d6963f7d28e17f72", eval("C.MD5('abc').toString()", c))
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", eval("C.SHA1('abc').toString()", c))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", eval("C.SHA256('abc').toString()", c))
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", eval("C.SHA256('').toString()", c))
        assertEquals("cb00753f45a35e8bb5a03d699ac65007272c32ab0eded1631a8b605a43ff5bed8086072ba1e7cc2358baeca134c825a7", eval("C.SHA384('abc').toString()", c))
        assertEquals("ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f", eval("C.SHA512('abc').toString()", c))
        assertEquals("248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1", eval("C.SHA256('abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq').toString()", c))
    }
    @Test fun hmacsAndEncodersMatchKnownVectors() {
        val c = "const C = require('crypto-js'); const msg = 'The quick brown fox jumps over the lazy dog';"
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8", eval("C.HmacSHA256(msg, 'key').toString()", c))
        assertEquals("80070713463e7749b90c2dc24911e275", eval("C.HmacMD5(msg, 'key').toString()", c))
        assertEquals("de7c9b85b8b78aa6bc8a7a36f70a90701c9db4d9", eval("C.HmacSHA1(msg, 'key').toString()", c))
        assertEquals("b42af09057bac1e2d41708e48a902e09b5ff7f12ab428a4fe86653c73dd248fb82f948a549f7b791a5b41915ee4d1ec3935357e4e2317250d0372afa2ebeeb3a", eval("C.HmacSHA512(msg, 'key').toString()", c))
        assertEquals("aGVsbG8=", eval("C.enc.Base64.stringify(C.enc.Utf8.parse('hello'))", c)); assertEquals("hello", eval("C.enc.Utf8.stringify(C.enc.Base64.parse('aGVsbG8='))", c))
        assertEquals("68656c6c6f", eval("C.enc.Hex.stringify(C.enc.Utf8.parse('hello'))", c)); assertEquals("hé", eval("C.enc.Utf8.stringify(C.enc.Hex.parse('68c3a9'))", c))
        assertEquals("/Rr/lG5Rgy0vT1XrXjfNUg7sFpgEnW8Tyd4Fy4vD+JI=".length.toString(), eval("C.HmacSHA256('x', 'k').toString(C.enc.Base64).length.toString()", c))
        assertEquals("true", eval("(() => { try { C.AES.encrypt('a', 'b'); return false; } catch (e) { return /not supported/.test(e.message); } })()", c))
    }
    @Test fun nodeCryptoFacade() {
        val c = "const crypto = require('crypto');"
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", eval("crypto.createHash('sha256').update('a').update('bc').digest('hex')", c))
        assertEquals("ungWv48Bz+pBQUDeXa4iI7ADYaOWF3qctBD/YfIAFa0=", eval("crypto.createHash('sha256').update('abc').digest('base64')", c))
        assertEquals("f7bc83f430538424b13298e6aa6fb143ef4d59a14946175997479dbc2d1a3cd8", eval("crypto.createHmac('sha256', 'key').update('The quick brown fox jumps over the lazy dog').digest('hex')", c))
        assertEquals("16", eval("crypto.randomBytes(16).length.toString()", c))
    }

    // ------------------------------------------------------------------ lodash / uuid / dayjs
    @Test fun lodashCommonHelpers() {
        val c = "const _ = require('lodash');"
        assertEquals("1", eval("_.get({a: [{b: 1}]}, 'a[0].b')", c)); assertEquals("d", eval("_.get({}, 'a.b', 'd')", c)); assertEquals("""{"a":{"b":[null,5]}}""", eval("_.set({}, 'a.b[1]', 5)", c))
        assertEquals("[2,4]", eval("_.map([1,2], x => x * 2)", c)); assertEquals("""["a","b"]""", eval("_.map([{n:'a'},{n:'b'}], 'n')", c)); assertEquals("[2,3]", eval("_.filter([1,2,3], x => x > 1)", c))
        assertEquals("""{"id":2}""", eval("_.find([{id:1},{id:2}], {id: 2})", c)); assertEquals("""[{"n":1},{"n":3}]""", eval("_.sortBy([{n:3},{n:1}], 'n')", c)); assertEquals("""[{"n":3},{"n":1}]""", eval("_.orderBy([{n:1},{n:3}], ['n'], ['desc'])", c))
        assertEquals("""{"a":[1,2],"b":[3]}""", eval("_.groupBy([1,2,3], x => x < 3 ? 'a' : 'b')", c)); assertEquals("""{"a":1}""", eval("_.pick({a:1,b:2}, ['a'])", c)); assertEquals("""{"b":2}""", eval("_.omit({a:1,b:2}, 'a')", c))
        assertEquals("[1,2,3]", eval("_.uniq([1,1,2,3,3])", c)); assertEquals("[1,2,3]", eval("_.flatten([[1],[2,3]])", c)); assertEquals("6", eval("_.sum([1,2,3])", c)); assertEquals("""[[1,2],[3]]""", eval("_.chunk([1,2,3], 2)", c))
        assertEquals("true", eval("_.isEqual({a:[1,{b:2}]}, {a:[1,{b:2}]})", c)); assertEquals("true", eval("_.isEmpty({}) && _.isEmpty([]) && !_.isEmpty([1])", c)); assertEquals("""{"a":{"b":1,"c":2}}""", eval("_.merge({a:{b:1}}, {a:{c:2}})", c))
        assertEquals("fooBar", eval("_.camelCase('foo_bar')", c)); assertEquals("foo-bar", eval("_.kebabCase('fooBar')", c)); assertEquals("Abc", eval("_.capitalize('aBC')", c)); assertEquals("""[0,1,2]""", eval("_.range(3)", c))
        assertEquals("""{"x":1,"y":2}""", eval("_.mapValues({x:1,y:2}, v => v)", c)); assertEquals("6", eval("_.reduce([1,2,3], (a, b) => a + b, 0)", c)); assertEquals("6", eval("_.reduce([1,2,3], (a, b) => a + b)", c)); assertEquals("true", eval("_.includes([1,2], 2) && _.includes('abc', 'b')", c))
        assertEquals("""{"a":1}""", eval("_.cloneDeep({a:1})", c)); assertEquals("true", eval("(() => { const o = {a:{b:1}}; return _.cloneDeep(o).a !== o.a; })()", c))
    }
    @Test fun uuidModule() {
        val c = "const uuid = require('uuid');"
        assertEquals("true", eval("uuid.validate(uuid.v4()) && uuid.version(uuid.v4()) === 4 && uuid.v4() !== uuid.v4()", c)); assertEquals("true", eval("uuid.validate(uuid.v1()) && uuid.version(uuid.v1()) === 1", c))
        assertEquals("false", eval("uuid.validate('nope')", c)); assertEquals("""[18,52,86,120]""", eval("Array.from(uuid.parse('12345678-1234-4234-8234-123456789abc').slice(0, 4))", c))
    }
    @Test fun dayjsAndMomentAliasFormatAndArithmetic() {
        val c = "const dayjs = require('dayjs'); const moment = require('moment');"
        assertEquals("2024-03-15 10:30:45.123", eval("dayjs.utc('2024-03-15T10:30:45.123Z').format('YYYY-MM-DD HH:mm:ss.SSS')", c))
        assertEquals("Friday, March 15th".replace("15th", "15"), eval("dayjs.utc('2024-03-15T10:30:45Z').format('dddd, MMMM D')", c))
        assertEquals("2024-04-15T10:30:45.000Z", eval("dayjs.utc('2024-03-15T10:30:45Z').add(1, 'month').toISOString()", c))
        assertEquals("2024-02-29T00:00:00.000Z", eval("dayjs.utc('2024-01-31T00:00:00Z').add(1, 'month').toISOString()", c)); assertEquals("2024-03-14T10:30:45.000Z", eval("dayjs.utc('2024-03-15T10:30:45Z').subtract(1, 'day').toISOString()", c))
        assertEquals("2024-03-15T00:00:00.000Z", eval("dayjs.utc('2024-03-15T10:30:45Z').startOf('day').toISOString()", c)); assertEquals("2024-03-15T23:59:59.999Z", eval("dayjs.utc('2024-03-15T10:30:45Z').endOf('day').toISOString()", c))
        assertEquals("2024-03-01T00:00:00.000Z", eval("dayjs.utc('2024-03-15T10:30:45Z').startOf('month').toISOString()", c)); assertEquals("1710498645", eval("dayjs.utc('2024-03-15T10:30:45Z').unix().toString()", c))
        assertEquals("true", eval("dayjs('2024-01-01').isBefore(dayjs('2024-02-01')) && dayjs('2024-02-01').isAfter('2024-01-01') && dayjs('2024-01-01').isSame(dayjs('2024-01-01'))", c))
        assertEquals("30", eval("dayjs('2024-02-01').diff(dayjs('2024-01-02'), 'day').toString()", c)); assertEquals("1", eval("dayjs('2024-03-01').diff(dayjs('2024-02-01'), 'month').toString()", c))
        assertEquals("2024-12-25", eval("dayjs('25/12/2024', 'DD/MM/YYYY').format('YYYY-MM-DD')", c)); assertEquals("true", eval("moment === dayjs && moment().isValid()", c)); assertEquals("false", eval("dayjs('garbage').isValid()", c))
    }

    // ------------------------------------------------------------------ ajv / tv4 / xml2js / csv / small modules
    @Test fun ajvValidatesSchemas() {
        val c = """const Ajv = require('ajv'); const ajv = new Ajv(); const schema = {type: 'object', required: ['id', 'tags'], additionalProperties: false, properties: {id: {type: 'integer', minimum: 1}, name: {type: 'string', minLength: 2, pattern: '^[A-Z]'}, tags: {type: 'array', items: {type: 'string'}, minItems: 1, uniqueItems: true}, kind: {enum: ['a', 'b']}, nested: {oneOf: [{type: 'null'}, {type: 'object', properties: {x: {type: 'number'}}, required: ['x']}]}}};"""
        assertEquals("true", eval("ajv.compile(schema)({id: 1, name: 'Zed', tags: ['x'], kind: 'a', nested: null})", c))
        assertEquals("true", eval("""(() => { const v = ajv.compile(schema); const ok = v({id: 1, extra: 1}); return !ok && v.errors.some(e => e.keyword === 'required') && v.errors.some(e => e.keyword === 'additionalProperties'); })()""", c))
        assertEquals("""["/id","/name","/name","/tags/1"]""", eval("""(() => { const v = ajv.compile(schema); v({id: 0, name: 'z', tags: ['a', 3]}); return v.errors.map(e => e.instancePath); })()""", c))
        assertEquals("true", eval("ajv.compile({anyOf: [{type: 'string'}, {type: 'number'}]})(5) && !ajv.compile({not: {type: 'string'}})('s') && ajv.compile({type: 'string', format: 'email'})('a@b.co')", c))
        assertEquals("true", eval("ajv.compile({definitions: {p: {type: 'integer'}}, properties: {a: {\$ref: '#/definitions/p'}}})({a: 1}) && !ajv.compile({definitions: {p: {type: 'integer'}}, properties: {a: {\$ref: '#/definitions/p'}}})({a: 'x'})", c))
    }
    @Test fun tv4Shim() {
        assertEquals("""{"ok":true,"bad":false,"msg":"must be string"}""", eval("""(() => { const tv4 = require('tv4'); const a = tv4.validate({a: 'x'}, {properties: {a: {type: 'string'}}}); const b = tv4.validate({a: 1}, {properties: {a: {type: 'string'}}}); return {ok: a, bad: b, msg: tv4.error.message}; })()"""))
    }
    @Test fun xml2jsFollowsDefaultConventions() {
        val c = "const x = require('xml2js'); const xml = '<?xml version=\"1.0\"?><root id=\"7\"><item k=\"a\">one</item><item k=\"b\">two</item><empty/><t><![CDATA[<raw>]]></t></root>';"
        assertEquals("""{"root":{"${'$'}":{"id":"7"},"item":[{"${'$'}":{"k":"a"},"_":"one"},{"${'$'}":{"k":"b"},"_":"two"}],"empty":[""],"t":["<raw>"]}}""", eval("(() => { let r; x.parseString(xml, (e, v) => { r = v; }); return r; })()", c))
        assertEquals("""{"root":{"a":"1","b":"2"}}""", eval("""(() => { let r; x.parseString('<root><a>1</a><b>2</b></root>', {explicitArray: false}, (e, v) => { r = v; }); return r; })()""", c))
        assertEquals("true", eval("""(() => { let err; x.parseString('<a><b></a>', (e) => { err = e; }); return !!err; })()""", c))
        assertEquals("""{"r":{"n":"x &amp; y"}}""".replace("&amp;", "&"), eval("""(() => { let r; x.parseString('<r><n>x &amp; y</n></r>', {explicitArray: false}, (e, v) => { r = v; }); return r; })()""", c))
    }
    @Test fun postmanXml2JsonGlobalViaPmShim() {
        val o = run("const j = xml2Json('<a><b>1</b></a>'); lh.variables.set('v', JSON.stringify(j));", compat = setOf(Compat.PM))
        assertTrue(o.ok, o.error.toString()); assertEquals(JsonPrimitive("""{"a":{"b":"1"}}"""), o.variables.local["v"])
    }
    @Test fun csvParseHandlesQuotesColumnsAndOptions() {
        val c = "const { parse } = require('csv-parse/sync'); const q = String.fromCharCode(34); const same = (a, b) => JSON.stringify(a) === JSON.stringify(b);"
        val doc = "'id,name,note\\n1,' + q + 'A, Inc' + q + ',' + q + 'say ' + q + q + 'hi' + q + q + q + '\\n2,B,\\n'"
        assertEquals("true", eval("same(parse($doc, {columns: true}), [{id: '1', name: 'A, Inc', note: 'say ' + q + 'hi' + q}, {id: '2', name: 'B', note: ''}])", c))
        assertEquals("true", eval("same(parse('a;b\\nc;d', {delimiter: ';'}), [['a','b'],['c','d']])", c))
        assertEquals("true", eval("same(parse('n\\n1', {columns: true, cast: true}), [{n: 1}])", c))
        assertEquals("true", eval("(() => { try { parse('a,' + q + 'b'); return false; } catch (e) { return /Quote/.test(e.message); } })()", c))
    }
    @Test fun smallNodeModules() {
        assertEquals("true", eval("JSON.stringify(require('querystring').parse('a=1&b=2&b=3')) === JSON.stringify({a: '1', b: ['2', '3']})"))
        assertEquals("a=1&b=x%20y", eval("require('querystring').stringify({a: 1, b: 'x y'})"))
        assertEquals("/a/c.txt", eval("require('path').join('/a', 'b', '..', 'c.txt')")); assertEquals(".json", eval("require('path').extname('x/y.json')")); assertEquals("y", eval("require('path').basename('x/y.json', '.json')"))
        assertEquals("h.com|/p?q=1", eval("(() => { const u = require('url').parse('https://h.com/p?q=1'); return u.host + '|' + u.path; })()"))
        assertEquals("true", eval("""(() => { const E = require('events'); const e = new E(); const o = []; e.on('x', v => o.push('a' + v)); e.once('x', v => o.push('b' + v)); e.emit('x', 1); e.emit('x', 2); return o.join() === 'a1,b1,a2'; })()"""))
        assertEquals("""1 two {"x":3}""", eval("require('util').format('%d %s %j', 1, 'two', {x: 3})"))
        assertEquals("true", eval("(() => { const a = require('assert'); a.strictEqual(1, 1); a.deepStrictEqual({a: 1}, {a: 1}); try { a.strictEqual(1, 2); return false; } catch (e) { return e.name === 'AssertionError'; } })()"))
        assertEquals("true", eval("typeof require('chai').expect === 'function' && typeof require('buffer').Buffer === 'function'"))
    }
    @Test fun unknownModulesGiveAHelpfulError() {
        val o = run("require('left-pad')"); assertTrue(!o.ok); assertTrue(o.error!!.message.contains("Cannot find module 'left-pad'"), o.error.toString())
    }
}
