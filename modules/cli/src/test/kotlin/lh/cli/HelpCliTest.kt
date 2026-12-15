package lh.cli

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `--help` is a normal exit, not an error (it used to print "error: null" and exit 2). */
class HelpCliTest {
    @Test fun rootHelpListsTheCommandsAndExitsZero() {
        val r = captureCli("--help")
        assertEquals(0, r.code, r.all)
        assertTrue("Usage: lh" in r.out && "run" in r.out && "doctor" in r.out && "import" in r.out, r.all)
        assertFalse("error" in r.err.lowercase(), r.all)
    }

    @Test fun subcommandHelpExitsZero() {
        val r = captureCli("run", "--help")
        assertEquals(0, r.code, r.all)
        assertTrue("Usage: lh run" in r.out, r.all)
    }

    @Test fun bareInvocationShowsHelpButIsAUsageError() {
        val r = captureCli()
        assertEquals(ExitCodes.RUNTIME_OR_USAGE, r.code, r.all)
        assertTrue("Usage: lh" in r.err, r.all)
    }
}
