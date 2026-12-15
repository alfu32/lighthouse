package lh.sse

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SseFilterAssertionsTest {
    private val evs = listOf(
        SseEvent(1, "message", "hello world", "1", 10),
        SseEvent(2, "update", "price=10", "2", 50),
        SseEvent(3, "update", "price=12", "3", 120),
        SseEvent(4, "error", "boom", null, 300),
    )

    @Test fun filterByTypeSet() {
        assertEquals(listOf(2L, 3L), SseFilter(types = setOf("update")).apply(evs).map { it.seq })
        assertEquals(listOf(1L, 4L), SseFilter(types = setOf("message", "error")).apply(evs).map { it.seq })
    }

    @Test fun filterByRegexesAndNegate() {
        assertEquals(listOf(3L), SseFilter(dataRegex = Regex("price=1[1-9]")).apply(evs).map { it.seq })
        assertEquals(listOf(2L, 3L), SseFilter(typeRegex = Regex("^upd")).apply(evs).map { it.seq })
        assertEquals(listOf(1L, 4L), SseFilter(typeRegex = Regex("^upd"), negate = true).apply(evs).map { it.seq })
        assertEquals(listOf(4L), SseFilter(dataContains = "BOOM").apply(evs).map { it.seq })     // case-insensitive default
        assertEquals(emptyList<Long>(), SseFilter(dataContains = "BOOM", ignoreCase = false).apply(evs).map { it.seq })
        assertEquals(listOf(2L), SseFilter(idRegex = Regex("^2$")).apply(evs).map { it.seq })
    }

    @Test fun allMatchesEverything() {
        assertEquals(evs, SseFilter.ALL.apply(evs))
    }

    @Test fun parseFilterBox() {
        val f = SseFilter.parse("type:update price")!!
        assertEquals(listOf(2L, 3L), f.apply(evs).map { it.seq })
        assertEquals(listOf(3L), SseFilter.parse("/price=1[12]/")!!.apply(evs).map { it.seq })
        assertEquals(listOf(2L), SseFilter.parse("id:2")!!.apply(evs).map { it.seq })
        assertEquals(listOf(1L, 4L), SseFilter.parse("type:message type:error")!!.apply(evs).map { it.seq })
        assertEquals(evs, SseFilter.parse("   ")!!.apply(evs))
        assertNull(SseFilter.parse("/(unclosed/"))
    }

    @Test fun countAndWindows() {
        assertEquals(2, SseAssertions.count(evs, SseFilter(types = setOf("update"))))
        assertEquals(2, SseAssertions.count(evs, withinMs = 60))
    }

    @Test fun atLeastExactlyNone() {
        assertTrue(SseAssertions.atLeast("a", evs, 2, withinMs = 130).passed)
        assertFalse(SseAssertions.atLeast("a", evs, 4, withinMs = 130).passed)
        assertNotNull(SseAssertions.atLeast("a", evs, 4, withinMs = 130).message)
        assertTrue(SseAssertions.exactly("e", evs, 2, filter = SseFilter(types = setOf("update"))).passed)
        assertFalse(SseAssertions.exactly("e", evs, 3, filter = SseFilter(types = setOf("update"))).passed)
        assertTrue(SseAssertions.none("n", evs, withinMs = 5).passed)
        assertFalse(SseAssertions.none("n", evs, withinMs = 20).passed)
    }

    @Test fun dataAssertions() {
        assertTrue(SseAssertions.dataContains("c", evs, "price=12").passed)
        assertFalse(SseAssertions.dataContains("c", evs, "price=99").passed)
        assertTrue(SseAssertions.dataMatches("m", evs, Regex("^boom$")).passed)
        assertFalse(SseAssertions.dataContains("c", evs, "boom", SseFilter(types = setOf("update"))).passed)
    }

    @Test fun typeOrderAndIds() {
        assertTrue(SseAssertions.typeOrder("o", evs, listOf("message", "update", "error")).passed)
        assertFalse(SseAssertions.typeOrder("o", evs, listOf("error", "message")).passed)
        assertTrue(SseAssertions.idsIncrease("i", evs.take(3)).passed)
        assertFalse(SseAssertions.idsIncrease("i", evs).passed)                    // last has no id
        assertFalse(SseAssertions.idsIncrease("i", listOf(evs[1], evs[0])).passed)
    }
}
