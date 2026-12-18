package lh.dist.pkg

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs OUR OWN packaged launchers (jpackage app image): `:distribution:smokeTestAppImage`. */
class AppImageSmokeTest {
    private val dir = File(System.getProperty("lh.appimage.dir") ?: error("lh.appimage.dir not set"))
    private val windows = System.getProperty("lh.appimage.windows") == "true"
    private val version = System.getProperty("lh.smoke.version", "0.1.0-dev")
    private val lh = if (windows) File(dir, "lh.exe") else File(dir, "bin/lh")
    private val gui = if (windows) File(dir, "lighthouse.exe") else File(dir, "bin/lighthouse")

    private fun run(cmd: List<String>, seconds: Long = 120): Pair<Int, String> {
        val cache = Files.createTempDirectory("lh-appimage-cache")
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["LH_NATIVE_DIR"] = cache.toString()
        pb.environment().remove("JAVA_TOOL_OPTIONS")
        val p = pb.start(); p.outputStream.close()
        val out = CompletableFuture.supplyAsync { p.inputStream.readBytes().toString(Charsets.UTF_8) }
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) { p.destroyForcibly(); error("timed out: $cmd\n${out.getNow("")}") }
        return p.exitValue() to out.get(10, TimeUnit.SECONDS)
    }

    @Test fun layoutHasBothLaunchersAndABundledRuntime() {
        assertTrue(lh.isFile && gui.isFile, "launchers missing in $dir")
        assertTrue(File(dir, if (windows) "runtime/bin/java.exe" else "lib/runtime/bin/java").isFile, "bundled runtime missing")
        val jars = File(dir, if (windows) "app" else "lib/app").listFiles { f -> f.name.endsWith(".jar") }.orEmpty()
        assertEquals(1, jars.size, "exactly the platform jar: ${jars.toList()}")
        assertTrue(!jars[0].name.endsWith("-all.jar"), "the universal jar must not be packaged")
    }

    @Test fun lhVersionAndDoctor() {
        val (code, out) = run(listOf(lh.path, "version"))
        assertEquals(0, code, out); assertEquals("lh $version", out.trim())
        val (dcode, doctor) = run(listOf(lh.path, "doctor"))
        assertEquals(0, dcode, doctor)
        assertTrue("libqjs" in doctor, doctor)
    }

    @Test fun lhWithoutArgumentsPrintsHelpAndNeverOpensTheDesktop() {
        val (code, out) = run(listOf(lh.path), seconds = 60)   // would hang for 60 s and fail if a window opened and stayed
        assertTrue(code == 0 || code == 2, "exit $code\n$out")
        assertTrue("run" in out && "doctor" in out, out)
    }

    @Test fun desktopLauncherStaysUpForAFewSeconds() {
        val display = System.getenv("DISPLAY")
        val xvfb = System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "xvfb-run") }.firstOrNull { it.canExecute() }
        val cmd = when {
            windows -> listOf(gui.path)                         // a runner has a desktop session
            !display.isNullOrBlank() -> listOf(gui.path)
            xvfb != null -> listOf(xvfb.path, "-a", gui.path)
            else -> { println("skipped: no DISPLAY and no xvfb-run"); return }
        }
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["LH_NATIVE_DIR"] = Files.createTempDirectory("lh-gui-cache").toString()
        pb.environment()["HOME"] = Files.createTempDirectory("lh-gui-home").toString()   // never touch the real ~/.lighthouse
        pb.environment()["USERPROFILE"] = pb.environment()["HOME"]!!
        val p = pb.start(); p.outputStream.close()
        val out = CompletableFuture.supplyAsync { p.inputStream.readBytes().toString(Charsets.UTF_8) }
        try {
            val exited = p.waitFor(8, TimeUnit.SECONDS)
            if (exited) kotlin.test.fail("the desktop launcher exited early with ${p.exitValue()}\n${out.getNow("")}")
        } finally {
            p.descendants().forEach { it.destroyForcibly() }
            p.destroyForcibly()
        }
    }
}
