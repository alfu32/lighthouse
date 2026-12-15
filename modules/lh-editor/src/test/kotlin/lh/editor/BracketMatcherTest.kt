package lh.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class BracketMatcherTest {
    private fun src(text: String): LineSource = TextBuffer(TextBuffer.splitLines(text))

    @Test fun forwardAndBackwardAcrossLines() {
        val s = src("{\n  \"a\": [1, 2],\n  \"b\": {}\n}")
        assertEquals(BracketPair(0, 0, 3, 0), BracketMatcher.find(s, 0, 0))
        assertEquals(BracketPair(0, 0, 3, 0), BracketMatcher.find(s, 3, 1)) // caret just after '}'
        assertEquals(BracketPair(1, 7, 1, 12), BracketMatcher.find(s, 1, 7))
    }

    @Test fun nestingAndMixedTypes() {
        val s = src("f(a[1], (b))")
        assertEquals(BracketPair(0, 1, 0, 11), BracketMatcher.find(s, 0, 1))
        assertEquals(BracketPair(0, 8, 0, 10), BracketMatcher.find(s, 0, 10))
    }

    @Test fun unmatchedOrNotOnBracket() {
        assertNull(BracketMatcher.find(src("(("), 0, 0))
        assertNull(BracketMatcher.find(src("abc"), 0, 1))
    }

    @Test fun scanLimitProtectsHugeLines() {
        val s = src("(" + "x".repeat(200_000) + ")")
        assertNull(BracketMatcher.find(s, 0, 0, maxScan = 1000))
        assertEquals(BracketPair(0, 0, 0, 200_001), BracketMatcher.find(s, 0, 0, maxScan = 300_000))
    }
}
