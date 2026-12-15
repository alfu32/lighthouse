package lh.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Keeps `docs/cli.md` in sync with the commands: regenerate with `./gradlew :cli:generateCliDocs`. */
class CliDocsTest {
    @Test fun cliReferenceIsUpToDate() {
        val file = Path.of(System.getProperty("lh.docs.cli") ?: error("lh.docs.cli not set"))
        assertTrue(Files.isRegularFile(file), "$file is missing; run ./gradlew :cli:generateCliDocs")
        val committed = Files.readString(file).replace("\r\n", "\n")
        assertEquals(committed, CliDocs.render(), "docs/cli.md is stale; run ./gradlew :cli:generateCliDocs")
    }

    @Test fun referenceCoversEveryCommandAndIsDeterministic() {
        val a = CliDocs.render()
        assertEquals(a, CliDocs.render())
        for (h in listOf("## `lh`", "## `lh run`", "## `lh gen snippet`", "## `lh gen client`", "## `lh mock idp`", "## `lh mock run`", "## `lh mock generate`", "## `lh import`"))
            assertTrue(h in a, "missing section $h")
        assertTrue("--with-idp" in a && "--parallel" in a && "--from-examples" in a && "--tls" in a, "new options must be documented")
        assertTrue('\u001B' !in a, "no ANSI escapes in the reference")
    }
}
