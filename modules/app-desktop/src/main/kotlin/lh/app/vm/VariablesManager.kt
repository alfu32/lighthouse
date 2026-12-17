package lh.app.vm

import lh.model.Environment
import lh.model.KeyValue
import lh.model.LhYaml
import lh.vars.Scope
import lh.vars.ScopeDocs
import java.nio.file.Files
import java.nio.file.Path

/** One scope as listed on the left of the Variables tab. [id] is stable across refreshes (`runtime`, `folder:orders`, `environment:dev`...). */
data class ScopeEntry(
    val id: String,
    val scope: Scope,
    val label: String,
    /** One line: where it is stored and how long it lives. */
    val detail: String,
    val count: Int,
    /** False for scopes that exist only while a run is in progress (iteration data) or have no place to write to (no environment selected). */
    val editable: Boolean = true,
    val folderPath: String? = null,
    val envName: String? = null,
)

/** What the Variables tab looks at: a collection, a folder of it, or a request. */
data class ContextChoice(val id: String, val label: String, val folderPath: String? = null, val tab: RequestTabModel? = null)

/** One line of the Resolved view. [entryId] is the scope entry that defines the winning value (for "go to scope"). */
data class ResolvedRow(val name: String, val info: VarInfo, val entryId: String?)

/**
 * Headless model of the Variables tab ("what is defined where, and what wins"). It looks at one collection and one context in it
 * (the collection, a folder, or an open request) and answers through the same pieces the editors use: [VariableInspector] for what
 * wins and what is shadowed, and the owning stores for edits (a settings tab's draft when open, the request tab's draft, the
 * environment file, the globals file, memory for runtime). Plain Kotlin, no Swing.
 */
class VariablesManager(private val controller: AppController) {
    @Volatile var root: Path? = controller.activeTab.value?.collectionRoot ?: controller.workspace.activeRoot.value
        private set
    @Volatile var context: ContextChoice = ContextChoice("collection", "Collection")
        private set
    /** An environment other than the active one that the tab shows in its environment scope (the sidebar's Variables tree opened it); null: the active one. */
    @Volatile var envOverride: String? = null
        private set

    init {
        controller.activeTab.value?.takeIf { it.collectionRoot == root }?.let { t -> context = ContextChoice("request:${t.key}", requestLabel(t), tab = t) }
    }

    private fun requestLabel(t: RequestTabModel) = "Request: " + t.state.value.title

    /** Looks at the active collection and the request that is active now (the Variables tab was opened or brought forward). */
    fun focusActive() {
        envOverride = null
        val t = controller.activeTab.value
        root = t?.collectionRoot ?: controller.workspace.activeRoot.value
        context = if (t != null && t.collectionRoot == root) ContextChoice("request:${t.key}", requestLabel(t), tab = t) else ContextChoice("collection", "Collection")
    }

    /** Looks at a scope picked in the sidebar: [r] (null keeps the current collection), a folder context when [folder] is set, and [env] in the environment scope. */
    fun focusScope(r: Path?, folder: String?, env: String?) {
        if (r != null) root = r
        context = if (folder != null) ContextChoice("folder:$folder", "Folder: $folder", folderPath = folder) else ContextChoice("collection", "Collection")
        envOverride = env
    }

    fun setRoot(r: Path?) {
        if (r == root) return
        envOverride = null
        root = r
        context = ContextChoice("collection", "Collection")
    }

    /** The collection itself, its folders, and the open requests of it. */
    fun contexts(): List<ContextChoice> {
        val r = root ?: return emptyList()
        return buildList {
            add(ContextChoice("collection", "Collection"))
            controller.workspace.folders(r).forEach { add(ContextChoice("folder:$it", "Folder: $it", folderPath = it)) }
            controller.tabs.value.filter { it.collectionRoot == r }.forEach { add(ContextChoice("request:${it.key}", requestLabel(it), tab = it)) }
        }
    }

    fun select(c: ContextChoice) { context = c }

    /** The context is gone (request tab closed, folder deleted): fall back to the collection. */
    fun validate() { if (contexts().none { it.id == context.id }) context = ContextChoice("collection", "Collection") }

    fun site(): VarSite? {
        validate()
        val r = root ?: return null
        val c = context
        return c.tab?.let { VarSite.OfRequest(it) } ?: VarSite.OfScope(r, c.folderPath, controller.scopeTabs.find(r, c.folderPath.orEmpty()))
    }

