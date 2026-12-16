package lh.app.vm

import lh.editor.Completion
import lh.editor.CompletionKind
import lh.editor.VariableState
import lh.model.Environment
import lh.model.KeyValue
import lh.vars.ResolvedVariables
import lh.vars.Scope
import lh.vars.VariableContext
import java.nio.file.Path

/** Where a variable's value comes from. [writable] origins are saved by the popover; the others are shown only. */
enum class VarOrigin(val label: String, val writable: Boolean) {
    GLOBAL("global", true),
    COLLECTION("collection", true),
    ENVIRONMENT("environment", true),
    FOLDER("folder", true),
    REQUEST("request", true),
    RUNTIME("runtime (until the app closes)", true),
    ITERATION_DATA("iteration data", false),
    DOTENV(".env file", false),
    PROCESS_ENV("process env", false),
    KEEPASS("KeePass", false),
    DYNAMIC("dynamic", false),
}

/** A place a variable can be written to. [folderPath] is set for [VarOrigin.FOLDER], [envName] for [VarOrigin.ENVIRONMENT]. */
data class VarTarget(val origin: VarOrigin, val label: String, val root: Path? = null, val envName: String? = null, val folderPath: String? = null)

/** A definition hidden by a higher-precedence one. */
data class VarShadow(val origin: VarOrigin, val detail: String, val value: String, val secret: Boolean)

/**
 * Everything the value popover shows about one `{{name}}`. [value] is the EXPANDED value (null for deferred sources, which are
 * never resolved by hovering), [raw] the expression as written (null when it equals [value]). [secret] values must be masked by the
 * view (see [display]).
 */
data class VarInfo(
    val name: String,
    val state: VariableState,
    val origin: VarOrigin?,
    val originDetail: String = "",
    val raw: String? = null,
    val value: String? = null,
    val secret: Boolean = false,
    val shadows: List<VarShadow> = emptyList(),
    /** The definition refers to something undefined or cyclic. */
    val problem: String? = null,
    /** Where Save writes the edited value; null = read-only source. */
    val editTarget: VarTarget? = null,
    /** An external source that is only asked when a request is sent (KeePass): [value] stays null. */
    val deferred: Boolean = false,
    val note: String? = null,
) {
    val defined: Boolean get() = origin != null

    /** [value] as the view shows it: masked unless [reveal] (and only secrets are masked). */
    fun display(reveal: Boolean): String = when {
        value == null -> ""
        secret && !reveal -> MASK
        else -> value
    }

    companion object { const val MASK = "••••••••" }
}

sealed interface VarWrite {
    data object Ok : VarWrite
    data class Failed(val message: String) : VarWrite
}

/** The place a `{{variable}}` is read in: a request tab, or the settings of a collection/folder ([model] = the open settings tab). */
sealed interface VarSite {
    val root: Path?
    data class OfRequest(val tab: RequestTabModel) : VarSite { override val root: Path? get() = tab.collectionRoot }
    data class OfScope(override val root: Path, val folderPath: String?, val model: ScopeSettingsModel? = null) : VarSite
}

/** Colour state of `{{name}}` against a frozen view; the one place that decides it (editors, tables, fields all use it). */
object VariableStates {
    fun of(name: String, vars: ResolvedVariables, session: KeePassSession?): VariableState {
        if (name.startsWith("kp:", ignoreCase = true)) return if (session != null && session.refState(name) != RefState.MISSING) VariableState.External else VariableState.Unresolved
        vars[name]?.let { return if (it.secret) VariableState.Secret else VariableState.Resolved }
        if (name.startsWith("$")) return if (vars.lookup(name) != null) VariableState.Dynamic else VariableState.Unresolved
        return if (vars.lookup(name) != null) VariableState.External else VariableState.Unresolved
    }
}

/**
 * Headless view-model behind the `{{variable}}` hover popover (and the `{{` completion): resolves a name against the shared
 * variable stack ([AppController.variableContext] for a request, [AppController.scopeVariableContext] for collection/folder
 * settings), reports where it comes from and what it shadows, and writes edits to the scope that defines it through the same
 * stores the variable editors use. Hovering never touches a vault: KeePass references are only described.
 */
class VariableInspector(private val controller: AppController, val site: VarSite) {

    private val root: Path? get() = site.root

