package lh.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class WordNavTest {
    private fun src(vararg l: String) = TextBuffer(l.toList())
    private fun right(text: String, col: Int, end: Boolean = false) = WordNav.right(src(text), 0, col, end).column
    private fun left(text: String, col: Int) = WordNav.left(src(text), 0, col).column

    @Test fun identifierRunsPunctuationRunsAndWhitespace() {
        val t = "foo.bar(baz_1, 2)"
        assertEquals(3, right(t, 0))
        assertEquals(4, right(t, 3))
        assertEquals(7, right(t, 4))
        assertEquals(8, right(t, 7))
        assertEquals(13, right(t, 8))
        assertEquals(15, right(t, 13)) // "," then the blank after it
        assertEquals(0, left(t, 3))
        assertEquals(4, left(t, 7))
        assertEquals(3, left(t, 4))
        assertEquals(8, left(t, 13))
        assertEquals(13, left(t, 15))
    }

    @Test fun whitespaceAndTabsAreSkippedWithTheFollowingWord() {
        val t = "foo \t bar"
        assertEquals(6, right(t, 3))
        assertEquals(6, right(t, 4))
        assertEquals(6, left(t, 9))
        assertEquals(0, left(t, 6))
        assertEquals(0, left("  \t foo", 4))
    }

    @Test fun macEndOfWordVariant() {
        assertEquals(3, right("foo bar", 0, end = true))
        assertEquals(7, right("foo bar", 3, end = true))
        assertEquals(6, right("   foo", 0, end = true))
    }

    @Test fun crossesLinesOnlyFromTheirBoundaries() {
        val s = src("foo", "", "bar")
        assertEquals(LineCol(1, 0), WordNav.right(s, 0, 3))
        assertEquals(LineCol(2, 0), WordNav.right(s, 1, 0))
        assertEquals(LineCol(2, 3), WordNav.right(s, 2, 0))
        assertEquals(LineCol(2, 3), WordNav.right(s, 2, 3))
        assertEquals(LineCol(1, 0), WordNav.left(s, 2, 0))
        assertEquals(LineCol(0, 3), WordNav.left(s, 1, 0))
        assertEquals(LineCol(0, 0), WordNav.left(s, 0, 0))
        assertEquals(LineCol(0, 0), WordNav.left(s, 0, 2))
    }

    @Test fun unicodeLettersDigitsAndCombiningMarksFormOneWord() {
        val t = "héllo wörld 日本語 x́y"
        assertEquals(6, right(t, 0))
        assertEquals(12, right(t, 6))
        assertEquals(16, right(t, 12))
        assertEquals(19, right(t, 16))
        assertEquals(6, left(t, 12))
        assertEquals(16, left(t, 19))
    }

    @Test fun surrogatePairsAreWordCharacters() {
        val t = "a 𝒜𝒝 b"
        assertEquals(2, right(t, 0))
        assertEquals(7, right(t, 2))
        assertEquals(2, left(t, 6))
    }

    @Test fun runAtPicksTheRunUnderTheCaret() {
        assertEquals(0 until 3, WordNav.runAt("foo bar", 1))
        assertEquals(0 until 3, WordNav.runAt("foo bar", 3))   // just after a word: the word
        assertEquals(3 until 5, WordNav.runAt("foo  bar", 4))  // blanks
        assertEquals(3 until 5, WordNav.runAt("foo.. bar", 4)) // punctuation run
        assertEquals(4 until 7, WordNav.runAt("foo bar", 7))   // at the line end: the last run
        assertNull(WordNav.runAt("", 0))
    }
}
