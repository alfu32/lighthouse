package lh.app.vm

import lh.model.Scripts
import lh.script.api.ScriptLibraries
import lh.storage.FolderItem
import lh.storage.Item
import lh.storage.Layout
import lh.storage.RequestItem
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** What a sidebar tree row is. The Variables, Scripts and History trees share the shape: a Global node, then one node per open collection. */
enum class SKind { GLOBAL, COLLECTION, COLLECTION_VARS, ENVS, ENV, FOLDER, FOLDER_VARS, LIBS, LIB_DIR, LIB, SCRIPTS, PHASE, REQUEST, DAY, ENTRY }

/**
 * One row of a sidebar tree. [key] is stable across rebuilds (expanded state and selection are kept by it). [root] is the collection
 * (null for Global), [path] the folder / request path / environment name / phase, [file] a library file or directory.
 * [dim] rows are things that do not exist yet ("add…") or are hidden; [bold] marks the active environment and collections.
 */
data class SNode(
    val key: String,
    val kind: SKind,
    val label: String,
    val root: Path? = null,
    val path: String = "",
    val file: Path? = null,
    val detail: String = "",
    val bold: Boolean = false,
    val dim: Boolean = false,
    val marker: String? = null,
    val badge: String? = null,
    val children: List<SNode> = emptyList(),
    val data: Any? = null,
) {
    override fun toString() = label

    /** Every node below (and including) this one. */
    fun walk(): Sequence<SNode> = sequence { yield(this@SNode); children.forEach { yieldAll(it.walk()) } }
}

object SidebarTrees {
    const val VARIABLES = "variables"
    const val SCRIPTS = "scripts"
    const val HISTORY = "history"

    private fun k(root: Path?) = root?.toString() ?: "<global>"

    // ---- variables --------------------------------------------------------------------------------------------

    fun variables(c: AppController, showAllFolders: Boolean = false): List<SNode> {
        val out = ArrayList<SNode>()
        out += SNode("v:global", SKind.GLOBAL, "Global", detail = countText(c.globals.rows().size), bold = true)
        for (oc in c.workspace.collections.value) {
            val active = c.workspace.activeEnvironmentName(oc.root)
            val envs = oc.environments.map { n ->
                SNode("v:env:${oc.root}:$n", SKind.ENV, n, oc.root, n, bold = n == active, marker = if (n == active) "●" else null, detail = if (n == active) "active" else "")
            }
            val kids = ArrayList<SNode>()
            kids += SNode("v:cv:${oc.root}", SKind.COLLECTION_VARS, "Collection variables", oc.root, detail = countText(oc.loaded.config.vars.size))
            kids += SNode("v:envs:${oc.root}", SKind.ENVS, "Environments", oc.root, detail = envs.size.toString(), children = envs)
            fun folders(items: List<Item>): List<SNode> = items.filterIsInstance<FolderItem>().mapNotNull { f ->
                val sub = folders(f.children)
                val defines = f.meta.vars.isNotEmpty()
                if (!defines && sub.isEmpty() && !showAllFolders) return@mapNotNull null
                SNode("v:f:${oc.root}:${f.path}", SKind.FOLDER_VARS, f.name, oc.root, f.path, detail = if (defines) countText(f.meta.vars.size) else "", dim = !defines, children = sub)
            }
            kids += folders(oc.loaded.items)
            out += SNode("v:c:${oc.root}", SKind.COLLECTION, oc.name, oc.root, bold = true, children = kids)
        }
        return out
    }

    private fun countText(n: Int) = if (n == 0) "" else "$n"

    // ---- scripts ----------------------------------------------------------------------------------------------

    fun scripts(c: AppController, showAllFolders: Boolean = false, showRequestScripts: Boolean = false): List<SNode> {
        val out = ArrayList<SNode>()
        val g = c.globalScriptsDir
        out += SNode("s:global", SKind.GLOBAL, "Global", file = g, bold = true, detail = countText(ScriptLibraries.names(g).size), children = libTree(g, null, "", "s:g", ScriptLibraries.GLOBAL_KEY + "/", c))
        for (oc in c.workspace.collections.value) {
            val r = oc.root
            fun phaseNodes(scripts: Scripts, folder: String, req: String?, keyPrefix: String, onlyDefined: Boolean): List<SNode> =
                listOf("pre" to ("Pre-request" to scripts.pre), "post" to ("Post-response" to scripts.post), "tests" to ("Tests" to scripts.tests)).mapNotNull { (id, p) ->
                    val defined = !p.second.isNullOrBlank()
                    if (!defined && onlyDefined) null
                    else SNode("$keyPrefix:$id", SKind.PHASE, p.first, r, if (req != null) req else folder, detail = if (defined) lineCount(p.second!!) else "add…", dim = !defined, data = id)
                }
            fun requests(items: List<Item>, folder: String): List<SNode> = if (!showRequestScripts) emptyList() else items.filterIsInstance<RequestItem>().mapNotNull { q ->
                val ph = phaseNodes(q.request.scripts, folder, q.path, "s:rq:$r:${q.path}", onlyDefined = true)
                if (ph.isEmpty()) null else SNode("s:rq:$r:${q.path}", SKind.REQUEST, q.name, r, q.path, badge = lh.app.proto.Protocols.badge(q.request), children = ph)
            }
            fun folders(items: List<Item>): List<SNode> = items.filterIsInstance<FolderItem>().mapNotNull { f ->
                val sub = folders(f.children)
                val reqs = requests(f.children, f.path)
                val libDir = ScriptLibraries.libDirOf(r, "/" + f.path)
                val libs = libTree(libDir, r, f.path, "s:fl:$r:${f.path}", "/" + f.path, c)
                val ph = phaseNodes(f.meta.scripts, f.path, null, "s:fs:$r:${f.path}", onlyDefined = !showAllFolders)
                val defines = libs.isNotEmpty() || f.meta.scripts.let { !it.pre.isNullOrBlank() || !it.post.isNullOrBlank() || !it.tests.isNullOrBlank() }
                if (!defines && sub.isEmpty() && reqs.isEmpty() && !showAllFolders) return@mapNotNull null
                val kids = ArrayList<SNode>()
                if (libs.isNotEmpty() || showAllFolders) kids += SNode("s:libs:$r:${f.path}", SKind.LIBS, "Libraries", r, f.path, file = libDir, detail = countText(ScriptLibraries.names(libDir).size), children = libs)
                kids += ph; kids += sub; kids += reqs
                SNode("s:f:$r:${f.path}", SKind.FOLDER, f.name, r, f.path, file = libDir, dim = !defines, children = kids)
            }
            val libDir = ScriptLibraries.libDirOf(r, "/")
            val kids = ArrayList<SNode>()
            kids += SNode("s:libs:$r:", SKind.LIBS, "Libraries", r, "", file = libDir, detail = countText(ScriptLibraries.names(libDir).size), children = libTree(libDir, r, "", "s:cl:$r", "/", c))
            kids += SNode("s:cs:$r", SKind.SCRIPTS, "Collection scripts", r, children = phaseNodes(oc.loaded.config.scripts, "", null, "s:cs:$r", onlyDefined = false))
            kids += folders(oc.loaded.items)
            kids += requests(oc.loaded.items, "")
            out += SNode("s:c:$r", SKind.COLLECTION, oc.name, r, bold = true, children = kids)
        }
        return out
    }

