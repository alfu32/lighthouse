package lh.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextSearchTest {
    private fun src(vararg l: String): LineSource = TextBuffer(l.toList())
    private fun q(text: String, regex: Boolean = false, cs: Boolean = false, ww: Boolean = false) =
        TextSearch.compile(FindQuery(text, regex, cs, ww))!!

    @Test fun plainCaseInsensitiveAndSensitive() {
        val s = src("Foo foo FOO", "bar")
        assertEquals(3, TextSearch.count(s, q("foo")))
        assertEquals(1, TextSearch.count(s, q("foo", cs = true)))
    }

    @Test fun wholeWord() {
        val s = src("cat concat cat_x cat")
        assertEquals(listOf(0, 17), TextSearch.findAll(s, q("cat", ww = true)).map { it.start })
    }

    @Test fun regexGroupsInReplacement() {
        val s = src("id=12, id=7", "none")
        val edits = TextSearch.replaceAll(s, q("id=(\\d+)", regex = true), "ID[$1]")
        assertEquals(listOf(LineEdit(0, "ID[12], ID[7]")), edits)
    }

    @Test fun plainReplacementIsLiteral() {
        val edits = TextSearch.replaceAll(src("a.b a.b"), q("a.b"), "$1\\x")
        assertEquals("\$1\\x \$1\\x", edits.single().text)
    }

    @Test fun invalidRegex() {
        val query = FindQuery("(", regex = true)
        assertNull(TextSearch.compile(query))
        assertNotNull(TextSearch.validate(query))
        assertNull(TextSearch.compile(FindQuery("")))
    }

    @Test fun nextAndPreviousWrap() {
        val s = src("x a", "a", "b a x")
        val c = q("a", cs = true)
        assertEquals(FindMatch(0, 2, 3), TextSearch.next(s, c, 0, 0))
        assertEquals(FindMatch(1, 0, 1), TextSearch.next(s, c, 0, 3))
        assertEquals(FindMatch(2, 2, 3), TextSearch.next(s, c, 1, 1))
        assertEquals(FindMatch(0, 2, 3), TextSearch.next(s, c, 2, 3)) // wraps
        assertNull(TextSearch.next(s, c, 2, 3, wrap = false))
        assertEquals(FindMatch(1, 0, 1), TextSearch.previous(s, c, 2, 2))
        assertEquals(FindMatch(2, 2, 3), TextSearch.previous(s, c, 0, 0))   // wraps
    }

    @Test fun matchesNeverSpanLinesAndSkipEmpty() {
        val s = src("ab", "cd")
        assertEquals(0, TextSearch.count(s, q("b\\ncd", regex = true)))
        assertEquals(2, TextSearch.count(s, q("\\w*", regex = true)))  // empty matches ignored
    }

    @Test fun twentyMegabytesScansQuickly() {
        val lines = List(200_000) { "    { \"id\": $it, \"name\": \"item-$it\", \"ok\": true }," }
        val b = TextBuffer(lines)
        val t0 = System.nanoTime()
        val n = TextSearch.count(b, q("item-199999", cs = true))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals(1, n)
        assertTrue(ms < 2000, "plain scan took $ms ms")
    }
}
