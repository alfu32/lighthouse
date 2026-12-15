package lh.mock

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PathPatternTest {
    @Test fun literalAndParams() {
        val p = PathPattern.compile("/users/{id}/orders/{oid}")
        assertEquals(mapOf("id" to "7", "oid" to "9"), p.match("/users/7/orders/9"))
        assertNull(p.match("/users/7/orders"))
        assertNull(p.match("/users/7/orders/9/x"))
    }

    @Test fun trailingSlashesAreIgnored() {
        assertNotNull(PathPattern.compile("/users/").match("/users"))
        assertNotNull(PathPattern.compile("/users").match("/users/"))
        assertNotNull(PathPattern.compile("/").match("/"))
    }

    @Test fun wildcards() {
        assertNotNull(PathPattern.compile("/a/*/c").match("/a/b/c"))
        assertNull(PathPattern.compile("/a/*/c").match("/a/b/x/c"))
        val any = PathPattern.compile("/api/**")
        assertNotNull(any.match("/api"))
        assertNotNull(any.match("/api/x/y/z"))
        assertNull(any.match("/apix"))
        assertNotNull(PathPattern.compile("/**").match("/anything/at/all"))
        assertNotNull(PathPattern.compile("/**").match("/"))
    }

    @Test fun restParameterCapturesSlashes() {
        assertEquals(mapOf("rest" to "a/b/c"), PathPattern.compile("/files/{rest*}").match("/files/a/b/c"))
    }

    @Test fun paramsArePercentDecoded() {
        assertEquals("a b/c", PathPattern.compile("/x/{v}").match("/x/a%20b%2Fc")!!["v"])
        assertEquals("héllo", PathPattern.compile("/x/{v}").match("/x/h%C3%A9llo")!!["v"])
        assertEquals("100%", PathPattern.compile("/x/{v}").match("/x/100%")!!["v"])
    }

    @Test fun paramInsideSegmentAndRegexMetaCharsAreEscaped() {
        assertEquals("42", PathPattern.compile("/file-{id}.json").match("/file-42.json")!!["id"])
        assertNull(PathPattern.compile("/file-{id}.json").match("/file-42xjson"))
    }

    @Test fun invalidPatternsAreRejected() {
        assertFailsWith<IllegalArgumentException> { PathPattern.compile("/a/{") }
        assertFailsWith<IllegalArgumentException> { PathPattern.compile("/a/{}") }
        assertFailsWith<IllegalArgumentException> { PathPattern.compile("/a/{x}/{x}") }
    }
}

class ValueMatcherTest {
    @Test fun syntax() {
        assertTrue(ValueMatcher.parse("a").matches("a"))
        assertFalse(ValueMatcher.parse("a").matches("A"))
        assertTrue(ValueMatcher.parse("*").matches(""))
        assertFalse(ValueMatcher.parse("*").matches(null))
        assertTrue(ValueMatcher.parse("!").matches(null))
        assertFalse(ValueMatcher.parse("!").matches("x"))
        assertTrue(ValueMatcher.parse("re:ab+c").matches("abbc"))
        assertFalse(ValueMatcher.parse("re:ab+c").matches("xabbc"))
    }

    @Test fun multiValue() {
        assertTrue(ValueMatcher.parse("b").matchesAny(listOf("a", "b")))
        assertTrue(ValueMatcher.parse("!").matchesAny(emptyList()))
        assertFalse(ValueMatcher.parse("!").matchesAny(listOf("a")))
        assertFalse(ValueMatcher.parse("*").matchesAny(emptyList()))
    }

    @Test fun validation() {
        assertNotNull(ValueMatcher.validate("re:("))
        assertNull(ValueMatcher.validate("re:(a)"))
        assertNull(ValueMatcher.validate("plain"))
    }
}

class JsonPathLiteTest {
    private val doc = Json.parseToJsonElement("""{"user":{"id":5,"name":"Ann","tags":["a","b"]},"items":[{"sku":"A1"},{"sku":"B2"}],"nul":null}""")
    private fun sel(p: String) = JsonPathLite.select(doc, p).map(JsonPathLite::asString)

    @Test fun childIndexWildcard() {
        assertEquals(listOf("5"), sel("$.user.id"))
        assertEquals(listOf("b"), sel("$.user.tags[1]"))
        assertEquals(listOf("b"), sel("$.user.tags[-1]"))
        assertEquals(listOf("A1", "B2"), sel("$.items[*].sku"))
        assertEquals(listOf("Ann"), sel("$['user']['name']"))
        assertEquals(listOf("A1", "B2"), sel("$..sku"))
    }

    @Test fun missingAndNull() {
        assertEquals(emptyList(), sel("$.nope"))
        assertEquals(emptyList(), sel("$.user.tags[9]"))
        assertEquals(listOf(""), sel("$.nul"))
    }

    @Test fun relativePathGetsRoot() { assertEquals(listOf("5"), sel("user.id")) }

    @Test fun badPaths() {
        assertFailsWith<IllegalArgumentException> { JsonPathLite.parse("$.a[") }
        assertFailsWith<IllegalArgumentException> { JsonPathLite.parse("$.a[x]") }
        assertFailsWith<IllegalArgumentException> { JsonPathLite.parse("") }
    }
}

