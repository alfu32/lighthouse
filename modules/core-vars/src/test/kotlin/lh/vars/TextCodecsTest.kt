package lh.vars

import lh.model.KeyValue
import lh.vars.text.HeadersText
import lh.vars.text.VarsText
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PropertiesCodecTest {
    private fun kv(k: String, v: String, enabled: Boolean = true, secret: Boolean = false) = KeyValue(k, v, enabled, secret)

    @Test
    fun parsesNamesValuesCommentsDisabledAndSecretRows() {
        val r = VarsText.parseProperties("""
            # a comment
            ! another comment

            host=api.example.com
            @secret token = abc{{suffix}}
            #! legacy=off
            #! @secret old=x
            #! just a note
            url=https://h/p?a=b&c=d
        """.trimIndent())
        assertTrue(r.ok, r.issues.toString())
        assertEquals(listOf(
            kv("host", "api.example.com"), kv("token", "abc{{suffix}}", secret = true),
            kv("legacy", "off", enabled = false), kv("old", "x", enabled = false, secret = true),
            kv("url", "https://h/p?a=b&c=d"),
        ), r.value)
    }

    @Test
    fun escapesRoundTripAndPlainBackslashesSurvive() {
        val values = listOf("C:\\Users\\me", "line1\nline2", "tab\there", "back\\nslash", "ends with \\", " leading", "trailing ", "a=b=c", "{{x}} # not a comment", "\\u0041", "x\\\ny", "\\ ", "unicode ✓ ünï", "")
        for (v in values) {
            val text = VarsText.formatProperties(listOf(kv("k", v)))
            val back = VarsText.parseProperties(text)
            assertTrue(back.ok, "$v -> $text -> ${back.issues}")
            assertEquals(listOf(kv("k", v)), back.value, "value '$v' through '$text'")
        }
        assertEquals("k=C:\\Users\\me\n", VarsText.formatProperties(listOf(kv("k", "C:\\Users\\me"))), "a plain path is written untouched")
    }

    @Test
    fun reportsProblemsWithLineNumbersAndKeepsGoing() {
        val r = VarsText.parseProperties("a=1\nnonsense\n=novalue\nb c=2\na=3\nok=1")
        assertEquals(listOf(2, 3, 4, 5), r.issues.map { it.line })
        assertEquals(listOf("a", "b c", "a", "ok"), r.value.map { it.key })
    }

    @Test
    fun crlfInputAndStableReformat() {
        val r = VarsText.parseProperties("a=1\r\nb=2\r\n")
        assertEquals(listOf(kv("a", "1"), kv("b", "2")), r.value)
        val once = VarsText.formatProperties(r.value)
        assertEquals(once, VarsText.formatProperties(VarsText.parseProperties(once).value))
    }

    @Test
    fun randomTablesRoundTrip() {
        val rnd = Random(7)
        val alphabet = "abc {}=\\\n\r\t#!@:.\"'ü✓01{{x}}"
        repeat(300) {
            val vars = (0 until rnd.nextInt(1, 6)).map { i ->
                kv("v$i.n", String(CharArray(rnd.nextInt(0, 12)) { alphabet[rnd.nextInt(alphabet.length)] }), rnd.nextBoolean(), rnd.nextBoolean())
            }
            val back = VarsText.parseProperties(VarsText.formatProperties(vars))
            assertEquals(vars, back.value)
        }
    }
}

class YamlVarsCodecTest {
    private fun kv(k: String, v: String, enabled: Boolean = true, secret: Boolean = false) = KeyValue(k, v, enabled, secret)

    @Test
    fun nestedMapsFlattenToAbsoluteDottedNames() {
        val r = VarsText.parseYaml("""
            scope:
              subscope:
                var1: value/{{expression}}
                varn: other
              top: 1
            plain: x
        """.trimIndent())
        assertTrue(r.ok, r.issues.toString())
        assertEquals(listOf(kv("scope.subscope.var1", "value/{{expression}}"), kv("scope.subscope.varn", "other"), kv("scope.top", "1"), kv("plain", "x")), r.value)
    }

    @Test
    fun theDottedNamesAreUsableAsAccessorsInTheInterpolator() {
        val vars = VarsText.parseYaml("scope:\n  subscope:\n    var1: hello\n    var2: '{{scope.subscope.var1}} world'\n").value
        val f = VariableStack.build(environment = vars).freeze()
        assertEquals("hello world", f.interpolate("{{scope.subscope.var2}}").text)
    }

