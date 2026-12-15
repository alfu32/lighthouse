package lh.codegen

import com.samskivert.mustache.Mustache
import com.samskivert.mustache.Template
import kotlinx.serialization.Serializable
import lh.model.LhYaml
import java.io.Writer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/** One generated file. [path] is relative, always `/`-separated. [content] always uses `\n` line endings. */
data class GenFile(val path: String, val content: String)

/**
 * In-memory output of a generator run (virtual file tree). Sorted by path, so iteration and writes are deterministic.
 */
class FileTree(files: Collection<GenFile> = emptyList()) {
    private val map = java.util.TreeMap<String, GenFile>()
    init { files.forEach(::add) }

    val files: List<GenFile> get() = map.values.toList()
    val paths: List<String> get() = map.keys.toList()
    operator fun get(path: String): GenFile? = map[path]
    fun add(file: GenFile) {
        require(!file.path.startsWith("/") && !file.path.contains("..") && !file.path.contains('\\')) { "unsafe output path '${file.path}'" }
        require(map.put(file.path, file) == null) { "two templates produce '${file.path}'" }
    }
    fun addAll(other: FileTree) = other.files.forEach(::add)

    /**
     * Writes the tree below [dir]. Existing files keep their protected regions (`<lh:keep id=...>`); other content is
     * replaced. Returns the diagnostics (orphaned regions, which are appended to the file so no user code is lost).
     * Running twice with the same input leaves identical bytes.
     */
    fun writeTo(dir: Path): List<String> {
        val diags = ArrayList<String>()
        val root = dir.toAbsolutePath().normalize()
        for (f in files) {
            val target = root.resolve(f.path).normalize()
            require(target.startsWith(root)) { "path escapes output dir: ${f.path}" }
            Files.createDirectories(target.parent)
            var text = f.content
            if (Files.isRegularFile(target)) {
                val merged = ProtectedRegions.merge(text, Files.readString(target, StandardCharsets.UTF_8))
                text = merged.text
                merged.orphans.forEach { diags += "${f.path}: protected region '$it' no longer exists in the template; kept at the end of the file" }
            }
            if (!Files.isRegularFile(target) || Files.readString(target, StandardCharsets.UTF_8) != text) {
                Files.write(target, text.toByteArray(StandardCharsets.UTF_8))
            }
        }
        return diags
    }
}

/**
 * Protected regions (FR-GEN-O4). In generated source:
 * ```
 * // <lh:keep id=extra-headers>
 * ...your code survives regeneration...
 * // </lh:keep>
 * ```
 * The comment leader may be anything (`//`, `#`, `<!--`); only the `<lh:keep id=...>` / `</lh:keep>` tokens matter.
 */
object ProtectedRegions {
    private val open = Regex("""<lh:keep\s+id=([A-Za-z0-9_.\-]+)\s*>""")
    private const val CLOSE = "</lh:keep>"

    class Region(val id: String, val body: List<String>, val closeLine: String)
    class Merged(val text: String, val orphans: List<String>)

    fun parse(text: String): Map<String, Region> {
        val out = LinkedHashMap<String, Region>()
        val lines = text.split("\n")
        var i = 0
        while (i < lines.size) {
            val m = open.find(lines[i])
            if (m != null) {
                val id = m.groupValues[1]
                val body = ArrayList<String>()
                var j = i + 1
                while (j < lines.size && !lines[j].contains(CLOSE)) body += lines[j++]
                if (j < lines.size) { out.putIfAbsent(id, Region(id, body, lines[j])); i = j }
            }
            i++
        }
        return out
    }

    /** Keeps the region bodies from [existing] inside [generated]. Regions missing from the new output are appended. */
    fun merge(generated: String, existing: String): Merged {
        val old = parse(existing)
        if (old.isEmpty()) return Merged(generated, emptyList())
        val lines = generated.split("\n")
        val out = ArrayList<String>()
        val used = HashSet<String>()
        var i = 0
        while (i < lines.size) {
            val m = open.find(lines[i])
            out += lines[i]
            if (m != null) {
                val id = m.groupValues[1]
                var j = i + 1
                while (j < lines.size && !lines[j].contains(CLOSE)) j++
                val kept = old[id]
                if (kept != null && j < lines.size) {
                    out += kept.body; used += id
                } else if (j < lines.size) {
                    for (k in i + 1 until j) out += lines[k]
                }
                if (j < lines.size) { out += lines[j]; i = j }
            }
            i++
        }
        val orphans = old.keys.filter { it !in used }
        var text = out.joinToString("\n")
        if (orphans.isNotEmpty()) {
            if (!text.endsWith("\n")) text += "\n"
            for (id in orphans) {
                val r = old.getValue(id)
                text += "// <lh:keep id=$id>\n" + r.body.joinToString("\n") + (if (r.body.isEmpty()) "" else "\n") + r.closeLine + "\n"
            }
        }
        return Merged(text, orphans)
    }
}

@Serializable
data class TargetFile(val template: String, val output: String)

/** `target.yaml` of a generator: which templates produce which files, plus default options. */
@Serializable
data class TargetSpec(
    val name: String,
    val kind: String,
    val language: String = "",
    val title: String = "",
    val description: String = "",
    val options: Map<String, String> = emptyMap(),
    val files: List<TargetFile> = emptyList(),
    /** Optional `kind/name` of a built-in target whose templates are used for anything this target does not override. */
    val extends: String? = null,
)

/** Where templates come from. */
interface TemplateSource {
    fun read(path: String): String?
    /** Target ids (`kind/name`) this source defines. */
    fun targets(): List<String>
}

