package lh.importers

import lh.model.KeyValue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UrlTest {
    @Test fun `splits query and fragment`() {
        val p = splitUrlQuery("https://a.com/x?a=1&b=&c#frag")
        assertEquals("https://a.com/x", p.base)
        assertEquals(listOf(KeyValue("a", "1"), KeyValue("b", ""), KeyValue("c", "")), p.query)
        assertEquals("frag", p.fragment)
    }

    @Test fun `ignores question marks inside variables`() {
        val p = splitUrlQuery("{{base?x}}/p?y=1")
        assertEquals("{{base?x}}/p", p.base)
        assertEquals(listOf(KeyValue("y", "1")), p.query)
    }

    @Test fun `no query`() {
        assertEquals(UrlParts("http://h", emptyList(), null), splitUrlQuery("http://h"))
    }

    @Test fun `join keeps only enabled`() {
        assertEquals("u?a=1", joinUrlQuery("u", listOf(KeyValue("a", "1"), KeyValue("b", "2", enabled = false))))
    }
}

class TokenizerTest {
    private fun words(s: String) = ShellTokenizer.tokenize(s).commands.single().map { it.text }

    @Test fun `single and double quotes`() {
        assertEquals(listOf("curl", "-H", "A: b c", "x\"y", "it's"), words("""curl -H 'A: b c' "x\"y" "it's""""))
    }

    @Test fun `single quote escape idiom`() {
        assertEquals(listOf("a'b"), words("""'a'\''b'"""))
    }

    @Test fun `line continuation and comment`() {
        assertEquals(listOf("curl", "-X", "POST", "url"), words("curl -X \\\n POST \\\n url # trailing comment"))
    }

    @Test fun `ansi c quoting`() {
        assertEquals(listOf("a\nb\tc'd"), words("""$'a\nb\tc\'d'"""))
    }

    @Test fun `shell variables become template variables`() {
        val d = '$'
        val r = ShellTokenizer.tokenize("curl \"${d}A/${d}{B}\" '${d}C'")
        assertEquals(listOf("curl", "{{A}}/{{B}}", "\$C"), r.commands.single().map { it.text })
        assertEquals(setOf("A", "B"), r.varsMapped)
    }

    @Test fun `newline separates commands`() {
        assertEquals(2, ShellTokenizer.tokenize("curl a\ncurl b\n").commands.size)
    }
}

class BruParserTest {
    @Test fun `parses dict text and list blocks`() {
        val blocks = BruParser.parse(
            """
            meta {
              name: X
              ~off: 1
            }

            body:json {
              {
                "a": 1
              }
            }

            vars:secret [
              a,
              b
            ]
            """.trimIndent(),
        )
        val meta = blocks[0] as BruDict
        assertEquals(listOf(BruEntry("name", "X", true), BruEntry("off", "1", false)), meta.entries)
        assertEquals("{\n  \"a\": 1\n}", (blocks[1] as BruText).text)
        assertEquals(listOf("a", "b"), (blocks[2] as BruList).items)
    }

    @Test fun `values may contain colons and multiline triple quotes`() {
        val blocks = BruParser.parse("headers {\n  Host: a:80\n  Big: '''\n    l1\n      l2\n  '''\n}\n")
        val e = (blocks.single() as BruDict).entries
        assertEquals("a:80", e[0].value)
        assertEquals("l1\n  l2", e[1].value)
    }

    @Test fun `unclosed block is an error with a line number`() {
        val ex = assertFailsWith<BruParseException> { BruParser.parse("meta {\n  name: x\n") }
        assertEquals(1, ex.line)
    }

    @Test fun `text outside blocks is an error`() {
        assertFailsWith<BruParseException> { BruParser.parse("garbage\n") }
    }
}

class DetectionTest {
    @Test fun `curl detection`() {
        assertTrue(CurlImporter.supportsText("  # c\ncurl http://x"))
        assertTrue(!CurlImporter.supportsText("echo curl"))
    }

    @Test fun `invalid json yields an error not an exception`() {
        val r = PostmanCollectionImporter.importText("{not json", "bad.json")
        assertTrue(r.hasErrors)
        assertNull(r.collection)
    }

    @Test fun `postman v1 is rejected clearly`() {
        val r = PostmanCollectionImporter.importText("""{"id":"x","name":"old","requests":[]}""", "v1.json")
        assertTrue(r.diagnostics.any { it.severity == Severity.ERROR && it.message.contains("v1") })
    }
}
