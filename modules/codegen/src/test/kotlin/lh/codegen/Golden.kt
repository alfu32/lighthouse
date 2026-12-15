package lh.codegen

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Golden-file comparison. Update the files with `gradle :codegen:test -Plh.codegen.update=true` and review the diff.
 * Files are compared with LF line endings, so Windows checkouts (autocrlf) do not break them.
 */
object Golden {
    private val update = System.getProperty("lh.codegen.update") == "true"
    private val dir: Path = Path.of(System.getProperty("lh.codegen.goldenDir") ?: "src/test/resources/golden")

    fun check(name: String, actual: String) {
        val file = dir.resolve(name)
        if (update) {
            Files.createDirectories(file.parent)
            Files.write(file, actual.toByteArray(Charsets.UTF_8))
            return
        }
        assertTrue(Files.isRegularFile(file), "missing golden file $name (create it with -Plh.codegen.update=true)")
        val expected = Files.readString(file, Charsets.UTF_8).replace("\r\n", "\n")
        if (expected != actual) {
            val e = expected.split("\n"); val a = actual.split("\n")
            val i = (0 until maxOf(e.size, a.size)).first { e.getOrNull(it) != a.getOrNull(it) }
            assertEquals(expected, actual, "golden $name differs at line ${i + 1}: expected <${e.getOrNull(i)}> but was <${a.getOrNull(i)}>")
        }
    }

    /** All files of a tree in one snapshot (path headers keep the diff readable). */
    fun snapshot(tree: FileTree): String = tree.files.joinToString("") { "=== ${it.path} ===\n${it.content}" }
}