    @Test
    fun tagsCarrySecretAndDisabledFlagsAndAMapTagAppliesToItsChildren() {
        val r = VarsText.parseYaml("a: !secret s\nb: !disabled d\nc: !disabled-secret x\ngroup: !secret\n  g1: 1\n  g2: 2\n")
        assertTrue(r.ok, r.issues.toString())
        assertEquals(listOf(kv("a", "s", secret = true), kv("b", "d", enabled = false), kv("c", "x", enabled = false, secret = true), kv("group.g1", "1", secret = true), kv("group.g2", "2", secret = true)), r.value)
    }

    @Test
    fun expressionsSurviveQuotedAndUnquotedAndWithTags() {
        val r = VarsText.parseYaml("a: {{x}}\nb: '{{x}}'\nc: \"{{x}}\"\nd: !secret {{x}}/y\ne: it's {{x}}\nf: {{it's}}\n")
        assertTrue(r.ok, r.issues.toString())
        assertEquals(listOf("{{x}}", "{{x}}", "{{x}}", "{{x}}/y", "it's {{x}}", "{{it's}}"), r.value.map { it.value })
        assertEquals(listOf(false, false, false, true, false, false), r.value.map { it.secret })
    }

    @Test
    fun scalarsKeepTheirSourceTextAndBlockScalarsWork() {
        val r = VarsText.parseYaml("n: 42\nt: true\nf: 1.50\nempty:\nnul: null\nlit: |\n  line1\n  line2\nfold: >-\n  a\n  b\nq: \"a\\nb\"\n")
        assertTrue(r.ok, r.issues.toString())
        assertEquals(listOf("42", "true", "1.50", "", "", "line1\nline2\n", "a b", "a\nb"), r.value.map { it.value })
    }

    @Test
    fun aBlockScalarContainingBracesIsNotRequoted() {
        val r = VarsText.parseYaml("body: |\n  k: {{x}}\n  z\nnext: {{y}}\n")
        assertEquals(listOf("k: {{x}}\nz\n", "{{y}}"), r.value.map { it.value })
    }

    @Test
    fun flatQuotedDottedKeysAreTheSameVariables() {
        val r = VarsText.parseYaml("\"a.b\": 1\nc:\n  d: 2\n")
        assertEquals(listOf(kv("a.b", "1"), kv("c.d", "2")), r.value)
    }

    @Test
    fun problemsAreReportedWithAPositionAndNeverThrow() {
        val bad = VarsText.parseYaml("a: 1\nb: [unclosed\n")
        assertTrue(bad.issues.isNotEmpty() && bad.issues.first().line >= 1, bad.issues.toString())
        val list = VarsText.parseYaml("a:\n  - 1\n  - 2\n")
        assertTrue(list.issues.any { it.message.contains("list") }, list.issues.toString())
        val tag = VarsText.parseYaml("a: !wat x\n")
        assertTrue(tag.issues.any { it.message.contains("unknown tag") }, tag.issues.toString())
        assertEquals(listOf(kv("a", "x")), tag.value)
        assertTrue(VarsText.parseYaml("just text").issues.isNotEmpty())
        assertTrue(VarsText.parseYaml("").ok && VarsText.parseYaml("# only a comment\n").ok)
    }

    @Test
    fun formatGroupsDottedNamesIntoScopesAndKeepsFlags() {
        val vars = listOf(kv("scope.subscope.var1", "v1"), kv("scope.subscope.varn", "{{x}}/y", secret = true), kv("scope.other", "o", enabled = false), kv("plain", "p"))
        val text = VarsText.formatYaml(vars)
        assertEquals("scope:\n  subscope:\n    var1: v1\n    varn: !secret {{x}}/y\n  other: !disabled o\nplain: p\n", text)
        assertEquals(vars, VarsText.parseYaml(text).value)
    }

    @Test
    fun aNameThatIsBothAValueAndAScopeFallsBackToAFlatKey() {
        val vars = listOf(kv("a", "1"), kv("a.b", "2"), kv("c.d", "3"), kv("x", "y"), kv("c.e", "4"))
        val text = VarsText.formatYaml(vars)
        assertTrue(text.contains("\"a.b\": 2"), text)
        assertTrue(text.contains("\"c.e\": 4"), "a scope that was already written and closed is not reopened: $text")
        assertEquals(vars, VarsText.parseYaml(text).value)
    }

    @Test
    fun trickyValuesRoundTrip() {
        val values = listOf("", "null", "~", "yes", "true", "12:30", "a: b", "x #y", "# lead", "- dash", "-", "---", "[a]", "{a: b}", "{{x}}", "{{x}} # c", "it's", "say \"hi\"", "back\\slash", "tab\tx", " lead", "trail ", "multi\nline", "multi\nline\n", "multi\n\n", "  indented\nsecond", "\nstarts", "cr\r\nlf", "unicode ✓", "*star", "&amp", "!bang", "%pct", "@at", "`tick", "|pipe", ">gt", "?q", ":c")
        for (v in values) {
            val vars = listOf(kv("k", v), kv("g.s", v, secret = true), kv("g.t", v, enabled = false))
            val text = VarsText.formatYaml(vars)
            val back = VarsText.parseYaml(text)
            assertTrue(back.ok, "'$v' -> \n$text\n${back.issues}")
            assertEquals(vars, back.value, "value '$v' through\n$text")
        }
    }

