package lh.report

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TapGitHubReporterTest {
    private val report = RunReport(
        "Demo", 0,
        listOf(
            ItemResult("List", folder = "pets", status = 200, tests = listOf(TestCase("status is 200", true), TestCase("has # items", false, "expected 3\nbut was 2"))),
            ItemResult("Ping", status = 204),
            ItemResult("Broken", folder = "store", error = "connect refused: 127.0.0.1:1"),
            ItemResult("List", folder = "pets", iteration = 2, status = 200, tests = listOf(TestCase("status is 200", true))),
        ),
    )

    @Test fun tapHasOnePointPerAssertionAndAPlanThatMatches() {
        val tap = TapReporter().render(report)
        val lines = tap.lines()
        assertEquals("TAP version 13", lines[0])
        assertEquals("1..5", lines[1])
        assertEquals("ok 1 - [iteration 1] pets / List: status is 200", lines[2])
        assertEquals("not ok 2 - [iteration 1] pets / List: has \\# items", lines[3])
        assertEquals("  ---", lines[4])
        assertEquals("  message: \"expected 3\\nbut was 2\"", lines[5])
        assertEquals("  ...", lines[6])
        assertEquals("ok 3 - [iteration 1] Ping (204)", lines[7])
        assertEquals("not ok 4 - [iteration 1] store / Broken: request", lines[8])
        assertTrue(lines.any { it == "ok 5 - [iteration 2] pets / List: status is 200" }, tap)
        assertTrue(tap.endsWith("# Demo: failed\n"))
        assertEquals(5, lines.count { it.startsWith("ok ") || it.startsWith("not ok ") })
    }

    @Test fun tapOfAPassingRunWithoutIterationsHasNoIterationPrefix() {
        val tap = TapReporter().render(RunReport("Ok", 0, listOf(ItemResult("A", status = 200, tests = listOf(TestCase("t", true))))))
        assertEquals("TAP version 13\n1..1\nok 1 - A: t\n# Ok: passed\n", tap)
    }

    @Test fun tapOfAnEmptyRunIsAValidEmptyPlan() {
        assertEquals("TAP version 13\n1..0\n# Empty: passed\n", TapReporter().render(RunReport("Empty", 0, emptyList())))
    }

    @Test fun githubEmitsOneErrorPerFailureWithEscapedData() {
        val out = GitHubReporter().render(report).lines().filter { it.isNotEmpty() }
        assertEquals(3, out.size, out.joinToString("\n"))
        assertEquals("::error title=pets / List%3A has # items::expected 3%0Abut was 2", out[0])
        assertEquals("::error title=store / Broken%3A request failed::connect refused: 127.0.0.1:1", out[1])
        assertTrue(out[2].startsWith("::error title=Lighthouse::Demo: 4 request(s), 2/3 assertion(s) passed, 1 request error(s)"), out[2])
    }

    @Test fun githubOfAPassingRunIsASingleNotice() {
        val out = GitHubReporter().render(RunReport("Ok 100%", 0, listOf(ItemResult("A", status = 200, tests = listOf(TestCase("t", true))))))
        assertEquals("::notice title=Lighthouse::Ok 100%25: 1 request(s), 1/1 assertion(s) passed, 0 request error(s), 0 ms\n", out)
    }
}
