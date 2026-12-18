package lh.script

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ConsoleLineTest {
    @Test fun `format and parse round trip for every level`() {
        val log = ConsoleLine.parse(ConsoleLine.format("post-response", "request", "hello"))!!
        assertEquals(listOf("post-response", "request", "log", "hello"), listOf(log.phase, log.origin, log.level, log.message))
        val warn = ConsoleLine.parse(ConsoleLine.format("pre-request", "api/users", "[warn] careful (really)"))!!
        assertEquals(listOf("pre-request", "api/users", "warn", "careful (really)"), listOf(warn.phase, warn.origin, warn.level, warn.message))
        assertEquals("error", ConsoleLine.parse(ConsoleLine.format("tests", "collection", "[error] x"))!!.level)
    }

    @Test fun `display marks level and source and indents continuation lines`() {
        assertEquals("console.warn [tests · collection] a\n    b", ConsoleLine.display(ConsoleLine.format("tests", "collection", "[warn] a\nb"), "    "))
        assertEquals("console.log [pre-request · request] x", ConsoleLine.display("pre-request (request) x"))
    }

    @Test fun `other log text is not a script line`() {
        assertNull(ConsoleLine.parse("redirect: 302 a -> b")); assertNull(ConsoleLine.display("scripts skipped: collection is not trusted"))
        assertNull(ConsoleLine.parse("folder/request scope changes are not persisted"))
    }
}