    @Test
    fun randomTablesRoundTripAndReformatIsStable() {
        val rnd = Random(11)
        val names = listOf("a", "b", "a.x", "a.y", "b.c.d", "c.d", "e", "f.g")
        val alphabet = "abc {}:#'\"\\\n-!*&01{{x}}ü"
        repeat(300) {
            val vars = names.shuffled(rnd).take(rnd.nextInt(1, 6)).map { n ->
                kv(n, String(CharArray(rnd.nextInt(0, 10)) { alphabet[rnd.nextInt(alphabet.length)] }), rnd.nextBoolean(), rnd.nextBoolean())
            }
            val text = VarsText.formatYaml(vars)
            val back = VarsText.parseYaml(text)
            assertTrue(back.ok, "$vars\n$text\n${back.issues}")
            assertEquals(vars, back.value, text)
            assertEquals(text, VarsText.formatYaml(back.value), "format(parse(format(x))) is stable")
        }
    }
}

class HeadersCodecTest {
    private fun kv(k: String, v: String, enabled: Boolean = true) = KeyValue(k, v, enabled)

    @Test
    fun parsesHeadersWithColonsExpressionsDisabledRowsAndComments() {
        val r = HeadersText.parse("""
            Content-Type: application/json
            Authorization: Bearer {{token}}
            X-Url: https://h:8080/p
            X-Kp: {{kp:Group/Entry#Field}}
            # X-Debug: 1
            // X-Trace: on
            # just some words: and a colon
            ## a banner
            X-Empty:
            Set-Cookie: a=1
            Set-Cookie: b=2
            :authority: example.com
            {{name}}: v
            X-Long: first
              second part
        """.trimIndent())
        assertTrue(r.ok, r.issues.toString())
        assertEquals(listOf(
            kv("Content-Type", "application/json"), kv("Authorization", "Bearer {{token}}"), kv("X-Url", "https://h:8080/p"),
            kv("X-Kp", "{{kp:Group/Entry#Field}}"), kv("X-Debug", "1", false), kv("X-Trace", "on", false), kv("X-Empty", ""),
            kv("Set-Cookie", "a=1"), kv("Set-Cookie", "b=2"), kv(":authority", "example.com"), kv("{{name}}", "v"), kv("X-Long", "first second part"),
        ), r.value)
    }

    @Test
    fun aColonInsideAnExpressionDoesNotSplitTheName() {
        assertEquals(listOf(kv("{{kp:h}}", "v")), HeadersText.parse("{{kp:h}}: v").value)
    }

    @Test
    fun reportsLinesWithoutAColonOrAName() {
        val r = HeadersText.parse("A: 1\nnonsense\n: x\nB c: 2\nD: 4")
        assertEquals(listOf(2, 3, 4), r.issues.map { it.line })
        assertEquals(listOf("A", "B c", "D"), r.value.map { it.key })
    }

    @Test
    fun formatRoundTripsAndKeepsCaseAndDuplicates() {
        val headers = listOf(kv("content-TYPE", "text/plain"), kv("Set-Cookie", "a=1"), kv("Set-Cookie", "b=2"), kv("X-Off", "1", false), kv("X-Empty", ""), kv("X-Expr", "Bearer {{a:b}}:{{c}}"))
        val text = HeadersText.format(headers)
        assertEquals("content-TYPE: text/plain\nSet-Cookie: a=1\nSet-Cookie: b=2\n# X-Off: 1\nX-Empty:\nX-Expr: Bearer {{a:b}}:{{c}}\n", text)
        assertEquals(headers, HeadersText.parse(text).value)
        assertEquals(text, HeadersText.format(HeadersText.parse(text).value))
    }
}

class CodecsNeverThrowTest {
    @Test
    fun arbitraryTextIsAlwaysAnswered() {
        val rnd = Random(3)
        val alphabet = "ab:=#!@{}[]|>-\"'\\\n\r\t .,&*%`0é"
        repeat(2000) {
            val text = String(CharArray(rnd.nextInt(0, 60)) { alphabet[rnd.nextInt(alphabet.length)] })
            VarsText.parseProperties(text); VarsText.parseYaml(text); HeadersText.parse(text)
        }
    }
}
