package lh.codegen

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** What writing a generated project did to the output directory. Paths are relative, sorted. */
data class WriteSummary(
    /** Created or changed. */
    val written: List<String>,
    val unchanged: List<String>,
    /** Protected regions whose user content was carried over. */
    val keptRegions: Int,
    /** One line per protected region of an existing file that the new output no longer has (its content is kept at the end of the file). */
    val orphans: List<String>,
)

object ProjectWriter {
    /** [FileTree.writeTo] plus an account of what happened (the CLI and the desktop dialog print it). */
    fun write(tree: FileTree, out: Path): WriteSummary {
        val root = out.toAbsolutePath().normalize()
        val before = HashMap<String, String?>()
        var kept = 0
        for (f in tree.files) {
            val p = root.resolve(f.path)
            val old = if (Files.isRegularFile(p)) Files.readString(p, StandardCharsets.UTF_8) else null
            before[f.path] = old
            if (old != null) {
                val generated = ProtectedRegions.parse(f.content).keys
                kept += ProtectedRegions.parse(old).keys.count { it in generated }
            }
        }
        val orphans = tree.writeTo(root)
        val written = ArrayList<String>(); val unchanged = ArrayList<String>()
        for (f in tree.files) {
            val now = Files.readString(root.resolve(f.path), StandardCharsets.UTF_8)
            if (before[f.path] == now) unchanged += f.path else written += f.path
        }
        return WriteSummary(written.sorted(), unchanged.sorted(), kept, orphans)
    }
}