class ClasspathTemplates(private val loader: ClassLoader = ClasspathTemplates::class.java.classLoader) : TemplateSource {
    override fun read(path: String): String? =
        loader.getResourceAsStream("templates/$path")?.use { String(it.readAllBytes(), StandardCharsets.UTF_8) }?.replace("\r\n", "\n")

    override fun targets(): List<String> = read("targets.txt").orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
}

/** A user `generators/` directory: `generators/<kind>/<target>/target.yaml` + templates. Wins over built-in templates. */
class DirectoryTemplates(private val root: Path) : TemplateSource {
    private val base = root.toAbsolutePath().normalize()

    override fun read(path: String): String? {
        val p = base.resolve(path).normalize()
        if (!p.startsWith(base)) return null   // never read outside the generators directory
        return if (Files.isRegularFile(p)) Files.readString(p, StandardCharsets.UTF_8).replace("\r\n", "\n") else null
    }

    override fun targets(): List<String> {
        if (!Files.isDirectory(root)) return emptyList()
        val out = ArrayList<String>()
        Files.list(root).use { kinds ->
            kinds.filter { Files.isDirectory(it) }.sorted().forEach { k ->
                Files.list(k).use { ts -> ts.filter { Files.isRegularFile(it.resolve("target.yaml")) }.sorted().forEach { out += "${k.fileName}/${it.fileName}" } }
            }
        }
        return out
    }
}

/** First source that has the file wins (user dir before built-in). */
class LayeredTemplates(private val sources: List<TemplateSource>) : TemplateSource {
    override fun read(path: String): String? = sources.firstNotNullOfOrNull { it.read(path) }
    override fun targets(): List<String> = sources.flatMap { it.targets() }.distinct().sorted()
}

class GenerationException(message: String) : RuntimeException(message)

/**
 * Template based generator (JMustache). Same input always gives the same bytes: no clocks, no random values, no
 * environment access; maps are insertion ordered and the output tree is sorted.
 */
class Generator(private val templates: TemplateSource = ClasspathTemplates()) {
    constructor(userGeneratorsDir: Path?) : this(
        if (userGeneratorsDir != null && Files.isDirectory(userGeneratorsDir)) LayeredTemplates(listOf(DirectoryTemplates(userGeneratorsDir), ClasspathTemplates())) else ClasspathTemplates(),
    )

    private companion object { val SAFE_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*") }

    fun targets(kind: String? = null): List<String> = templates.targets().filter { kind == null || it.startsWith("$kind/") }

    fun spec(kind: String, target: String): TargetSpec {
        if (!SAFE_NAME.matches(kind) || !SAFE_NAME.matches(target)) throw GenerationException("invalid $kind target name '$target'")
        val text = templates.read("$kind/$target/target.yaml") ?: throw GenerationException("unknown $kind target '$target' (available: ${targets(kind).joinToString { it.substringAfter('/') }})")
        return LhYaml.decode(TargetSpec.serializer(), text)
    }

    /** Default options of a target (including those of the target it extends); explicit options override them. */
    fun options(kind: String, target: String, overrides: Map<String, String> = emptyMap()): Map<String, String> {
        val spec = spec(kind, target)
        val out = LinkedHashMap<String, String>()
        spec.extends?.let { out += options(it.substringBefore('/'), it.substringAfter('/')) }
        out += spec.options; out += overrides
        return out
    }

    /** Renders every file of the target with [context] (plus `options`, overridden by [options]). */
    fun generate(kind: String, target: String, context: Map<String, Any?>, options: Map<String, String> = emptyMap()): FileTree {
        val spec = spec(kind, target)
        val dirs = listOfNotNull(spec.extends).plus("$kind/$target")
        val merged = LinkedHashMap<String, Any?>(context)
        val opts = LinkedHashMap<String, String>()
        spec.extends?.let { opts += spec(it.substringBefore('/'), it.substringAfter('/')).options }
        opts += spec.options; opts += options
        merged["option"] = opts
        opts.forEach { (k, v) -> merged.putIfAbsent(k, v) }
        val compiler = compiler { name -> dirs.reversed().firstNotNullOfOrNull { templates.read("$it/$name") } }
        val tree = FileTree()
        val files = (spec.extends?.let { spec(it.substringBefore('/'), it.substringAfter('/')).files }.orEmpty())
            .filter { base -> spec.files.none { it.output == base.output } } + spec.files
        for (f in files) {
            val src = dirs.reversed().firstNotNullOfOrNull { templates.read("$it/${f.template}") }
                ?: throw GenerationException("template '${f.template}' of $kind/$target not found")
            val out = try { compiler.compile(src).execute(merged) } catch (e: Exception) { throw GenerationException("$kind/$target/${f.template}: ${e.message}") }
            val path = compiler.compile(f.output).execute(merged)
            tree.add(GenFile(path, normalize(out)))
        }
        return tree
    }

    internal fun compiler(loader: (String) -> String?): Mustache.Compiler =
        Mustache.compiler().escapeHTML(false).defaultValue("").standardsMode(false)
            .withLoader { name -> java.io.StringReader(loader(name) ?: loader("$name.mustache") ?: throw GenerationException("partial '$name' not found")) }

    /** LF only, no trailing whitespace on lines, exactly one final newline. */
    internal fun normalize(text: String): String =
        text.replace("\r\n", "\n").split("\n").joinToString("\n") { it.trimEnd() }.trimEnd('\n') + "\n"
}

internal fun lambda(f: (String) -> String): Mustache.Lambda = object : Mustache.Lambda {
    override fun execute(frag: Template.Fragment, out: Writer) { out.write(f(frag.execute())) }
}
