package lh.editor

import kotlin.test.Test
import kotlin.test.assertEquals

class CompletionFilterTest {
    private val items = listOf("Content-Type", "Accept", "Authorization", "Cache-Control", "X-Content-Type-Options").map { Completion(it) }

    @Test fun prefixBeforeSubstring() {
        assertEquals(listOf("Content-Type", "X-Content-Type-Options"), CompletionFilter.filter(items, "content").map { it.label })
    }

    @Test fun emptyPrefixKeepsOrderAndLimit() {
        assertEquals(listOf("Content-Type", "Accept"), CompletionFilter.filter(items, "", limit = 2).map { it.label })
    }

    @Test fun exactMatchIsDropped() {
        assertEquals(emptyList(), CompletionFilter.filter(listOf(Completion("Accept")), "Accept"))
    }

    @Test fun caseInsensitive() {
        assertEquals(listOf("Authorization"), CompletionFilter.filter(items, "AUTH").map { it.label })
    }
}