    fun inspector(): VariableInspector? = site()?.let { VariableInspector(controller, it) }

    // ---- scopes -------------------------------------------------------------------------------------------

    private fun folderChain(): List<String> {
        val r = root ?: return emptyList()
        val loaded = controller.workspace.collection(r)?.loaded ?: return emptyList()
        val c = context
        return when {
            c.tab?.path != null -> loaded.folderChain(c.tab.path!!).map { it.path }
            c.folderPath != null -> loaded.folderChain(c.folderPath + "/_").map { it.path }
            else -> emptyList()
        }
    }

    /** Scopes in precedence order, highest first; the folders of the context follow inner first. */
    fun scopes(): List<ScopeEntry> {
        validate()
        val r = root
        val active = r?.let(controller.workspace::activeEnvironmentName)
        val env = envOverride?.takeIf { o -> r != null && controller.workspace.collection(r)?.environments?.contains(o) == true } ?: active
        val out = ArrayList<ScopeEntry>()
        for (s in Scope.entries.asReversed()) {
            val doc = ScopeDocs.of(s)
            when (s) {
                Scope.ITERATION_DATA -> out += ScopeEntry("iteration", s, "Iteration data", "runner only: the data file's current row. Not editable here.", 0, editable = false)
                Scope.RUNTIME -> out += ScopeEntry("runtime", s, "Runtime", "memory only, until the app closes; set by scripts and sessions", controller.sessionVars.runtime().size)
                Scope.REQUEST -> context.tab?.let { t -> out += ScopeEntry("request", s, "Request", "saved in the request file", t.draft.vars.size) }
                Scope.FOLDER -> folderChain().asReversed().forEach { f -> out += ScopeEntry("folder:$f", s, "Folder \"$f\"", "saved in $f/_folder.yaml", rowsOfFolder(r, f).size, folderPath = f) }
                Scope.ENVIRONMENT -> out += if (env != null) ScopeEntry("environment:$env", s, "Environment \"$env\"", if (env == active) "saved in the environment file; the active one" else "saved in the environment file; not the active one", r?.let { loadEnv(it, env).size } ?: 0, envName = env)
                    else ScopeEntry("environment:", s, "Environment (none selected)", "pick an environment to edit its variables", 0, editable = false)
                Scope.COLLECTION -> out += ScopeEntry("collection", s, "Collection", "saved in lighthouse.yaml", rowsOfCollection(r).size)
                Scope.GLOBAL -> out += ScopeEntry("global", s, "Global", "saved in the globals file; all collections", controller.globals.rows().size)
            }
            check(doc.scope == s)
        }
        return out
    }

    fun entry(id: String): ScopeEntry? = scopes().firstOrNull { it.id == id }

    // ---- rows of one scope --------------------------------------------------------------------------------

    private fun loadEnv(r: Path, name: String): List<KeyValue> = controller.workspace.loadEnvironment(r, name)?.vars.orEmpty()

    private fun rowsOfFolder(r: Path?, folder: String): List<KeyValue> {
        r ?: return emptyList()
        controller.scopeTabs.find(r, folder)?.let { return it.draft.vars }
        return runCatching { controller.workspace.repo.loadFolderMeta(r, folder).vars }.getOrDefault(emptyList())
    }

    private fun rowsOfCollection(r: Path?): List<KeyValue> {
        r ?: return emptyList()
        controller.scopeTabs.find(r, "")?.let { return it.draft.vars }
        return controller.workspace.collection(r)?.loaded?.config?.vars.orEmpty()
    }

    fun rows(e: ScopeEntry): List<KeyValue> = when (e.scope) {
        Scope.RUNTIME -> controller.sessionVars.runtime().map { (k, v) -> KeyValue(k, v) }
        Scope.REQUEST -> context.tab?.draft?.vars.orEmpty()
        Scope.FOLDER -> rowsOfFolder(root, e.folderPath.orEmpty())
        Scope.ENVIRONMENT -> e.envName?.let { n -> root?.let { loadEnv(it, n) } }.orEmpty()
        Scope.COLLECTION -> rowsOfCollection(root)
        Scope.GLOBAL -> controller.globals.rows()
        Scope.ITERATION_DATA -> emptyList()
    }

