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
 * * Gradle projects (Kotlin OkHttp/Ktor client, Ktor and Spring Boot server): `LH_VERIFY_GRADLE` (gradle executable) and
 *   `LH_VERIFY_GRADLE_JAVA_HOME` (a JDK 21 home). They download dependencies from Maven Central.
 */
class GeneratedCodeVerificationTest {
    private val gen = CodeGen()

    private class Variant(val id: String, val def: OAuthDefinition, val client: String)

    private val variants = listOf(Variant("orders", Fixtures.definition, "orders-web"), Variant("m2m", Fixtures.m2m, "svc"), Variant("device", Fixtures.m2m, "cli"))

    private fun render(kind: String, name: String, v: Variant, root: Path): Path {
        val dir = root.resolve("$kind-$name-${v.id}")
        gen.run(kind, v.def, name, mapOf("client" to v.client)).writeTo(dir)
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
                val t = Tools.run(d, node, "--import", "tsx", "--test", "test/${if (kind == "client") "oauth-client" else "api"}.test.ts")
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
            for ((kind, name) in listOf("client" to "kotlin-okhttp", "client" to "kotlin-ktor", "server" to "ktor", "server" to "spring-boot-kotlin")) for (v in variants) {
                val d = render(kind, name, v, root)
                val r = Tools.run(d, gradle!!, "-p", d.toString(), "test", "--no-daemon", "--console=plain", "-q", timeoutSec = 900, env = mapOf("JAVA_HOME" to jdk!!))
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
}