    fun context(): VariableContext = when (val s = site) {
        is VarSite.OfRequest -> controller.variableContext(s.tab)
        is VarSite.OfScope -> controller.scopeVariableContext(s.root, s.folderPath?.ifEmpty { null }, s.model?.draft?.vars)
    }

    private fun session(): KeePassSession? = controller.secrets.session(root)

    /** Folder definitions visible here, outermost first (the deepest one that defines a name wins). */
    private fun folderChain(): List<lh.storage.FolderItem> {
        val r = root ?: return emptyList()
        val loaded = controller.workspace.collection(r)?.loaded ?: return emptyList()
        return when (val s = site) {
            is VarSite.OfRequest -> s.tab.path?.let(loaded::folderChain).orEmpty()
            is VarSite.OfScope -> s.folderPath?.takeIf { it.isNotEmpty() }?.let { loaded.folderChain("$it/_") }.orEmpty()
        }
    }

    private fun originOf(scope: Scope, name: String): Pair<VarOrigin, String> = when (scope) {
        Scope.GLOBAL -> VarOrigin.GLOBAL to ("global (saved, all collections)" + if (controller.globals.overlaid().contains(name)) " (changed by a script, not saved)" else "")
        Scope.COLLECTION -> VarOrigin.COLLECTION to ("collection" + if (root?.let { controller.sessionVars.collectionOverlaid(it.toString(), name) } == true) " (changed by a script, until the app closes)" else "")
        Scope.ENVIRONMENT -> {
            val env = controller.activeEnvironmentName(root)
            val scripted = root?.let { controller.sessionVars.environmentOverlaid(it.toString(), env, name) } == true
            VarOrigin.ENVIRONMENT to ("environment" + (env?.let { " \"$it\"" } ?: "") + if (scripted) " (changed by a script, until the app closes)" else "")
        }
        Scope.FOLDER -> {
            val f = definingFolder(name)
            VarOrigin.FOLDER to ("folder" + (f?.let { " \"$it\"" } ?: ""))
        }
        Scope.REQUEST -> VarOrigin.REQUEST to "this request"
        Scope.RUNTIME -> VarOrigin.RUNTIME to "runtime (until the app closes)"
        Scope.ITERATION_DATA -> VarOrigin.ITERATION_DATA to "iteration data"
    }

    private fun definingFolder(name: String): String? {
        val inChain = folderChain().lastOrNull { f -> f.meta.vars.any { it.enabled && it.key == name } }?.path
        if (inChain != null) return inChain
        // a scope editor with an unsaved draft: the folder being edited
        return (site as? VarSite.OfScope)?.folderPath?.takeIf { it.isNotEmpty() }
    }

    fun inspect(name: String): VarInfo {
        val ctx = context()
        val frozen = ctx.freeze()
        val session = session()
        // KeePass: described, never resolved by looking at it
        if (name.startsWith("kp:", ignoreCase = true)) {
            val note = when (session?.refState(name)) {
                null -> "No KeePass database is bound to this workspace."
                RefState.LOCKED -> "KeePass database is locked. It asks for the password when a request is sent."
                RefState.MISSING -> "Entry or field not found in ${session.database.fileName} (or ambiguous: use uuid:<uuid>)."
                RefState.RESOLVED -> "KeePass entry, click to resolve."
            }
            return VarInfo(name, VariableStates.of(name, frozen, session), VarOrigin.KEEPASS.takeIf { session != null }, "KeePass entry", deferred = session != null, note = note, secret = true)
        }
        val shadows = ctx.definitions(name).drop(1).map { v -> originOf(v.scope, name).let { (o, d) -> VarShadow(o, d, frozen.interpolate(v.value).text, v.secret) } }
        frozen[name]?.let { rv ->
            val (origin, detail) = originOf(rv.scope, name)
            val problem = if (rv.ok) null else "its definition refers to " + (rv.unresolved.map { "$it (not defined)" } + rv.cyclic.map { "$it (cycle)" }).joinToString(", ")
            val target = if (origin.writable) targetFor(origin, name) else null
            return VarInfo(
                name, if (rv.secret) VariableState.Secret else VariableState.Resolved, origin, detail,
                raw = rv.raw.takeIf { it != rv.value }, value = rv.value, secret = rv.secret, shadows = shadows, problem = problem, editTarget = target,
            )
        }
        if (name.startsWith("$")) {
            val v = frozen.lookup(name) ?: return undefined(name)
            return VarInfo(name, VariableState.Dynamic, VarOrigin.DYNAMIC, "dynamic", value = v.value, note = "Generated again for every request; this is the value of this preview.")
        }
        val ext = frozen.lookup(name)
        if (ext != null) {
            val processEnv = name.startsWith(lh.vars.ProcessEnvSource.PREFIX)
            return VarInfo(
                name, VariableState.External, if (processEnv) VarOrigin.PROCESS_ENV else VarOrigin.DOTENV,
                if (processEnv) "process environment" else ".env file of the collection", value = ext.value, secret = processEnv, shadows = shadows,
            )
        }
        return undefined(name)
    }