    /** Replaces the variables of [e] through the owner's save path. Returns an error message, or null. */
    fun setRows(e: ScopeEntry, rows: List<KeyValue>): String? {
        val r = root
        val error: String? = try {
            when (e.scope) {
                Scope.RUNTIME -> { controller.sessionVars.replaceRuntime(rows); null }
                Scope.REQUEST -> { context.tab?.update { it.copy(vars = rows) }; null }
                Scope.FOLDER, Scope.COLLECTION -> if (r == null) "No collection." else writeScope(r, e.folderPath.orEmpty(), rows)
                Scope.ENVIRONMENT -> {
                    val name = e.envName ?: return "No environment is selected."
                    val ws = controller.workspace
                    ws.envRepo.save(r ?: return "No collection.", Environment(name, rows))
                    rows.forEach { controller.sessionVars.forgetEnvironment(r.toString(), name, it.key) }
                    ws.refreshEnvironments(r)
                    null
                }
                Scope.GLOBAL -> controller.globals.replaceAll(rows)
                Scope.ITERATION_DATA -> "Iteration data comes from the data file of a run."
            }
        } catch (ex: Exception) { ex.message ?: ex.toString() }
        controller.variablesChanged()
        return error
    }

    /** Collection ([folder] empty) or folder: into the open settings tab's draft when there is one (saved at once only when it had no unsaved edits), else the file. */
    private fun writeScope(r: Path, folder: String, rows: List<KeyValue>): String? {
        val open = controller.scopeTabs.find(r, folder)
        if (open != null) {
            val wasDirty = open.dirty
            open.update { it.copy(vars = rows) }
            if (!wasDirty && !open.save()) return open.state.value.error ?: "could not save the settings"
            return null
        }
        val ws = controller.workspace
        if (folder.isEmpty()) {
            val config = ws.collection(r)?.loaded?.config ?: return "collection is not open"
            ws.repo.saveConfig(r, config.copy(vars = rows))
            rows.forEach { controller.sessionVars.forgetCollection(r.toString(), it.key) }
        } else {
            val meta = ws.repo.loadFolderMeta(r, folder)
            ws.repo.saveFolderMeta(r, folder, meta.copy(vars = rows))
        }
        ws.reload(r)
        return null
    }

    // ---- resolved view ------------------------------------------------------------------------------------

    /** Every name visible from the context (dynamic generators excluded), filtered by [filter] (substring of name or scope). */
    fun resolved(filter: String = ""): List<ResolvedRow> {
        val insp = inspector() ?: return emptyList()
        val entries = scopes()
        val q = filter.trim().lowercase()
        return insp.context().names().sorted().mapNotNull { n ->
            val info = insp.inspect(n)
            if (!info.defined) return@mapNotNull null
            val entryId = entryOf(info, entries)
            if (q.isNotEmpty() && q !in n.lowercase() && q !in (info.origin?.label ?: "").lowercase() && info.value?.lowercase()?.contains(q) != true) return@mapNotNull null
            ResolvedRow(n, info, entryId)
        }
    }

    private fun entryOf(info: VarInfo, entries: List<ScopeEntry>): String? = when (info.origin) {
        VarOrigin.RUNTIME -> "runtime"
        VarOrigin.REQUEST -> entries.firstOrNull { it.scope == Scope.REQUEST }?.id
        VarOrigin.FOLDER -> entries.firstOrNull { it.scope == Scope.FOLDER && it.folderPath == info.editTarget?.folderPath }?.id ?: entries.firstOrNull { it.scope == Scope.FOLDER }?.id
        VarOrigin.ENVIRONMENT -> entries.firstOrNull { it.scope == Scope.ENVIRONMENT && it.envName != null }?.id
        VarOrigin.COLLECTION -> "collection"
        VarOrigin.GLOBAL -> "global"
        VarOrigin.ITERATION_DATA -> "iteration"
        else -> null
    }

