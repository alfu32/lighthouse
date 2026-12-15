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
        val pyRequests = Tools.pythonWith("requests"); val pyHttpx = Tools.pythonWith("httpx")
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
        val problems = ArrayList<String>(); var checked = 0
        for (s in SnippetScenarios.all(filePath = "/tmp/f.txt")) for (t in snippets.targets()) {
            val dir = work.resolve(t.id).resolve(s.id).also { Files.createDirectories(it) }
            val file = dir.resolve(t.fileName)
            Files.writeString(file, snippets.render(s.request, t.id, s.options))
            val cmd: List<String>? = when (t.id) {
                "curl", "wget" -> bash?.let { listOf(it, "-n", file.toString()) }
                "python-requests", "python-httpx" -> py?.let { listOf(it, "-c", "import ast,sys;ast.parse(open(sys.argv[1],encoding='utf-8').read())", file.toString()) }
                "javascript-fetch", "javascript-axios", "javascript-node" -> node?.let { listOf(it, "--check", file.toString()) }
                "php" -> php?.let { listOf(it, "-l", file.toString()) }
                "ruby" -> ruby?.let { listOf(it, "-c", file.toString()) }
                "go" -> gofmt?.let { listOf(it, "-e", file.toString()) }
                "java-httpclient" -> javac?.let { listOf(it, "-d", dir.resolve("out").toString(), file.toString()) }
                "powershell" -> pwsh?.let { listOf(it, "-NoProfile", "-Command", "\$e=\$null;[void][System.Management.Automation.Language.Parser]::ParseFile('${file.toString().replace("'", "''")}',[ref]\$null,[ref]\$e); if(\$e.Count){\$e|ForEach-Object{\$_.Message};exit 1}") }
                "rust-reqwest" -> rustfmt?.let { listOf(it, "--edition", "2021", "--emit", "stdout", file.toString()) }
                else -> null   // kotlin, csharp, swift: no compiler available offline here; golden files only
            }
            if (cmd == null) continue
            checked++
            val res = Tools.run(dir, *cmd.toTypedArray())
            if (!res.ok) problems += "${t.id}/${s.id}: exit ${res.code}\n${res.output.take(500)}"
        }
        println("snippet syntax: checked $checked snippets")
        Tools.deleteTree(work)
        assertTrue(problems.isEmpty(), "syntax problems:\n" + problems.joinToString("\n"))
    }
}