class TemplatesTest {
    @Test fun requestValues() {
        val v = view("POST", "/users/7?x=1&x=2&name=Ann%20B", listOf("X-Trace" to "abc"), """{"a":{"b":[10,20]},"s":"hi"}""")
        v.pathParams = mapOf("id" to "7")
        val c = tctx(v)
        fun r(t: String) = Templates.render(t, c)
        assertEquals("POST", r("{{request.method}}"))
        assertEquals("/users/7", r("{{request.path}}"))
        assertEquals("7", r("{{request.path.id}}"))
        assertEquals("1", r("{{request.query.x}}"))
        assertEquals("Ann B", r("{{request.query.name}}"))
        assertEquals("abc", r("{{ request.headers.X-Trace }}"))
        assertEquals("20", r("{{request.body.json.a.b[1]}}"))
        assertEquals("hi", r("{{request.body.json.s}}"))
        assertEquals("", r("{{request.query.nope}}"))
        assertEquals("/users/7?x=1&x=2&name=Ann%20B", r("{{request.url}}"))
    }

    @Test fun stateAndFilters() {
        val c = tctx(state = mapOf("who" to "ann"))
        assertEquals("ANN", Templates.render("{{state.who | upper}}", c))
        assertEquals("\"ann\"", Templates.render("{{state.who | json}}", c))
        assertEquals("fallback", Templates.render("{{state.nope | default \"fallback\"}}", c))
        assertEquals("a%20b", Templates.render("{{ request.query.q | urlencode }}", tctx(view(target = "/?q=a%20b")).also {}).replace("+", "%20"))
        assertEquals("YW5u", Templates.render("{{state.who | base64}}", c))
    }

    @Test fun randomHelpersAreSeededAndInRange() {
        val a = Templates.render("{{random.int 5 7}}-{{random.uuid}}-{{random.string 6}}-{{random.pick x y z}}", tctx(seed = 1))
        val b = Templates.render("{{random.int 5 7}}-{{random.uuid}}-{{random.string 6}}-{{random.pick x y z}}", tctx(seed = 1))
        assertEquals(a, b)
        repeat(50) { assertTrue(Templates.render("{{random.int 5 7}}", tctx(seed = it.toLong())).toInt() in 5..7) }
        assertTrue(Regex("[0-9a-f-]{36}").matches(Templates.render("{{\$guid}}", tctx())))
    }

    @Test fun nowAndEscapes() {
        val c = tctx()
        assertTrue(Templates.render("{{now}}", c).endsWith("Z"))
        assertTrue(Templates.render("{{now.epoch}}", c).toLong() > 1_600_000_000L)
        assertEquals("{{literal}}", Templates.render("\\{{literal}}", c))
        assertEquals("a {{ unclosed", Templates.render("a {{ unclosed", c))
        assertEquals("", Templates.render("{{unknown.thing}}", c))
        assertEquals("""{"a":{"b":1}}""", Templates.render("""{"a":{"b":1}}""", c))
    }
}

class LoaderTest {
    @Test fun parsesAFullDefinition() {
        val d = yaml("""
            format: 1
            name: api
            port: 0
            state: { greeting: hello }
            routes:
              - name: get-user
                priority: 5
                match: { method: GET, path: "/users/{id}", query: { v: "*" }, headers: { X-A: "re:a.*" }, body: { json: { "${'$'}.a": "1" } } }
                response: { status: 201, headers: { X-T: "1" }, body: "ok", delayMs: 1, delayMaxMs: 3 }
              - match: { path: /f }
                responses: [ { status: 200 }, { status: 500, fault: reset } ]
                sequence: cycle
            fallback: { status: 418 }
        """)
        assertEquals(2, d.routes.size)
        assertEquals(SequenceMode.CYCLE, d.routes[1].sequence)
        assertEquals(FaultKind.RESET, d.routes[1].responses[1].fault)
        assertEquals(418, d.fallback!!.status)
    }

    private fun problems(text: String): String = assertFailsWith<MockConfigException> { yaml(text) }.message!!

    @Test fun reportsLineAndColumnForUnknownKeys() {
        val m = problems("""
            name: x
            routez: []
        """)
        assertTrue(m.contains("test.mock.yaml:2"), m)
    }

    @Test fun validationProblemsAreCollected() {
        val m = problems("""
            name: bad name
            port: 70000
            routes:
              - match: { path: "/a/{" }
              - match: { query: { q: "re:(" } }
                response: { status: 200 }
                handler: "() => 1"
              - response: { status: 200, body: a, bodyFile: b }
        """)
        assertTrue("name must be" in m, m)
        assertTrue("out of range" in m, m)
        assertTrue("routes[0]" in m && "bad path pattern" in m, m)
        assertTrue("invalid regex" in m, m)
        assertTrue("mutually exclusive" in m, m)
        assertTrue("either body or bodyFile" in m, m)
    }

    @Test fun routeWithoutResponseIsRejected() {
        assertTrue("needs one of" in problems("name: a\nroutes:\n  - match: { path: / }\n"))
    }
}
