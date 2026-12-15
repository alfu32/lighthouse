package lh.codegen

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Runs the generated snippets with the real tools against a local echo server and checks that every language sends the
 * same request (method, path and query, headers, body). Only when `-Plh.codegen.verify=true`; tools that are not
 * installed are skipped and listed in the output.
 */
class SnippetConformanceTest {
    class Seen(val method: String, val target: String, val headers: Map<String, String>, val body: ByteArray)

    private class Echo : AutoCloseable {
        val seen = CopyOnWriteArrayList<Seen>()
        private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).apply {
            createContext("/") { ex ->
                val q = ex.requestURI.rawQuery?.let { "?$it" } ?: ""
                seen += Seen(ex.requestMethod, ex.requestURI.rawPath + q, ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString(",") }, ex.requestBody.readAllBytes())
                val b = "ok".toByteArray(); ex.sendResponseHeaders(200, b.size.toLong()); ex.responseBody.use { it.write(b) }
            }
            start()
        }
        val base get() = "http://127.0.0.1:${server.address.port}"
        override fun close() = server.stop(0)
    }

    private val fileText = "FILE-CONTENT-123"

    /** What every tool must have sent. Returns the list of problems. */
    private fun check(id: String, s: Seen): List<String> {
        val bad = ArrayList<String>()
        fun eq(what: String, exp: Any?, act: Any?) { if (exp != act) bad += "$what: expected <$exp> but was <$act>" }
        fun header(n: String) = s.headers[n]
        val text = String(s.body, Charsets.UTF_8)
        when (id) {
            "get-simple" -> { eq("method", "GET", s.method); eq("target", "/ping", s.target); eq("x-trace", "abc", header("x-trace")); eq("body", "", text) }
            "get-query-path" -> { eq("method", "GET", s.method); eq("target", "/users/42?a=1&b=two%20words&c=%C3%A9%26%3Dx", s.target) }
            "post-json-bearer" -> {
                eq("method", "POST", s.method); eq("target", "/orders", s.target); eq("x-custom", "v1", header("x-custom"))
                eq("authorization", "Bearer tok-123", header("authorization")); eq("body", SnippetScenarios.JSON_BODY, text)
                if (header("content-type")?.startsWith("application/json") != true) bad += "content-type: <${header("content-type")}>"
            }
            "post-form" -> {
                eq("method", "POST", s.method); eq("target", "/login", s.target)
                if (header("content-type")?.startsWith("application/x-www-form-urlencoded") != true) bad += "content-type: <${header("content-type")}>"
                val pairs = text.split('&').map { it.substringBefore('=').let { k -> URLDecoder.decode(k, Charsets.UTF_8) } to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8) }
                eq("form", listOf("a" to "1", "b" to "x y&z", "c" to "é"), pairs)
            }
            "multipart" -> {
                eq("method", "POST", s.method); eq("target", "/upload", s.target)
                if (header("content-type")?.startsWith("multipart/form-data; boundary=") != true) bad += "content-type: <${header("content-type")}>"
                // quotes around the parameter values are optional in multipart/form-data (PowerShell/.NET omits them)
                for (re in listOf("""name="?title"?""", "hello", """name="?file"?""", """filename="?lh-upload\.txt"?""", fileText)) if (!Regex(re).containsMatchIn(text)) bad += "body lacks <$re>"
            }
            "put-file" -> { eq("method", "PUT", s.method); eq("target", "/blob", s.target); eq("body", fileText, text); if (header("content-type")?.startsWith("text/plain") != true) bad += "content-type: <${header("content-type")}>" }
            "basic-auth" -> { eq("authorization", "Basic " + Base64.getEncoder().encodeToString("ada:pw-456".toByteArray()), header("authorization")); eq("target", "/secure", s.target) }
            "apikey-query" -> { eq("target", "/data?api_key=key-789", s.target) }
            "apikey-header" -> { eq("target", "/data", s.target); eq("x-api-key", "key-789", header("x-api-key")) }
            "delete-no-body" -> { eq("method", "DELETE", s.method); eq("target", "/orders/7", s.target); eq("body", "", text) }
            "patch-text" -> {
                eq("method", "PATCH", s.method); eq("body", "line1\nline2 'quoted' \$HOME `tick`", text)
                if (header("content-type")?.startsWith("text/plain") != true) bad += "content-type: <${header("content-type")}>"
            }
        }
        return bad
    }

    private class Runner(val target: String, val skip: Set<String> = emptySet(), val cmd: (Path, String) -> List<String>?)

    @Test
    fun everyRunnableSnippetSendsTheSameRequest(): Unit {
        assumeTrue(Tools.verify, "set -Plh.codegen.verify=true to run the snippets with the real tools")
        val work0 = Files.createTempDirectory("lh-probe")
        val bash = Tools.find("bash"); val node = Tools.find("node"); val php = Tools.find("php"); val ruby = Tools.find("ruby")
        val go = Tools.find("go"); val java = Tools.find("java"); val pwsh = Tools.find("pwsh"); val wget = Tools.find("wget"); val curl = Tools.find("curl")
        val perl = Tools.find("perl"); val pyRequests = Tools.pythonWith("requests"); val pyHttpx = Tools.pythonWith("httpx")
        val runners = listOfNotNull(
            if (bash != null && curl != null) Runner("curl") { _, f -> listOf(bash, f) } else null,
            if (bash != null && wget != null) Runner("wget", skip = setOf("multipart")) { _, f -> listOf(bash, f) } else null,
            if (node != null) Runner("javascript-fetch") { _, f -> listOf(node, f) } else null,
            if (node != null) Runner("javascript-node") { _, f -> listOf(node, f) } else null,
            if (pyRequests != null) Runner("python-requests") { _, f -> listOf(pyRequests, f) } else null,
            if (pyHttpx != null) Runner("python-httpx") { _, f -> listOf(pyHttpx, f) } else null,
            // the PHP snippet uses the cURL extension, which not every PHP build has (then it is only syntax checked)
            if (php != null && Tools.run(work0, php, "-r", "exit(function_exists('curl_init') ? 0 : 1);").ok) Runner("php") { _, f -> listOf(php, f) } else null,
            if (node != null && System.getenv("LH_VERIFY_NODE_MODULES") != null) Runner("javascript-axios") { _, f -> listOf(node, f) } else null,
            if (Tools.pythonWith("sys") != null) Runner("python-http-client") { _, f -> listOf(Tools.pythonWith("sys")!!, f) } else null,
            if (perl != null && Tools.run(work0, perl, "-MLWP::UserAgent", "-MHTTP::Request::Common", "-e", "1").ok) Runner("perl-lwp") { _, f -> listOf(perl, f) } else null,
            if (ruby != null) Runner("ruby") { _, f -> listOf(ruby, f) } else null,
            if (go != null) Runner("go") { _, f -> listOf(go, "run", f) } else null,
            if (java != null) Runner("java-httpclient") { _, f -> listOf(java, f) } else null,
            if (pwsh != null) Runner("powershell") { _, f -> listOf(pwsh, "-NoProfile", "-NonInteractive", "-File", f) } else null,
        )
        assumeTrue(runners.isNotEmpty(), "no snippet runtimes installed")
        val work = Files.createTempDirectory("lh-snip")
        val upload = work.resolve("lh-upload.txt").also { Files.writeString(it, fileText) }
        val snippets = Snippets()
        val problems = ArrayList<String>()
        val ran = ArrayList<String>()
        Echo().use { echo ->
            val scenarios = SnippetScenarios.all(filePath = upload.toString().replace('\\', '/'), baseUrl = echo.base).filter { it.conformance }
            for (r in runners) for (s in scenarios) {
                if (s.id in r.skip) continue
                val meta = snippets.targets().first { it.id == r.target }
                val dir = work.resolve(r.target).resolve(s.id).also { Files.createDirectories(it) }
                val file = dir.resolve(meta.fileName)
                Files.writeString(file, snippets.render(s.request, r.target, s.options))
                // axios is not a built-in: point LH_VERIFY_NODE_MODULES at a node_modules directory that contains it
                if (r.target == "javascript-axios") Files.createSymbolicLink(dir.resolve("node_modules"), Path.of(System.getenv("LH_VERIFY_NODE_MODULES")))
                val cmd = r.cmd(dir, file.toString()) ?: continue
                echo.seen.clear()
                val res = Tools.run(dir, *cmd.toTypedArray())
                ran += "${r.target}/${s.id}"
                if (!res.ok) { problems += "${r.target}/${s.id}: exit ${res.code}\n${res.output.take(600)}"; continue }
                val got = echo.seen.toList()
                if (got.size != 1) { problems += "${r.target}/${s.id}: server saw ${got.size} requests\n${res.output.take(300)}"; continue }
                check(s.id, got.single()).forEach { problems += "${r.target}/${s.id}: $it" }
            }
        }
        println("snippet conformance: ran ${ran.size} snippet runs over ${runners.map { it.target }}")
        Tools.deleteTree(work)
        assertTrue(problems.isEmpty(), "snippet problems:\n" + problems.joinToString("\n"))
    }

    @Test
    fun everySnippetParsesInItsLanguage(): Unit {
        assumeTrue(Tools.verify, "set -Plh.codegen.verify=true to run the syntax checks")
        val snippets = Snippets()
        val work = Files.createTempDirectory("lh-syn")
        val py = Tools.pythonWith("sys"); val node = Tools.find("node"); val php = Tools.find("php"); val ruby = Tools.find("ruby"); val bash = Tools.find("bash")
        val gofmt = Tools.find("gofmt"); val javac = Tools.find("javac"); val pwsh = Tools.find("pwsh"); val rustfmt = Tools.find("rustfmt")
        val kotlinc = Tools.find("kotlinc"); val perl = Tools.find("perl"); val luac = Tools.find("luac", "luac5.4", "luac5.3"); val gcc = Tools.find("gcc")
        val perlLwp = perl != null && Tools.run(work, perl, "-MLWP::UserAgent", "-MHTTP::Request::Common", "-e", "1").ok
        val curlHeaders = Files.isRegularFile(Path.of("/usr/include/curl/curl.h")) || Files.isRegularFile(Path.of("/usr/include/x86_64-linux-gnu/curl/curl.h"))
        // optional tools: a target is checked only when its tool is installed (the printed list says which ones were)
        val swiftc = Tools.find("swiftc"); val tsc = Tools.find("tsc"); val dart = Tools.find("dart"); val elixir = Tools.find("elixir")
        val scalac = Tools.find("scalac"); val rscript = Tools.find("Rscript"); val dotnet = Tools.find("dotnet")
        val checkedTargets = sortedSetOf<String>()
        val problems = ArrayList<String>(); var checked = 0
        for (s in SnippetScenarios.all(filePath = "/tmp/f.txt")) for (t in snippets.targets().filter { it.protocol == "http" }) {
            val dir = work.resolve(t.id).resolve(s.id).also { Files.createDirectories(it) }
            val file = dir.resolve(t.fileName)
            Files.writeString(file, snippets.render(s.request, t.id, s.options))
            val cmd: List<String>? = when (t.id) {
                "curl", "wget", "httpie", "grpcurl", "websocat", "wscat", "mosquitto" -> bash?.let { listOf(it, "-n", file.toString()) }
                "python-requests", "python-httpx", "python-aiohttp", "python-http-client" -> py?.let { listOf(it, "-c", "import ast,sys;ast.parse(open(sys.argv[1],encoding='utf-8').read())", file.toString()) }
                "javascript-fetch", "javascript-axios", "javascript-node", "javascript-got", "javascript-undici" -> node?.let { listOf(it, "--check", file.toString()) }
                "php", "php-guzzle" -> php?.let { listOf(it, "-l", file.toString()) }
                "ruby", "ruby-faraday" -> ruby?.let { listOf(it, "-c", file.toString()) }
                "go", "go-resty" -> gofmt?.let { listOf(it, "-e", file.toString()) }
                "java-httpclient" -> javac?.let { listOf(it, "-d", dir.resolve("out").toString(), file.toString()) }
                "kotlin-httpclient" -> kotlinc?.let { listOf(it, "-d", dir.resolve("out").toString(), file.toString()) }
                "perl-lwp" -> perl?.takeIf { perlLwp }?.let { listOf(it, "-c", file.toString()) }
                "lua" -> luac?.let { listOf(it, "-p", file.toString()) }
                "c-libcurl" -> gcc?.takeIf { curlHeaders }?.let { listOf(it, "-fsyntax-only", "-Wall", "-Werror", file.toString()) }
                "powershell-webrequest" -> pwsh?.let { listOf(it, "-NoProfile", "-Command", "\$e=\$null;[void][System.Management.Automation.Language.Parser]::ParseFile('${file.toString().replace("'", "''")}',[ref]\$null,[ref]\$e); if(\$e.Count){\$e|ForEach-Object{\$_.Message};exit 1}") }
                "powershell" -> pwsh?.let { listOf(it, "-NoProfile", "-Command", "\$e=\$null;[void][System.Management.Automation.Language.Parser]::ParseFile('${file.toString().replace("'", "''")}',[ref]\$null,[ref]\$e); if(\$e.Count){\$e|ForEach-Object{\$_.Message};exit 1}") }
                "rust-reqwest", "rust-ureq" -> rustfmt?.let { listOf(it, "--edition", "2021", "--emit", "stdout", file.toString()) }
                // the libraries of these are not available, so only syntax errors count (see lenient below)
                "kotlin-okhttp", "kotlin-ktor" -> kotlinc?.let { listOf(it, "-nowarn", "-d", dir.resolve("out").toString(), file.toString()) }
                "swift" -> swiftc?.let { listOf(it, "-parse", file.toString()) }
                "typescript-fetch" -> tsc?.let { listOf(it, "--noEmit", "--skipLibCheck", "--target", "es2022", "--module", "es2022", "--moduleResolution", "bundler", "--moduleDetection", "force", "--lib", "es2022,dom", file.toString()) }
                "dart-http", "dart-dio" -> dart?.let { listOf(it, "format", "--output=none", file.toString()) }
                "elixir-req", "elixir-httpoison" -> elixir?.let { listOf(it, "-e", "Code.string_to_quoted!(File.read!(hd(System.argv())))", file.toString()) }
                "scala-sttp" -> scalac?.let { Files.createDirectories(dir.resolve("out")); listOf(it, "-Ystop-after:parser", "-d", dir.resolve("out").toString(), file.toString()) }
                "r-httr2" -> rscript?.let { listOf(it, "-e", "invisible(parse(file = commandArgs(TRUE)[1]))", file.toString()) }
                "csharp", "csharp-restsharp" -> dotnet?.let {
                    Files.writeString(dir.resolve("Check.csproj"), "<Project Sdk=\"Microsoft.NET.Sdk\"><PropertyGroup><OutputType>Exe</OutputType><TargetFramework>net8.0</TargetFramework><EnableDefaultCompileItems>false</EnableDefaultCompileItems></PropertyGroup><ItemGroup><Compile Include=\"${t.fileName}\"/></ItemGroup></Project>")
                    listOf(it, "build", "--no-restore", "-nologo", dir.resolve("Check.csproj").toString())
                }
                else -> null   // other targets: golden files only
            }
            if (t.id.startsWith("java-") && t.id != "java-httpclient") {
                // the libraries are not on the class path, so only parse (javac API, in process): this still catches every string escaping error
                checked++; checkedTargets += t.id
                javaParseErrors(file)?.let { problems += "${t.id}/${s.id}: $it" }
                continue
            }
            if (cmd == null) continue
            checked++; checkedTargets += t.id
            val res = Tools.run(dir, *cmd.toTypedArray())
            val lenient = when (t.id) { "kotlin-okhttp", "kotlin-ktor" -> ::onlyMissingLibraries; "csharp", "csharp-restsharp" -> ::onlyMissingLibrariesCs; "typescript-fetch" -> ::onlyMissingLibrariesTs; else -> null }
            if (!res.ok && lenient?.invoke(res.output) != true) problems += "${t.id}/${s.id}: exit ${res.code}\n${res.output.take(500)}"
        }
        println("snippet syntax: checked $checked snippets; targets checked: $checkedTargets; not checked (tool missing or not applicable): ${snippets.targets().map { it.id }.filter { it !in checkedTargets }}")
        Tools.deleteTree(work)
        assertTrue(problems.isEmpty(), "syntax problems:\n" + problems.joinToString("\n"))
    }

    /** kotlinc without the libraries on the class path: every error is a missing library or the type fallout of one. */
    private fun onlyMissingLibraries(output: String): Boolean = output.lines().filter { ": error:" in it }
        .all { l -> listOf("unresolved reference", "cannot infer", "none of the following", "overload resolution", "type mismatch", "inferred type", "unresolved").any { it in l.lowercase() } }

    /** dotnet build without the packages: ignore the errors about missing types, namespaces and members; syntax errors still fail. */
    private fun onlyMissingLibrariesCs(output: String): Boolean = Regex("""error (CS\d+)""").findAll(output).map { it.groupValues[1] }
        .all { it in setOf("CS0246", "CS0234", "CS0103", "CS0012", "CS1061", "CS0117", "CS0305", "CS1503", "CS0029", "CS0165", "CS1929", "CS7036", "CS8021") }

    /** tsc without the libraries' types: only the errors about missing modules and their fallout are tolerated (TS2307, TS7016, TS2339, TS7006). */
    private fun onlyMissingLibrariesTs(output: String): Boolean = Regex("""error (TS\d+)""").findAll(output).map { it.groupValues[1] }
        .all { it in setOf("TS2307", "TS7016", "TS2339", "TS7006", "TS2580", "TS2304", "TS2503") }

    /** Syntax errors of a Java source file (no attribution, so missing libraries do not matter), or null. */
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