    /**
     * Names the request of the context uses that nothing defines (for a SQL request that includes its inherited connection). For a collection or folder
     * context: the names its Database settings use, seen from that level.
     */
    fun unresolvedUsed(): Set<String> {
        val t = context.tab
        if (t != null) return runCatching { controller.prepare(t).unresolved }.getOrDefault(emptySet())
        val r = root ?: return emptySet()
        return runCatching {
            val d = controller.scopeTabs.find(r, context.folderPath.orEmpty())?.draft?.sql
                ?: controller.workspace.collection(r)?.loaded?.let { c -> if (context.folderPath.isNullOrEmpty()) c.config.sql else (c.find(context.folderPath!!) as? lh.storage.FolderItem)?.meta?.sql }
            val text = lh.storage.SqlInheritance.referencedText(d).filter { "{{" in it }.joinToString("\n")
            if (text.isBlank()) emptySet() else controller.frozenScopeVariables(r, context.folderPath?.ifEmpty { null }).interpolate(text).let { (it.unresolved + it.cyclic).toSet() }
        }.getOrDefault(emptySet())
    }

    // ---- runtime ------------------------------------------------------------------------------------------

    fun runtimeEntries(): Map<String, RuntimeEntry> = controller.sessionVars.runtimeEntries()

    fun removeRuntime(name: String) { controller.sessionVars.removeRuntime(name); controller.variablesChanged() }

    fun clearRuntime() { controller.sessionVars.clearRuntime(); controller.variablesChanged() }

    // ---- moving values between scopes ---------------------------------------------------------------------

    /** Scopes a value can be written to from here (the popover's list), without [exclude]. */
    fun targets(exclude: VarOrigin? = null): List<VarTarget> = inspector()?.targets().orEmpty().filter { it.origin != exclude }

    /** Defines [name] = its resolved/raw value in [target]. With [move] the definition in [from] is removed afterwards. Returns an error message, or null. */
    fun copyTo(name: String, from: ScopeEntry?, target: VarTarget, move: Boolean): String? {
        val insp = inspector() ?: return "No collection."
        val rawRow = from?.let { rows(it).firstOrNull { r -> r.key == name } }
        val info = insp.inspect(name)
        val value = rawRow?.value ?: info.raw ?: info.value ?: return "$name has no value to copy."
        val result = insp.write(target, name, value, rawRow?.secret ?: info.secret.takeIf { it })
        if (result is VarWrite.Failed) return result.message
        if (move && from != null) {
            when (from.scope) {
                Scope.RUNTIME -> removeRuntime(name)
                Scope.ITERATION_DATA -> Unit
                else -> if (target.origin != from.scope.origin() || target.folderPath != from.folderPath) setRows(from, rows(from).filterNot { it.key == name })?.let { return it }
            }
        }
        controller.variablesChanged()
        return null
    }

    private fun Scope.origin(): VarOrigin = when (this) {
        Scope.GLOBAL -> VarOrigin.GLOBAL; Scope.COLLECTION -> VarOrigin.COLLECTION; Scope.ENVIRONMENT -> VarOrigin.ENVIRONMENT
        Scope.FOLDER -> VarOrigin.FOLDER; Scope.REQUEST -> VarOrigin.REQUEST; Scope.RUNTIME -> VarOrigin.RUNTIME; Scope.ITERATION_DATA -> VarOrigin.ITERATION_DATA
    }

    /** "Promote to…": a runtime value becomes a saved one in [target] and leaves the runtime scope. */
    fun promote(name: String, target: VarTarget): String? = copyTo(name, entry("runtime"), target, move = true)

    // ---- globals file ---------------------------------------------------------------------------------------

    val globalsFile: Path? get() = controller.globals.file

    /** Replaces the globals with the contents of an environment-shaped YAML [file] (the same format `lh run --globals` reads). */
    fun importGlobals(file: Path): String? = try {
        val env = LhYaml.decodeEnvironment(Files.readString(file))
        controller.globals.replaceAll(env.vars).also { controller.variablesChanged() }
    } catch (e: Exception) { "Cannot read ${file.fileName}: ${e.message?.lineSequence()?.firstOrNull() ?: e.javaClass.simpleName}" }

    /** Writes the globals as YAML to [file]. Secret values are NOT exported: they are written as empty placeholders. */
    fun exportGlobals(file: Path): String? = try {
        val rows = controller.globals.rows().map { if (it.secret) it.copy(value = "") else it }
        Files.writeString(file, LhYaml.encodeEnvironment(Environment("globals", rows)))
        null
    } catch (e: Exception) { e.message ?: e.toString() }
}
