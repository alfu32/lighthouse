package lh.codegen

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Builds and runs the tests of the generated projects with the real toolchains. Only with `-Plh.codegen.verify=true`;
 * what is not configured is skipped and reported:
 *
 * * Python: `LH_VERIFY_PYTHON` (needs requests for the client; fastapi, pyjwt[crypto], httpx for the server)
 * * TypeScript: `LH_VERIFY_NODE_MODULES` (a node_modules with express, jose, tsx, typescript, @types/node, @types/express)
 * * Gradle projects (Kotlin OkHttp/Ktor client, Ktor and Spring Boot Kotlin/Java server): `LH_VERIFY_GRADLE` (gradle executable) and
 *   `LH_VERIFY_GRADLE_JAVA_HOME` (a JDK 21 home). They download dependencies from Maven Central; `LH_VERIFY_GRADLE_OFFLINE=1` adds `--offline`.
 * * Go client: `go` on the PATH. The chi server is checked only with `LH_VERIFY_GO_SERVER=1` (it needs the module proxy or a populated module cache).
 * * Rust client: `cargo` on the PATH; `LH_VERIFY_CARGO_OFFLINE=1` adds `--offline`.
 * * Java client: `LH_VERIFY_JAVA_CLASSPATH` (jackson-annotations/core/databind, junit-jupiter-api/engine, junit-platform-commons/engine/launcher,
 *   opentest4j, apiguardian) and a `javac`.
 */
class GeneratedCodeVerificationTest {
    private val gen = CodeGen()

    private class Variant(val id: String, val def: OAuthDefinition, val client: String, val api: ApiModel? = null)

    private val variants = listOf(Variant("orders", Fixtures.definition, "orders-web", Fixtures.api), Variant("m2m", Fixtures.m2m, "svc"), Variant("device", Fixtures.m2m, "cli"))

    private fun render(kind: String, name: String, v: Variant, root: Path): Path {
        val dir = root.resolve("$kind-$name-${v.id}")
        gen.run(kind, v.def, name, mapOf("client" to v.client), v.api).writeTo(dir)
        return dir
    }

    private fun report(title: String, ran: List<String>, skipped: String?) = println("generated-code verification [$title]: ${if (skipped != null) "SKIPPED ($skipped)" else "ran ${ran.size}: $ran"}")

