package lh.editor

import java.awt.Color
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HighlighterTest {
    private val p = RegexSyntaxHighlighter.DarkPalette
    private fun hl(lang: String, line: String, hook: VariableHook? = VariableHook.Default) =
        RegexSyntaxHighlighter.highlightLine(lang, line, palette = p, variableHook = hook)

    private fun colorAt(tokens: List<SyntaxToken>, index: Int): Color? =
        tokens.firstOrNull { index >= it.start && index < it.endExclusive }?.color

    @Test fun jsonKeysVsValues() {
        val line = """  "name": "bob", "n": 12, "ok": true"""
        val t = hl("json", line)
        assertEquals(p.property, colorAt(t, line.indexOf("name")))
        assertEquals(p.stringLiteral, colorAt(t, line.indexOf("bob")))
        assertEquals(p.numberLiteral, colorAt(t, line.indexOf("12")))
        assertEquals(p.keyword, colorAt(t, line.indexOf("true")))
    }

    @Test fun variableInsideStringSplitsStringToken() {
        val line = """"{{baseUrl}}/users""""
        val t = hl("json", line)
        assertEquals(p.variable, colorAt(t, line.indexOf("baseUrl")))
        assertEquals(p.stringLiteral, colorAt(t, line.indexOf("users")))
        assertEquals(p.stringLiteral, colorAt(t, 0))
    }

    @Test fun unresolvedVariablesUseWarningColor() {
        val hook = VariableHook(resolver = { if (it == "known") VariableState.Resolved else VariableState.Unresolved })
        val line = "{{known}} {{missing}}"
        val t = hl("plain", line, hook)
        assertEquals(p.variable, colorAt(t, 3))
        assertEquals(p.variableUnresolved, colorAt(t, line.indexOf("missing")))
    }

    @Test fun nullHookDisablesVariables() {
        assertTrue(hl("plain", "{{a}}", null).isEmpty())
    }

    @Test fun commentsWinOverKeywordsAndUrlsInStringsAreNotComments() {
        val line = """const u = "http://x.io"; // return"""
        val t = hl("javascript", line)
        assertEquals(p.stringLiteral, colorAt(t, line.indexOf("x.io")))
        assertEquals(p.comment, colorAt(t, line.indexOf("return")))
        assertEquals(p.keyword, colorAt(t, 0))
    }

    @Test fun yamlKeysAndHashRequiresSpace() {
        val line = "url: http://a#b  # real comment"
        val t = hl("yaml", line)
        assertEquals(p.property, colorAt(t, 0))
        assertEquals(p.comment, colorAt(t, line.indexOf("real")))
        assertTrue(colorAt(t, line.indexOf("#b")) != p.comment)
    }

    @Test fun xmlTagsAttributesAndValues() {
        val line = """<item id="7" name='x'>"""
        val t = hl("xml", line)
        assertEquals(p.tag, colorAt(t, 1))
        assertEquals(p.attribute, colorAt(t, line.indexOf("id")))
        assertEquals(p.stringLiteral, colorAt(t, line.indexOf("7")))
    }

    @Test fun graphqlVariablesAndDirectives() {
        val line = "query(\$id: ID!) @include(if: true)"
        val t = hl("graphql", line)
        assertEquals(p.keyword, colorAt(t, 0))
        assertEquals(p.valueSymbol, colorAt(t, line.indexOf("\$id")))
        assertEquals(p.functionSymbol, colorAt(t, line.indexOf("@include")))
    }

    @Test fun plainTextIsNotHighlighted() {
        assertTrue(hl("plain", "SELECT 'a' // 12", null).isEmpty())
    }

    @Test fun aliasesNormalize() {
        assertEquals("javascript", LanguageProfiles.normalize("JS"))
        assertEquals("yaml", LanguageProfiles.normalize("language:yml"))
        assertEquals("plain", LanguageProfiles.normalize("klingon"))
    }

    @Test fun tokensNeverOverlap() {
        for (lang in LanguageProfiles.availableIds()) {
            val t = hl(lang, """{{x}} "a" 'b' // c /* d */ <a b="1"> 12 true @x ${'$'}y""")
            t.zipWithNext().forEach { (a, b) -> assertTrue(a.endExclusive <= b.start, "$lang overlap $a $b") }
        }
    }

    @Test fun propertiesKeysAreProperties() {
        val line = "base.url = https://x/{{host}}"
        val t = hl("properties", line)
        assertEquals(p.property, colorAt(t, line.indexOf("base")))
        assertEquals(p.variable, colorAt(t, line.indexOf("host")))
        assertEquals("properties", LanguageProfiles.normalize("dotenv"))
    }

    @Test fun headerNamesAreProperties() {
        val line = "Content-Type: application/json"
        val t = hl("headers", line)
        assertEquals(p.property, colorAt(t, line.indexOf("Content")))
        assertEquals("headers", LanguageProfiles.normalize("http-headers"))
    }
}
