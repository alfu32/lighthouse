package lh.codegen

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Opt in (`-Plh.codegen.verify=true`): parses the source files of the generated client, server and infra projects with the
 * toolchains that are installed (Python `ast`, `node --check`, `gofmt -e`, `bash -n`, a YAML parser when Python has one).
 * Tools that are missing are skipped and listed, never counted as checked. Never part of the default `test` run.
 */
class GeneratedSyntaxTest {
    private val gen = CodeGen()

    private class Variant(val id: String, val def: OAuthDefinition, val client: String, val api: ApiModel? = null)

    private val variants = listOf(Variant("orders", Fixtures.definition, "orders-web", Fixtures.api), Variant("m2m", Fixtures.m2m, "svc"))

    @Test
    fun generatedFilesParseInTheirLanguage(): Unit {
        assumeTrue(Tools.verify, "set -Plh.codegen.verify=true")
        val py = Tools.pythonWith("sys"); val pyYaml = Tools.pythonWith("yaml"); val node = Tools.find("node"); val gofmt = Tools.find("gofmt")
        val rustfmt = Tools.find("rustfmt"); val esbuild = Tools.find("esbuild"); val bash = Tools.find("bash")
        val work = Files.createTempDirectory("lh-gensyn")
        val problems = ArrayList<String>(); val checked = sortedSetOf<String>(); val skipped = sortedSetOf<String>()
        try {
            for (v in variants) for (t in gen.targets().filterNot { it.startsWith("snippet/") }) {
                val (kind, name) = t.split('/')
                val dir = work.resolve("$kind-$name-${v.id}")
                gen.run(kind, v.def, name, mapOf("client" to v.client), v.api).writeTo(dir)
                Files.walk(dir).use { s -> s.filter { Files.isRegularFile(it) }.forEach { f ->
                    val rel = dir.relativize(f).toString()
                    val cmd: List<String>? = when {
                        rel.endsWith(".py") -> py?.let { listOf(it, "-c", "import ast,sys;ast.parse(open(sys.argv[1],encoding='utf-8').read())", f.toString()) }
                        rel.endsWith(".js") || rel.endsWith(".mjs") -> node?.let { listOf(it, "--check", f.toString()) }
                        rel.endsWith(".go") -> gofmt?.let { listOf(it, "-e", f.toString()) }
                        rel.endsWith(".rs") -> rustfmt?.let { listOf(it, "--edition", "2021", "--emit", "stdout", f.toString()) }
                        rel.endsWith(".ts") -> esbuild?.let { listOf(it, f.toString(), "--log-level=error") }   // parse only (the bundle goes to stdout)
                        rel.endsWith(".sh") -> bash?.let { listOf(it, "-n", f.toString()) }
                        rel.endsWith(".json") -> py?.let { listOf(it, "-c", "import json,sys;json.load(open(sys.argv[1],encoding='utf-8'))", f.toString()) }
                        rel.endsWith(".xml") || rel.endsWith(".jmx") || rel.endsWith(".csproj") -> py?.let { listOf(it, "-c", "import sys,xml.dom.minidom as m;m.parse(sys.argv[1])", f.toString()) }
                        rel.endsWith(".yaml") || rel.endsWith(".yml") ->
                            pyYaml?.let { listOf(it, "-c", "import yaml,sys;list(yaml.safe_load_all(open(sys.argv[1],encoding='utf-8')))", f.toString()) }
                        else -> null
                    }
                    if (rel.endsWith(".java")) {
                        // parse only (the libraries are not on the class path): this still catches escaping and template errors
                        checked += t
                        javaParseErrors(f)?.let { problems += "$t/${v.id}/$rel: $it" }
                        return@forEach
                    }
                    if (cmd == null) { skipped += t; return@forEach }
                    val r = Tools.run(dir, *cmd.toTypedArray())
                    checked += t
                    if (!r.ok) problems += "$t/${v.id}/$rel: ${r.output.take(300)}"
                } }
            }
        } finally { Tools.deleteTree(work) }
        println("generated syntax: targets with at least one file checked: $checked; with files not checked (no tool): ${skipped - checked}")
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    private fun javaParseErrors(file: Path): String? {
        val compiler = javax.tools.ToolProvider.getSystemJavaCompiler() ?: return "no system Java compiler"
        val diagnostics = javax.tools.DiagnosticCollector<javax.tools.JavaFileObject>()
        compiler.getStandardFileManager(diagnostics, null, Charsets.UTF_8).use { fm ->
            val task = compiler.getTask(null, fm, diagnostics, listOf("-proc:none"), null, fm.getJavaFileObjects(file)) as com.sun.source.util.JavacTask
            task.parse()
        }
        val errors = diagnostics.diagnostics.filter { it.kind == javax.tools.Diagnostic.Kind.ERROR }
        return errors.takeIf { it.isNotEmpty() }?.joinToString("; ") { "line ${it.lineNumber}: ${it.getMessage(null)}" }
    }
}
