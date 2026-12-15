package lh.script.api

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.serialization.json.JsonPrimitive

/** Thrown when a script requires something that cannot be embedded (missing file, path traversal, size limits). */
class ModuleResolutionException(message: String) : RuntimeException(message)

/**
 * Assembles the single JS source handed to the engine: bootstrap + polyfills + chai + `lh` API + the bundled/local
 * modules the script (statically) requires + compat shims + the user's script in an async function.
 *
 * `require()` is synchronous in scripts, but host calls are async, so modules cannot be fetched lazily at run time.
 * Instead, `require('literal')` calls are found by static scan (also transitively inside bundled and local modules)
 * and embedded up front. Dynamic `require(variable)` therefore only works for modules that are also required
 * somewhere as a string literal. Local modules are confined to [SessionOptions.collectionRoot] (symlink-safe).
 */
internal class ScriptBundle private constructor(val source: String, val userStartLine: Int) {
    companion object {
        private const val MAX_MODULES = 200
        private const val MAX_MODULE_BYTES = 1_048_576L
        private val REQUIRE = Regex("""\brequire\s*\(\s*(["'`])([^"'`\n]+)\1\s*\)""")

        /** Bundled module name -> resource file (without `.js`) in `js/modules/`. Aliases share a resource. */
        private val BUILTIN: Map<String, String> = linkedMapOf(
            "lodash" to "lodash", "uuid" to "uuid", "dayjs" to "dayjs", "moment" to "dayjs", "crypto-js" to "crypto-js",
            "ajv" to "ajv", "tv4" to "tv4", "xml2js" to "xml2js", "csv-parse" to "csv-parse", "csv-parse/sync" to "csv-parse",
            "querystring" to "querystring", "url" to "url", "buffer" to "buffer", "chai" to "chai", "assert" to "assert",
            "assert/strict" to "assert", "util" to "util", "path" to "path", "path/posix" to "path", "events" to "events", "crypto" to "crypto",
        )

        /** Globals provided lazily by the compat shims -> the module they pull in. Embedded only if the script mentions them. */
        private val SHIM_GLOBALS: List<Triple<Compat, Regex, List<String>>> = listOf(
            Triple(Compat.PM, Regex("""(?<![\w$.])_\s*[.(]"""), listOf("lodash")),
            Triple(Compat.PM, Regex("""\bCryptoJS\b"""), listOf("crypto-js")),
            Triple(Compat.PM, Regex("""\btv4\b"""), listOf("tv4")),
            Triple(Compat.PM, Regex("""\bmoment\b"""), listOf("dayjs")),
            Triple(Compat.PM, Regex("""\bxml2Json\b"""), listOf("xml2js")),
            Triple(Compat.PM, Regex("""\bjsonSchema\b|\bAjv\b"""), listOf("ajv")),
            Triple(Compat.BRU, Regex("""(?<![\w$.])_\s*[.(]"""), listOf("lodash")),
        )

        private val cache = java.util.concurrent.ConcurrentHashMap<String, String>()
        private fun resource(path: String): String = cache.getOrPut(path) {
            (ScriptBundle::class.java.getResourceAsStream("/js/$path") ?: error("missing script resource js/$path"))
                .use { String(it.readAllBytes(), Charsets.UTF_8) }
        }

        fun build(userScript: String, ctxJsonObject: String, options: SessionOptions, context: ScriptContext): ScriptBundle {
            // ---- find modules to embed
            val c = Collector(options)
            val userDir = context.scriptDir.ifBlank { "/" }
            c.scan(userScript, userDir)
            for ((compat, re, mods) in SHIM_GLOBALS) if (compat in options.compat && re.containsMatchIn(userScript)) mods.forEach(c::addBuiltin)
            if (Compat.PM in options.compat && "jsonSchema" in userScript) c.addBuiltin("ajv")
            val builtin = c.builtin
            val local = c.local

            // ---- assemble
            val sb = StringBuilder(160_000)
            fun part(name: String, body: String) { sb.append(";(function(){\n").append(body).append("\n}).call(globalThis); // ").append(name).append('\n') }
            sb.append(HEADER.replace("__CTX__", ctxJsonObject)).append('\n')
            part("polyfills", resource("polyfills.js")); part("chai", resource("chai.js")); part("lh", resource("lh.js"))
            val registered = HashMap<String, String>() // resource -> first registered name
            for (name in builtin) {
                val res = BUILTIN.getValue(name)
                val first = registered[res]
                if (first != null) sb.append("__lhi.modules[").append(JsonPrimitive(name)).append("] = __lhi.modules[").append(JsonPrimitive(first)).append("];\n")
                else { registered[res] = name; sb.append("__lhi.modules[").append(JsonPrimitive(name)).append("] = function(module, exports, require, __filename, __dirname){\n").append(resource("modules/$res.js")).append("\n};\n") }
            }
            for ((key, text) in local) {
                sb.append("__lhi.modules[").append(JsonPrimitive(key)).append("] = function(module, exports, require, __filename, __dirname){\n")
                sb.append(if (key.endsWith(".json")) "module.exports = $text;" else text).append("\n};\n")
            }
            if (Compat.PM in options.compat) part("shim:pm", resource("shims/pm.js"))
            if (Compat.BRU in options.compat) part("shim:bru", resource("shims/bru.js"))
            sb.append("__lhi.finish(async function(){\n")
            val userStartLine = sb.count { it == '\n' } + 1
            sb.append(userScript).append("\n})\n")
            return ScriptBundle(sb.toString(), userStartLine)
        }

        private class Collector(val options: SessionOptions) {
            val builtin = linkedSetOf<String>()
            val local = linkedMapOf<String, String>() // key ("/dir/file.js") -> source
            private val seen = HashSet<String>()

            fun addBuiltin(name: String) {
                if (!seen.add(name)) return
                val res = BUILTIN[name] ?: return
                builtin += name
                scan(resource("modules/$res.js"), "/")
            }

            fun scan(src: String, dir: String) {
                for (m in REQUIRE.findAll(src)) {
                    val spec = m.groupValues[2].removePrefix("node:")
                    if (spec.startsWith("./") || spec.startsWith("../") || spec.startsWith("/")) {
                        val (key, text) = resolveLocal(spec, dir, options) ?: continue
                        if (key in local) continue
                        if (local.size >= MAX_MODULES) throw ModuleResolutionException("too many local modules (limit $MAX_MODULES)")
                        local[key] = text
                        scan(text, key.substringBeforeLast('/', "/").ifEmpty { "/" })
                    } else addBuiltin(spec)
                }
            }
        }

        private const val HEADER = """(function(){
  const raw = globalThis.__lhh, ctx = globalThis.__lh;
  delete globalThis.__lhh; delete globalThis.__lh; delete globalThis.bindings;
  const tok = ctx.token, H = {};
  for (const k of Object.keys(raw)) H[k] = (...a) => raw[k](tok, ...a);
  ctx.token = undefined;
  Object.defineProperty(globalThis, '__lhi', { value: { H, ctx, modules: Object.create(null), startedAt: Date.now() }, configurable: true, enumerable: false, writable: true });
})();"""

        /** Resolves `spec` relative to [dir] inside the collection root; returns (key, source) or throws. */
        internal fun resolveLocal(spec: String, dir: String, options: SessionOptions): Pair<String, String>? {
            val root = options.collectionRoot ?: throw ModuleResolutionException("require('$spec'): relative modules need a collection root")
            val segs = ArrayList<String>()
            val joined = if (spec.startsWith("/")) spec else "$dir/$spec"
            for (s in joined.split('/')) when (s) { "", "." -> {}; ".." -> if (segs.isEmpty()) throw ModuleResolutionException("require('$spec'): path escapes the collection folder") else segs.removeLast(); else -> segs += s }
            val realRoot = root.toRealPath()
            val base = "/" + segs.joinToString("/")
            for (cand in listOf(base, "$base.js", "$base.json", "$base/index.js")) {
                val p = realRoot.resolve(cand.removePrefix("/")).normalize()
                if (!p.startsWith(realRoot)) throw ModuleResolutionException("require('$spec'): path escapes the collection folder")
                if (!Files.isRegularFile(p)) continue
                val real = p.toRealPath()
                if (!real.startsWith(realRoot)) throw ModuleResolutionException("require('$spec'): symlink escapes the collection folder")
                if (Files.size(real) > MAX_MODULE_BYTES) throw ModuleResolutionException("require('$spec'): file too large (limit $MAX_MODULE_BYTES bytes)")
                return cand to String(Files.readAllBytes(real), Charsets.UTF_8)
            }
            throw ModuleResolutionException("Cannot find module '$spec' in the collection folder")
        }
    }
}