    private fun undefined(name: String): VarInfo {
        val note = if (name.startsWith(lh.vars.ProcessEnvSource.PREFIX)) "Process environment access is off for this collection (collection settings, Variables)." else null
        return VarInfo(name, VariableState.Unresolved, null, note = note)
    }

    // ---- targets ------------------------------------------------------------------------------------------

    /** The scopes a variable can be defined in from here, nearest (highest precedence) first. */
    fun targets(): List<VarTarget> = buildList {
        val r = root
        val s = site
        if (s is VarSite.OfRequest) add(VarTarget(VarOrigin.REQUEST, "this request", r))
        folderChain().asReversed().forEach { add(VarTarget(VarOrigin.FOLDER, "folder \"${it.path}\"", r, folderPath = it.path)) }
        if (s is VarSite.OfScope && !s.folderPath.isNullOrEmpty() && none { it.origin == VarOrigin.FOLDER && it.folderPath == s.folderPath }) {
            add(VarTarget(VarOrigin.FOLDER, "folder \"${s.folderPath}\"", r, folderPath = s.folderPath))
        }
        if (r != null) {
            controller.activeEnvironmentName(r)?.let { add(VarTarget(VarOrigin.ENVIRONMENT, "environment \"$it\"", r, envName = it)) }
            add(VarTarget(VarOrigin.COLLECTION, "collection", r))
        }
        add(VarTarget(VarOrigin.GLOBAL, "global (saved, all collections)"))
        add(VarTarget(VarOrigin.RUNTIME, "runtime (until the app closes)"))
    }

    private fun targetFor(origin: VarOrigin, name: String): VarTarget? = when (origin) {
        VarOrigin.FOLDER -> definingFolder(name)?.let { f -> VarTarget(VarOrigin.FOLDER, "folder \"$f\"", root, folderPath = f) }
        else -> targets().firstOrNull { it.origin == origin }
    }

    /** Where "Add to…" proposes to define a new variable: the active environment, else the collection, else global. */
    fun defaultAddTarget(): VarTarget = targets().let { t ->
        t.firstOrNull { it.origin == VarOrigin.ENVIRONMENT } ?: t.firstOrNull { it.origin == VarOrigin.COLLECTION } ?: t.first { it.origin == VarOrigin.GLOBAL }
    }

    // ---- writing ------------------------------------------------------------------------------------------

    /**
     * Writes [name] = [value] into [target] (updating the existing row, else adding one) through the stores the variable editors
     * use. Global values go to the globals file, runtime values stay in memory; everything else is a file or the request draft. [secret] null keeps
     * the existing flag. Open editors re-evaluate afterwards.
     */
    fun write(target: VarTarget, name: String, value: String, secret: Boolean? = null): VarWrite {
        if (name.isBlank()) return VarWrite.Failed("The variable needs a name.")
        val r = target.root ?: root
        return try {
            when (target.origin) {
                VarOrigin.GLOBAL -> controller.globals.upsert(name, value, secret)?.let { return VarWrite.Failed(it) }
                VarOrigin.RUNTIME -> controller.sessionVars.put(Scope.RUNTIME, name, value, "variable popover")
                VarOrigin.REQUEST -> (site as? VarSite.OfRequest ?: return VarWrite.Failed("Not inside a request.")).tab.update { it.copy(vars = upsert(it.vars, name, value, secret)) }
                VarOrigin.COLLECTION -> {
                    r ?: return VarWrite.Failed("No collection.")
                    writeScope(r, "", name, value, secret)
                    controller.sessionVars.forgetCollection(r.toString(), name)
                }
                VarOrigin.FOLDER -> {
                    r ?: return VarWrite.Failed("No collection.")
                    writeScope(r, target.folderPath.orEmpty(), name, value, secret)
                }
                VarOrigin.ENVIRONMENT -> {
                    r ?: return VarWrite.Failed("No collection.")
                    val env = target.envName ?: return VarWrite.Failed("No environment is selected.")
                    val ws = controller.workspace
                    val current = ws.loadEnvironment(r, env) ?: Environment(env)
                    ws.envRepo.save(r, current.copy(vars = upsert(current.vars, name, value, secret)))
                    controller.sessionVars.forgetEnvironment(r.toString(), env, name)
                    ws.refreshEnvironments(r)
                }
                else -> return VarWrite.Failed("${target.origin.label} values are read-only.")
            }
            controller.variablesChanged()
            VarWrite.Ok
        } catch (e: Exception) {
            VarWrite.Failed(e.message ?: e.toString())
        }
    }