    @Test
    fun pythonClientAndServerPassTheirOwnTests(): Unit {
        assumeTrue(Tools.verify, "set -Plh.codegen.verify=true")
        val py = System.getenv("LH_VERIFY_PYTHON") ?: Tools.pythonWith("requests", "fastapi", "jwt", "httpx")
        assumeTrue(py != null, "LH_VERIFY_PYTHON with requests, fastapi, pyjwt, httpx is not available")
        val root = Files.createTempDirectory("lh-genpy"); val ran = ArrayList<String>(); val bad = ArrayList<String>()
        try {
            for (v in variants) {
                val c = render("client", "python", v, root)
                val rc = Tools.run(c, py!!, "-W", "ignore", "-m", "unittest", "-v")
                ran += "client/python/${v.id}"
                if (!rc.ok || !Regex("Ran [1-9][0-9]* test").containsMatchIn(rc.output)) bad += "client/python/${v.id}:\n${rc.output.takeLast(1500)}"
                val s = render("server", "fastapi", v, root)
                val rs = Tools.run(s, py, "-W", "ignore", "-m", "unittest", "discover", "-s", "tests", "-t", ".")
                ran += "server/fastapi/${v.id}"
                if (!rs.ok || !Regex("Ran [1-9][0-9]* test").containsMatchIn(rs.output)) bad += "server/fastapi/${v.id}:\n${rs.output.takeLast(1500)}"
            }
        } finally { Tools.deleteTree(root) }
        report("python", ran, null)
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    @Test
    fun typeScriptClientAndExpressServerTypeCheckAndPass(): Unit {
        assumeTrue(Tools.verify, "set -Plh.codegen.verify=true")
        val nm = System.getenv("LH_VERIFY_NODE_MODULES")?.let { Path.of(it) }
        val node = Tools.find("node")
        assumeTrue(nm != null && node != null && Files.isDirectory(nm), "LH_VERIFY_NODE_MODULES / node not available")
        val root = Files.createTempDirectory("lh-gents"); val ran = ArrayList<String>(); val bad = ArrayList<String>()
        try {
            for (v in variants) for ((kind, name) in listOf("client" to "typescript", "server" to "express")) {
                val d = render(kind, name, v, root)
                Files.createSymbolicLink(d.resolve("node_modules"), nm!!)
                val tsc = Tools.run(d, node!!, nm.resolve("typescript/bin/tsc").toString(), "-p", ".")
                val t = Tools.run(d, node, "--import", "tsx", "--test", *(if (kind == "client") arrayOf("test/oauth-client.test.ts", "test/api.test.ts") else arrayOf("test/api.test.ts")))
                ran += "$kind/$name/${v.id}"
                if (!tsc.ok) bad += "tsc $kind/$name/${v.id}:\n${tsc.output.takeLast(1500)}"
                val pass = Regex("# pass ([0-9]+)").find(t.output)?.groupValues?.get(1)?.toInt() ?: 0
                if (!t.ok || pass == 0) bad += "tests $kind/$name/${v.id}:\n${t.output.takeLast(1500)}"
            }
        } finally { Tools.deleteTree(root) }
        report("typescript", ran, null)
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    @Test
    fun kotlinProjectsBuildAndPassWithGradle(): Unit {
        assumeTrue(Tools.verify, "set -Plh.codegen.verify=true")
        val gradle = System.getenv("LH_VERIFY_GRADLE"); val jdk = System.getenv("LH_VERIFY_GRADLE_JAVA_HOME")
        assumeTrue(gradle != null && jdk != null, "LH_VERIFY_GRADLE and LH_VERIFY_GRADLE_JAVA_HOME (JDK 21) are not set")
        val root = Files.createTempDirectory("lh-genkt"); val ran = ArrayList<String>(); val bad = ArrayList<String>()
        try {
            for ((kind, name) in listOf("client" to "kotlin-okhttp", "client" to "kotlin-ktor", "server" to "ktor", "server" to "spring-boot-kotlin", "server" to "spring-boot-java")) for (v in variants) {
                val d = render(kind, name, v, root)
                val r = Tools.run(d, gradle!!, "-p", d.toString(), *listOfNotNull("test", "--no-daemon", "--console=plain", "-q", "--offline".takeIf { System.getenv("LH_VERIFY_GRADLE_OFFLINE") != null }).toTypedArray(), timeoutSec = 900, env = mapOf("JAVA_HOME" to jdk!!))
                ran += "$kind/$name/${v.id}"
                val results = d.resolve("build/test-results/test").let { dir -> if (Files.isDirectory(dir)) Files.list(dir).use { it.filter { f -> f.toString().endsWith(".xml") }.toList() } else emptyList() }
                var tests = 0; var failed = 0
                results.forEach { f -> Regex("""tests="(\d+)" skipped="\d+" failures="(\d+)" errors="(\d+)"""").find(Files.readString(f))?.let { tests += it.groupValues[1].toInt(); failed += it.groupValues[2].toInt() + it.groupValues[3].toInt() } }
                // a project whose tests were silently not run must not count as verified
                if (!r.ok || tests == 0 || failed != 0) bad += "$kind/$name/${v.id}: exit ${r.code}, tests=$tests, failed=$failed\n${r.output.takeLast(1500)}"
            }
        } finally { Tools.deleteTree(root) }
        report("gradle", ran, null)
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }

    @Test
    fun goRustAndJavaClientsBuildAndPass(): Unit {
        assumeTrue(Tools.verify, "set -Plh.codegen.verify=true")
        val go = Tools.find("go"); val cargo = Tools.find("cargo"); val javac = Tools.find("javac"); val javaBin = Tools.find("java")
        val cp = System.getenv("LH_VERIFY_JAVA_CLASSPATH")
        assumeTrue(go != null || cargo != null || (javac != null && cp != null), "go, cargo and LH_VERIFY_JAVA_CLASSPATH are all unavailable")
        val root = Files.createTempDirectory("lh-gennative"); val ran = ArrayList<String>(); val bad = ArrayList<String>()
        val skipped = ArrayList<String>()
        try {
            for (v in variants) {
                if (go != null) for ((kind, name) in listOf("client" to "go") + (if (System.getenv("LH_VERIFY_GO_SERVER") != null) listOf("server" to "go-chi") else emptyList())) {
                    val d = render(kind, name, v, root)
                    val r = Tools.run(d, go, "test", "-count=1", "-v", "./...", timeoutSec = 600)
                    ran += "$kind/$name/${v.id}"
                    if (!r.ok || !Regex("(?m)^--- PASS").containsMatchIn(r.output)) bad += "$kind/$name/${v.id}:\n${r.output.takeLast(1500)}"
                } else skipped += "go"
                if (cargo != null) {
                    val d = render("client", "rust", v, root)
                    val r = Tools.run(d, *listOfNotNull(cargo, "test", "--offline".takeIf { System.getenv("LH_VERIFY_CARGO_OFFLINE") != null }).toTypedArray(), timeoutSec = 900)
                    ran += "client/rust/${v.id}"
                    if (!r.ok || !Regex("test result: ok\\. [1-9][0-9]* passed").containsMatchIn(r.output)) bad += "client/rust/${v.id}:\n${r.output.takeLast(1500)}"
                } else skipped += "cargo"
                if (javac != null && javaBin != null && cp != null) {
                    val d = render("client", "java", v, root)
                    val out = Files.createDirectories(d.resolve("out"))
                    // a launcher that runs every test class below out/ and prints the counts (no console launcher is needed)
                    Files.writeString(root.resolve("Run.java"), """
                        import org.junit.platform.launcher.*; import org.junit.platform.launcher.core.*; import org.junit.platform.launcher.listeners.*;
                        import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClasspathRoots;
                        public class Run { public static void main(String[] a) { var l = new SummaryGeneratingListener();
                          LauncherFactory.create().execute(LauncherDiscoveryRequestBuilder.request().selectors(selectClasspathRoots(java.util.Set.of(java.nio.file.Path.of(a[0])))).build(), l);
                          var s = l.getSummary(); System.out.println("RESULT started=" + s.getTestsStartedCount() + " succeeded=" + s.getTestsSucceededCount() + " failed=" + s.getTestsFailedCount());
                          s.getFailures().forEach(f -> System.out.println(f.getTestIdentifier().getDisplayName() + ": " + f.getException())); System.exit(s.getTestsFailedCount() == 0 && s.getTestsStartedCount() > 0 ? 0 : 1); } }
                    """.trimIndent())
                    val sources = Files.walk(d.resolve("src")).use { st -> st.filter { it.toString().endsWith(".java") }.map { it.toString() }.toList() }
                    val c = Tools.run(d, javac, "-nowarn", "-proc:none", "-cp", cp, "-d", out.toString(), *sources.toTypedArray(), root.resolve("Run.java").toString())
                    ran += "client/java/${v.id}"
                    if (!c.ok) { bad += "javac client/java/${v.id}:\n${c.output.takeLast(1500)}"; continue }
                    val r = Tools.run(d, javaBin, "-cp", out.toString() + java.io.File.pathSeparator + cp, "Run", out.toString())
                    if (!r.ok || !Regex("RESULT started=[1-9]").containsMatchIn(r.output)) bad += "client/java/${v.id}:\n${r.output.takeLast(1500)}"
                } else skipped += "java"
            }
        } finally { Tools.deleteTree(root) }
        report("go/rust/java", ran, null)
        if (skipped.isNotEmpty()) println("generated-code verification [go/rust/java]: not run (tool missing): ${skipped.distinct()}")
        assertTrue(bad.isEmpty(), bad.joinToString("\n"))
    }
}
