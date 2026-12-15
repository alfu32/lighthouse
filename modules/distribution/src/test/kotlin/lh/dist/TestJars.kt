package lh.dist

import lh.nativebridge.PlatformKey
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** The jars under test, handed over by the Gradle `verifyFatJars` / `smokeTestFatJar` tasks. */
object TestJars {
    val jars: List<Path> = System.getProperty("lh.smoke.jars", "").split(File.pathSeparator).filter { it.isNotBlank() }.map { Path.of(it) }
    val version: String = System.getProperty("lh.smoke.version", "0.1.0-dev")
    /** True when the build was given real QuickJS natives (-Plh.quickjs.zip, as in CI): a jar without them is a failure, not a skip. */
    val requireNatives: Boolean = System.getProperty("lh.smoke.requireNatives") == "true"
    val host: PlatformKey = PlatformKey.current()

    fun flavor(jar: Path): String = ZipFile(jar.toFile()).use { it.manifestAttribute("Lighthouse-Flavor") ?: "?" }

    fun hasHostNative(jar: Path): Boolean = ZipFile(jar.toFile()).use { z ->
        z.getEntry("native/$host/${host.libraryFileName("qjs")}") != null
    }

    fun ZipFile.manifestAttribute(name: String): String? =
        getInputStream(getEntry("META-INF/MANIFEST.MF")).use { java.util.jar.Manifest(it).mainAttributes.getValue(name) }
}

class ProcessResult(val code: Int, val output: String, val millis: Long) { val text get() = "exit=$code (${millis} ms)\n$output" }

/** Runs `java -jar <jar> args` with the JDK of this test JVM: our own jar through the JDK launcher, nothing else is ever spawned. */
fun runJar(jar: Path, cacheDir: Path, vararg args: String, extraJvm: List<String> = emptyList(), timeoutSeconds: Long = 180): ProcessResult {
    val javaExe = Path.of(System.getProperty("java.home"), "bin", if (System.getProperty("os.name").lowercase().startsWith("windows")) "java.exe" else "java")
    val cmd = buildList {
        add(javaExe.toString())
        add("-Dlh.native.dir=$cacheDir")
        add("-Djava.awt.headless=true")   // a CI runner may have a display: never open a window from a test
        addAll(extraJvm)
        add("-jar"); add(jar.toString()); addAll(args)
    }
    val started = System.nanoTime()
    val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
    p.outputStream.close()
    val out = CompletableFuture.supplyAsync { p.inputStream.readBytes().toString(Charsets.UTF_8) }
    if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
        p.destroyForcibly()
        error("timed out after ${timeoutSeconds}s: ${cmd.joinToString(" ")}\n${out.getNow("")}")
    }
    return ProcessResult(p.exitValue(), out.get(10, TimeUnit.SECONDS), (System.nanoTime() - started) / 1_000_000)
}

fun tempDir(prefix: String): Path = Files.createTempDirectory(prefix)
