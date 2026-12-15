package lh.codegen

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** External tools used by the optional verification tests (`-Plh.codegen.verify=true`). Everything is skipped when a tool is missing. */
object Tools {
    val verify: Boolean get() = System.getProperty("lh.codegen.verify") == "true"

    private val windows = System.getProperty("os.name").lowercase().contains("win")

    fun find(vararg names: String): String? {
        val dirs = (System.getenv("PATH") ?: "").split(java.io.File.pathSeparator).filter { it.isNotBlank() }
        for (n in names) for (d in dirs) for (ext in if (windows) listOf(".exe", ".cmd", ".bat", "") else listOf("")) {
            val f = Path.of(d).resolve(n + ext)
            if (Files.isRegularFile(f) && Files.isExecutable(f)) return f.toString()
        }
        return null
    }

    class Result(val code: Int, val output: String) { val ok get() = code == 0 }

    fun run(dir: Path, vararg cmd: String, timeoutSec: Long = 90, env: Map<String, String> = emptyMap()): Result {
        val pb = ProcessBuilder(*cmd).directory(dir.toFile()).redirectErrorStream(true)
        pb.environment().putAll(env)
        val p = pb.start()
        val out = StringBuilder()
        val reader = Thread { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } }.also { it.isDaemon = true; it.start() }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroyForcibly(); reader.join(2000); return Result(-1, "timeout after ${timeoutSec}s\n$out") }
        reader.join(5000)
        return Result(p.exitValue(), out.toString())
    }

    /**
     * Deletes a directory tree without following symlinks (`File.deleteRecursively` does follow them, which would empty
     * the target of a `node_modules` link).
     */
    fun deleteTree(dir: Path) {
        if (!Files.exists(dir, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
        Files.walkFileTree(dir, object : java.nio.file.SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
                Files.delete(file); return java.nio.file.FileVisitResult.CONTINUE
            }
            override fun postVisitDirectory(d: Path, exc: java.io.IOException?): java.nio.file.FileVisitResult {
                Files.delete(d); return java.nio.file.FileVisitResult.CONTINUE
            }
        })
    }

    /** `python3 -c "import mod"` works. */
    fun pythonWith(vararg modules: String): String? {
        val py = System.getenv("LH_VERIFY_PYTHON") ?: find("python3", "python") ?: return null
        val tmp = Files.createTempDirectory("lh-py")
        return try { if (run(tmp, py, "-c", modules.joinToString(";") { "import $it" }).ok) py else null } finally { deleteTree(tmp) }
    }
}
