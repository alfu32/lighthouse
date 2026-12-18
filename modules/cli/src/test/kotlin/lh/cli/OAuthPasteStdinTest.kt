package lh.cli

import kotlinx.coroutines.runBlocking
import lh.auth.OAuthException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** `lh run --oauth-callback-url -`: the redirected URL comes from standard input, after the prompt. */
class OAuthPasteStdinTest {
    private val original = System.`in`
    @AfterTest fun restore() = System.setIn(original)

    @Test fun `reads the redirected URL from standard input and prompts on the error stream`() {
        System.setIn(ByteArrayInputStream("http://127.0.0.1:8765/callback?code=c&state=s\nignored\n".toByteArray()))
        val err = ByteArrayOutputStream()
        val got = runBlocking { pasteFromStdin(PrintStream(err, true)) }
        assertEquals("http://127.0.0.1:8765/callback?code=c&state=s", got)
        assertTrue("paste the address" in err.toString(), err.toString())
    }

    @Test fun `an empty standard input is an error and not an endless wait`() {
        System.setIn(ByteArrayInputStream(ByteArray(0)))
        assertEquals("no_callback", assertFailsWith<OAuthException> { runBlocking { pasteFromStdin(PrintStream(ByteArrayOutputStream())) } }.error)
    }
}
