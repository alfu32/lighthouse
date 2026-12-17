package lh.editor

import kotlin.test.Test
import kotlin.test.assertEquals

class CompletionMergeTest {
    private fun c(label: String, detail: String = "", insert: String = label) = Completion(label, insertText = insert, detail = detail)

    @Test fun rankingExample() {
        val merged = CompletionMerge.merge("te", listOf(c("mytest"), c("tenant")), listOf(c("test.helper"), c("lh.test"))).map { it.label }
        assertEquals(listOf("tenant", "test.helper", "mytest", "lh.test"), merged)
    }

    @Test fun anEmptyPrefixKeepsSourceOrder() {
        assertEquals(listOf("b", "a", "z", "y"), CompletionMerge.merge("", listOf(c("b"), c("a")), listOf(c("z"), c("y"))).map { it.label })
    }

    @Test fun anItemOfferedTwiceIsListedOnceWithTheRicherEntry() {
        val merged = CompletionMerge.merge("co", listOf(c("console.log")), listOf(c("console.log", detail = "write to the console"), c("const")))
        assertEquals(listOf("console.log", "const"), merged.map { it.label })
        assertEquals("write to the console", merged.first().detail)
    }

    @Test fun limitAndNoSources() {
        assertEquals(2, CompletionMerge.merge("", (1..10).map { c("x$it") }, limit = 2).size)
        assertEquals(emptyList(), CompletionMerge.merge("a"))
    }
}
