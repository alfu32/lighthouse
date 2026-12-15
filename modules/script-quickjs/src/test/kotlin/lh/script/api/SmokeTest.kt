package lh.script.api

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SmokeTest {
    @BeforeAll fun natives() = Fixtures.requireNatives()

    @Test fun bootstrapRunsAndReportsATest() {
        val o = Fixtures.run("lh.test('status is 200', () => lh.expect(lh.response.code).to.equal(200));")
        assertTrue(o.ok, "error=${o.error} console=${o.console}")
        assertEquals(listOf("status is 200"), o.tests.map { it.name })
        assertTrue(o.tests.single().passed)
    }
}