    private fun lineCount(code: String) = code.lines().count { it.isNotBlank() }.let { "$it line${if (it == 1) "" else "s"}" }

    /** Library files and directories under [dir] as nodes (directories first). [scopeDir] is the key-space directory the libraries belong to (for shadow marks). */
    private fun libTree(dir: Path, root: Path?, folder: String, keyPrefix: String, scopeDir: String, c: AppController): List<SNode> {
        if (!Files.isDirectory(dir)) return emptyList()
        val visible = if (root != null) ScriptLibraries.visible(root, scopeDir, c.globalScriptsDir) else emptyList()
        fun build(d: Path): List<SNode> {
            val entries = Files.list(d).use { it.toList() }.sortedWith(compareBy({ !Files.isDirectory(it) }, { it.fileName.toString().lowercase() }))
            return entries.mapNotNull { p ->
                val n = p.fileName.toString()
                when {
                    n.startsWith(".") -> null
                    Files.isDirectory(p) -> SNode("$keyPrefix:d:${dir.relativize(p)}", SKind.LIB_DIR, n, root, folder, file = p, children = build(p))
                    n.endsWith(".js") || n.endsWith(".json") -> {
                        val name = ScriptLibraries.nameOf(dir, p)
                        val v = visible.firstOrNull { it.file == p || runCatching { Files.isSameFile(it.file, p) }.getOrDefault(false) }
                        val hides = if (root != null) visible.filter { it.name == name && it.file != p }.map { it.origin.label } else emptyList()
                        val (detail, dim) = when {
                            v?.shadowedBy != null -> "hidden by ${v.shadowedBy}" to true
                            hides.isNotEmpty() -> "shadows ${hides.distinct().joinToString(", ")} library" to false
                            else -> "" to false
                        }
                        SNode("$keyPrefix:f:${dir.relativize(p)}", SKind.LIB, n, root, folder, file = p, detail = detail, dim = dim, data = name)
                    }
                    else -> null
                }
            }
        }
        return build(dir)
    }

    // ---- history ----------------------------------------------------------------------------------------------

    /** Day heading of [at]: Today, Yesterday, or `Mon 14 Dec 2026`. */
    fun dayLabel(at: Long, now: Long, zone: ZoneId): String {
        val d = Instant.ofEpochMilli(at).atZone(zone).toLocalDate(); val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        return when (d) { today -> "Today"; today.minusDays(1) -> "Yesterday"; else -> d.format(DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.ENGLISH)) }
    }

    /** Entries grouped by day, newest first (entries are expected newest first). */
    fun groupByDay(entries: List<HistoryEntry>, now: Long, zone: ZoneId): List<Pair<String, List<HistoryEntry>>> =
        entries.sortedByDescending { it.at }.groupBy { Instant.ofEpochMilli(it.at).atZone(zone).toLocalDate() }.entries.sortedByDescending { it.key }
            .map { (d: LocalDate, l) -> dayLabel(l.first().at, now, zone) to l }

    fun history(c: AppController, filter: String = "", now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): List<SNode> {
        fun days(root: Path?, entries: List<HistoryEntry>): List<SNode> =
            groupByDay(HistoryStore.filter(entries, filter), now, zone).map { (label, list) ->
                SNode("h:d:${k(root)}:$label", SKind.DAY, label, root, detail = list.size.toString(), children = list.mapIndexed { i, e ->
                    SNode("h:e:${k(root)}:${e.at}:$i", SKind.ENTRY, e.request.name.ifBlank { e.address }, root, badge = e.badge, detail = e.address, data = e)
                })
            }
        val out = ArrayList<SNode>()
        val global = c.history.entriesOf(null)
        out += SNode("h:global", SKind.GLOBAL, "Global", bold = true, detail = countText(global.size), children = days(null, global))
        for (oc in c.workspace.collections.value) {
            val list = c.history.entriesOf(oc.root)
            out += SNode("h:c:${oc.root}", SKind.COLLECTION, oc.name, oc.root, bold = true, detail = countText(list.size), children = days(oc.root, list))
        }
        return out
    }
}
