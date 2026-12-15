package lh.e2e

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import lh.cli.runCli
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/** Exit code and captured output of one `lh` invocation. */
class Captured(val code: Int, val out: String, val err: String) {
    val all: String get() = "exit=$code\n--out--\n$out\n--err--\n$err"
}

/** Runs the real CLI entry (argument parsing, exit-code mapping, reporters) in-process, capturing stdout/stderr. */
fun lh(vararg args: String): Captured {
    val o = ByteArrayOutputStream(); val e = ByteArrayOutputStream()
    val so = System.out; val se = System.err
    System.setOut(PrintStream(o, true, Charsets.UTF_8)); System.setErr(PrintStream(e, true, Charsets.UTF_8))
    try {
        val code = runCli(arrayOf(*args))
        return Captured(code, o.toString(Charsets.UTF_8), e.toString(Charsets.UTF_8))
    } finally { System.setOut(so); System.setErr(se) }
}

/** A collection directory on disk, written as plain YAML text (this proves the file formats, not the Kotlin model). */
class Fixture(val root: Path) {
    fun write(rel: String, text: String): Fixture {
        val f = root.resolve(rel)
        Files.createDirectories(f.parent)
        Files.writeString(f, text.trimIndent().trimEnd() + "\n")
        return this
    }

    val reports: Path get() = root.resolveSibling(root.fileName.toString() + "-reports")

    /** `lh run <root> -r json -r junit -o reports --trust ...` */
    fun run(vararg extra: String): Run {
        val c = lh("run", root.toString(), "-r", "console", "-r", "json", "-r", "junit", "-o", reports.toString(), *extra)
        return Run(c, reports)
    }
}

class Run(val cli: Captured, private val reports: Path) {
    val code: Int get() = cli.code
    val json: JsonObject by lazy { Json.parseToJsonElement(Files.readString(reports.resolve("lh-report.json"))).jsonObject }
    val junit: String by lazy { Files.readString(reports.resolve("lh-report.xml")) }
    val items: List<JsonObject> get() = json["items"]!!.jsonArray.map { it.jsonObject }
    fun item(name: String): JsonObject = items.firstOrNull { it["name"]!!.jsonPrimitive.content == name }
        ?: throw AssertionError("no item '$name' in report; items=${items.map { it["name"] }}\n${cli.all}")
    fun JsonObject.passed(): Boolean = this["passed"]!!.jsonPrimitive.boolean
    fun JsonObject.tests(): List<JsonObject> = this["tests"]!!.jsonArray.map { it.jsonObject }
    fun JsonObject.logs(): List<String> = this["logs"]!!.jsonArray.map { it.jsonPrimitive.content }
    fun JsonObject.str(key: String): String? = this[key]?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.jsonPrimitive?.content
    fun JsonObject.messages(): List<JsonObject> = (this["messages"] as? JsonArray)?.map { it.jsonObject } ?: emptyList()
}

/** Collection/folder/environment files shared by every protocol's fixture. */
fun Fixture.baseFiles(envVars: Map<String, String>): Fixture {
    write("lighthouse.yaml", """
        format: 1
        name: e2e
        auth:
          type: bearer
          token: "{{apiKey}}"
        headers:
          - key: X-Collection
            value: "col-{{stage}}"
        vars:
          - key: fromCollection
            value: "c:{{stage}}"
    """)
    val vars = buildString {
        append("name: local\nvars:\n")
        append("  - key: stage\n    value: e2e\n")
        append("  - key: apiKey\n    value: sk-live-SECRET-123\n    secret: true\n")
        envVars.forEach { (k, v) -> append("  - key: $k\n    value: \"$v\"\n") }
    }
    write("environments/local.env.yaml", vars)
    return this
}

fun JsonElement.text(): String = jsonPrimitive.content
