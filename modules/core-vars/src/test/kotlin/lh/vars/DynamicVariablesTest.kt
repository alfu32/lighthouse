package lh.vars

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.*

class DynamicVariablesTest {
    @Test fun seededRunsAreReproducible() {
        val a = DynamicVariables(seed = 42)
        val b = DynamicVariables(seed = 42)
        for (n in a.names()) if (n != "\$timestamp" && n != "\$isoTimestamp" && !n.startsWith("\$randomDate")) {
            assertEquals(a.value(n), b.value(n), n)
        }
    }

    @Test fun timestampsUseInjectedClock() {
        val clock = Clock.fixed(Instant.parse("2026-01-02T03:04:05Z"), ZoneOffset.UTC)
        val d = DynamicVariables(seed = 1, clock = clock)
        assertEquals("1767323045", d.value("\$timestamp"))
        assertEquals("2026-01-02T03:04:05Z", d.value("\$isoTimestamp"))
    }

    @Test fun everyGeneratorProducesNonEmptyOutput() {
        val d = DynamicVariables(seed = 3)
        for (n in d.names()) assertTrue(!d.value(n).isNullOrEmpty(), n)
        assertNull(d.value("\$unknown"))
        assertTrue(d.names().containsAll(listOf("\$guid", "\$timestamp", "\$randomInt", "\$randomEmail", "\$randomIP")))
    }

    @Test fun shapes() {
        val d = DynamicVariables(seed = 9)
        assertTrue(Regex("[^@]+@example\\.com").matches(d.value("\$randomEmail")!!))
        assertTrue(Regex("(\\d{1,3}\\.){3}\\d{1,3}").matches(d.value("\$randomIP")!!))
        assertTrue(d.value("\$randomBoolean")!! in listOf("true", "false"))
        assertTrue(Regex("#[0-9a-f]{6}").matches(d.value("\$randomHexColor")!!))
    }
}
