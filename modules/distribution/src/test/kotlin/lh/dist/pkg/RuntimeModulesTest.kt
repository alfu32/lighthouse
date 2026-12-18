package lh.dist.pkg

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/** Run by `:distribution:verifyRuntimeModules` (needs the jdeps output); not part of the plain `test`. */
class RuntimeModulesTest {
    private fun modules(f: File) = f.readText().lineSequence().map { it.substringBefore('#') }.flatMap { it.split(',', ' ', '\t') }.map { it.trim() }.filter { it.isNotEmpty() }.toSortedSet()

    @Test fun jdepsFindsNoModuleThatTheCheckedInListLacks() {
        val computed = modules(File(System.getProperty("lh.modules.computed") ?: fail("lh.modules.computed not set: run :distribution:verifyRuntimeModules")))
        val expected = modules(File(System.getProperty("lh.modules.expected") ?: fail("lh.modules.expected not set")))
        assertTrue(computed.isNotEmpty(), "jdeps printed no modules")
        val added = computed - expected
        if (added.isNotEmpty()) fail(
            "The fat JAR now needs JDK modules that packaging/runtime-modules.txt does not list: $added.\n" +
                "The packaged runtime (jlink) would lack them and the app would fail at run time with NoClassDefFoundError.\n" +
                "Check that the new dependency really needs them, add them to packaging/runtime-modules.txt (the file records what jdeps reports), and re-run.",
        )
        val gone = expected - computed
        if (gone.isNotEmpty()) println("note: packaging/runtime-modules.txt lists modules jdeps no longer reports: $gone (harmless; trim the file when convenient)")
    }
}
