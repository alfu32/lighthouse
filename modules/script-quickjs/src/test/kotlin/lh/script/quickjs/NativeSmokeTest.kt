package lh.script.quickjs

import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Runs every [NativeSmoke] scenario in its own JVM so a native crash (e.g. 0xC0000005) is attributed
 * to one scenario instead of killing the Gradle test executor. Always on for Windows; elsewhere opt in
 * with -Psmoke=true. hs_err_*.log and progress logs land in build/smoke (uploaded by CI).
 */
class NativeSmokeTest {
    private val windows = System.getProperty("os.name").lowercase().startsWith("windows")

    @Test fun everyScenarioRunsInItsOwnJvm() {
        assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform")
        assumeTrue(windows || System.getProperty("lh.smoke") == "true", "smoke scenarios run on Windows or with -Psmoke=true")
        val dir = File(System.getProperty("lh.smoke.dir") ?: "build/smoke").apply { mkdirs() }
        val cp = System.getProperty("lh.smoke.classpath") ?: System.getProperty("java.class.path")
        val java = File(System.getProperty("java.home"), if (windows) "bin/java.exe" else "bin/java").path
        val summary = mutableListOf<String>()
        val bad = mutableListOf<String>()
        val only = System.getProperty("lh.smoke.only")?.split(',')?.filter { it.isNotBlank() }
        // crash-* scenarios fault on purpose; they only run when explicitly selected (-Psmoke.only=crash-native,crash-java).
        for (sc in NativeSmoke.scenarios.filter { if (only != null) it in only else !it.startsWith("crash-") }) {
            val progress = File(dir, "progress-$sc.log").also { it.delete() }
            val cmd = mutableListOf(java, "--enable-native-access=ALL-UNNAMED", "-XX:ErrorFile=${File(dir, "hs_err_${sc}_%p.log").path}", "-Dlh.smoke.log=${progress.path}")
            if (!sc.contains("-notrace")) cmd += "-Dlh.trace=${File(dir, "trace-$sc.bin").path}"
            if (sc.endsWith("-c1")) cmd += "-XX:TieredStopAtLevel=1"
            if (sc.endsWith("-xint")) cmd += "-Xint"
            if (sc.contains("-xmx512")) cmd += listOf("-Xmx512m", "-ea")
            if (sc.contains("-xmx64")) cmd += "-Xmx64m"
            if (sc.endsWith("-gc")) cmd += "-Dlh.smoke.gc=true"
            cmd += listOf("-cp", cp, "lh.script.quickjs.NativeSmoke", sc)
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            val finished = proc.waitFor(180, TimeUnit.SECONDS)
            if (!finished) proc.destroyForcibly()
            val exit = if (finished) proc.exitValue() else -999
            out.lines().filter { it.isNotBlank() }.forEach { println("[$sc] $it") }
            val verdict = if (exit == 0) "PASS" else "FAIL(exit=$exit / 0x${exit.toUInt().toString(16)})"
            summary += "$sc: $verdict"
            if (exit != 0 && sc.startsWith("crash-")) {
                println("[$sc] deliberate crash: exit=0x${exit.toUInt().toString(16)}; hs_err present=${dir.listFiles { f -> f.name.startsWith("hs_err_${sc}_") }?.isNotEmpty()}")
                Trace.tail(File(dir, "trace-$sc.bin").path, 12).forEach { println("[$sc] TRACE $it") }
            } else if (exit != 0) {
                val last = progress.takeIf { it.exists() }?.readLines()?.lastOrNull() ?: "<no progress recorded>"
                bad += "$sc exit=$exit lastProgress='$last'"
                println("[$sc] ---- native call trace, last 80 events before the process died ----")
                Trace.tail(File(dir, "trace-$sc.bin").path, 80).forEach { println("[$sc] TRACE $it") }
            }
        }
        println("==== NATIVE SMOKE SUMMARY ====\n" + summary.joinToString("\n"))
        assertTrue(bad.isEmpty(), "native smoke scenarios failed:\n" + bad.joinToString("\n"))
    }
}