    /** Collection ([folder] empty) or folder: through the open settings tab when there is one, else straight to the file. */
    private fun writeScope(root: Path, folder: String, name: String, value: String, secret: Boolean?) {
        val open = (site as? VarSite.OfScope)?.model?.takeIf { it.root == root && it.folderPath == folder } ?: controller.scopeTabs.find(root, folder)
        if (open != null) {
            val wasDirty = open.dirty
            open.update { it.copy(vars = upsert(it.vars, name, value, secret)) }
            // an untouched settings tab is saved right away; one with unsaved edits keeps them, and the change waits for its Save
            if (!wasDirty && !open.save()) error(open.state.value.error ?: "could not save the settings")
            return
        }
        val ws = controller.workspace
        if (folder.isEmpty()) {
            val config = ws.collection(root)?.loaded?.config ?: error("collection is not open")
            ws.repo.saveConfig(root, config.copy(vars = upsert(config.vars, name, value, secret)))
        } else {
            val meta = ws.repo.loadFolderMeta(root, folder)
            ws.repo.saveFolderMeta(root, folder, meta.copy(vars = upsert(meta.vars, name, value, secret)))
        }
        ws.reload(root)
    }

    private fun upsert(rows: List<KeyValue>, name: String, value: String, secret: Boolean?): List<KeyValue> {
        val i = rows.indexOfFirst { it.key == name && it.enabled }.takeIf { it >= 0 } ?: rows.indexOfFirst { it.key == name }
        return if (i >= 0) rows.toMutableList().also { it[i] = it[i].copy(value = value, enabled = true, secret = secret ?: it[i].secret) }
        else rows + KeyValue(name, value, true, secret ?: false)
    }

    // ---- KeePass (only on an explicit click) ----------------------------------------------------------------

    /** Resolves a `{{kp:...}}` reference NOW (the user clicked): null when the database is locked, missing or the entry is not found. */
    fun resolveKeePass(name: String): String? {
        val s = session() ?: return null
        if (s.isLocked) return null
        return runCatching { s.providers.asExternalSource().lookup(name) }.getOrNull()
    }

    // ---- completion ---------------------------------------------------------------------------------------

    /** One variable in scope, for the `{{` completion list. */
    data class Candidate(val name: String, val preview: String, val origin: String, val secret: Boolean)

    fun candidates(): List<Candidate> {
        val ctx = context()
        val frozen = ctx.freeze()
        val defined = frozen.variables.values.map { rv ->
            Candidate(rv.name, if (rv.secret) VarInfo.MASK else rv.value.take(60), originOf(rv.scope, rv.name).first.label, rv.secret)
        }
        val dynamic = ctx.dynamic.names().sorted().map { Candidate(it, "generated", "dynamic", false) }
        return defined.sortedBy { it.name.lowercase() } + dynamic.filter { d -> defined.none { it.name == d.name } }
    }

    fun completions(prefix: String, limit: Int = 60): List<Completion> {
        val p = prefix.lowercase()
        val all = candidates()
        val ranked = all.filter { it.name.lowercase().startsWith(p) } + all.filter { !it.name.lowercase().startsWith(p) && it.name.lowercase().contains(p) }
        return ranked.take(limit).map { Completion(it.name, it.name, CompletionKind.Variable, "${it.preview}  ·  ${it.origin}") }
    }
}
