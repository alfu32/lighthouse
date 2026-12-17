package lh.app.vm

import lh.model.SqlDefaults
import lh.sql.SqlMasking
import lh.storage.EffectiveSql
import lh.storage.SqlField
import lh.storage.SqlInheritance
import lh.storage.SqlLevel
import lh.storage.SqlOrigin
import java.nio.file.Path

/** One place a connection can be saved as a default: the collection's or a folder's Database settings. */
data class SqlScopeTarget(val root: Path, val folderPath: String, val label: String) {
    val isCollection: Boolean get() = folderPath.isEmpty()
}

/**
 * Plain Kotlin helpers of the "Database" settings (FR-SQL-07): what a collection or folder resolves to, how an origin reads in the UI,
 * and writing a connection into a scope's defaults. The resolution itself is [SqlInheritance], shared with `lh run`.
 */
object SqlScopes {
    /** "from the collection", "from folder Orders", "set on this request", "not set"; "set here" when [o] is the level [here] being edited. */
    fun originText(o: SqlOrigin, here: SqlOrigin? = null): String = when {
        here != null && o.kind == here.kind && o.path == here.path && o.kind != SqlOrigin.Kind.NONE -> "set here"
        o.kind == SqlOrigin.Kind.REQUEST -> "set on this request"
        o.kind == SqlOrigin.Kind.FOLDER -> "from ${o.label}"
        o.kind == SqlOrigin.Kind.COLLECTION -> "from the collection"
        else -> "not set"
    }

    /** The chain (collection first) down to [folderPath] inclusive; this level's defaults are [draft] (the unsaved ones of its settings tab). */
    fun chainAt(controller: AppController, root: Path, folderPath: String, draft: SqlDefaults?): List<SqlLevel> {
        val oc = controller.workspace.collection(root)
        val config = oc?.loaded?.config ?: lh.storage.CollectionConfig(name = "")
        val folders = if (folderPath.isEmpty() || oc == null) emptyList() else oc.loaded.folderChain("$folderPath/_").map { it.path to it.meta }
        val withDraft = if (folderPath.isEmpty()) config.copy(sql = draft)
            else config
        val metas = if (folderPath.isEmpty()) folders else folders.map { (p, m) -> p to if (p == folderPath) m.copy(sql = draft) else m }
        return SqlInheritance.chain(withDraft, metas)
    }

    /** What an empty request created at this level would resolve to (the "Effective here" line of the settings tab). */
    fun effectiveAt(controller: AppController, root: Path, folderPath: String, draft: SqlDefaults?): EffectiveSql =
        SqlInheritance.effectiveAt(chainAt(controller, root, folderPath, draft))

    /** What a request at this level gets from the levels ABOVE it (this level's own defaults left out): the built-in defaults when nothing is set there. */
    fun effectiveAbove(controller: AppController, root: Path, folderPath: String): EffectiveSql =
        SqlInheritance.effectiveAt(chainAt(controller, root, folderPath, null).dropLast(1))

    fun hereOrigin(controller: AppController, root: Path, folderPath: String): SqlOrigin =
        if (folderPath.isEmpty()) SqlOrigin.COLLECTION else chainAt(controller, root, folderPath, null).last().origin

    /** Masks a literal password; a `{{reference}}` is shown as written. */
    fun passwordText(p: String): String = if (p.contains("{{")) p else "••••••"

    /**
     * The one-line "Effective here: ..." summary. [resolve] expands `{{variables}}` of the connection (the scope's variables); the URL is masked.
     * Each part says where it comes from, relative to the level being edited.
     */
    fun summary(e: EffectiveSql, here: SqlOrigin?, resolve: (String) -> String): String {
        val s = e.spec
        fun where(f: SqlField) = originText(e.origin(f), here)
        val parts = mutableListOf<String>()
        if (s.connection.isBlank()) parts += "no connection yet"
        else parts += SqlMasking.maskUrl(resolve(s.connection).trim()).ifBlank { s.connection } + " (${where(SqlField.CONNECTION)})"
        if (s.user.isNotBlank()) parts += "user ${resolve(s.user)} (${where(SqlField.USER)})"
        if (s.password.isNotBlank()) parts += "password ${passwordText(s.password)} (${where(SqlField.PASSWORD)})"
        s.maxRows?.let { parts += "row limit $it (${where(SqlField.MAX_ROWS)})" }
        s.timeoutSeconds?.let { parts += "timeout $it s (${where(SqlField.TIMEOUT)})" }
        if (s.readOnly == true) parts += "read-only (${where(SqlField.READ_ONLY)})"
        s.transaction?.let { parts += "transaction $it (${where(SqlField.TRANSACTION)})" }
        return parts.joinToString("  ·  ")
    }

    /** The scopes a connection can be saved to from [tab] (its collection and its folder) or from an open settings tab. */
    fun targetsFor(controller: AppController, tab: RequestTabModel?, scope: ScopeSettingsModel?): List<SqlScopeTarget> {
        if (scope != null) return listOf(SqlScopeTarget(scope.root, scope.folderPath, (if (scope.isCollection) "this collection's" else "folder ${scope.title}'s") + " Database settings"))
        val root = tab?.collectionRoot ?: return emptyList()
        val out = mutableListOf(SqlScopeTarget(root, "", "this collection's Database settings"))
        val folder = tab.path?.substringBeforeLast('/', "").orEmpty()
        if (folder.isNotEmpty()) {
            val name = runCatching { controller.workspace.repo.loadFolderMeta(root, folder).name }.getOrNull() ?: folder.substringAfterLast('/')
            out += SqlScopeTarget(root, folder, "folder $name's Database settings")
        }
        return out
    }

    /**
     * Writes connection, user and password (variable references, normally) into the Database defaults of [target]. An open settings tab takes
     * the values into its draft; it is saved at once when it had no other unsaved edits, otherwise the user saves it. Returns a message for the user.
     */
    fun setDefaults(controller: AppController, target: SqlScopeTarget, connection: String, user: String, password: String): String {
        val open = controller.scopeTabs.find(target.root, target.folderPath)
        val model = open ?: ScopeSettingsModel(controller.workspace, target.root, target.folderPath)
        val wasDirty = model.dirty
        model.update { s -> s.copy(sql = (s.sql ?: SqlDefaults()).copy(connection = connection, user = user, password = password)) }
        if (wasDirty) return "set in the open settings tab: save it to keep it"
        if (!model.save()) return "could not save: ${model.state.value.error}"
        controller.variablesChanged()
        return "saved"
    }

    /** What a SQL request tab sees: [effective] (its own values over the defaults) and [inherited] (what it would get if it set nothing). */
    class TabView(val effective: EffectiveSql, val inherited: EffectiveSql)

    fun chainForTab(controller: AppController, tab: RequestTabModel): List<SqlLevel> {
        val oc = tab.collectionRoot?.let(controller.workspace::collection)
        val config = oc?.loaded?.config ?: lh.storage.CollectionConfig(name = "")
        val path = tab.path
        val folders = if (oc != null && path != null) oc.loaded.folderChain(path).map { it.path to it.meta } else emptyList()
        return SqlInheritance.chain(config, folders)
    }

    /** Null for a request without a SQL block. */
    fun viewFor(controller: AppController, tab: RequestTabModel): TabView? {
        val draft = tab.draft
        if (draft.protocol != "sql" || draft.sql == null) return null
        val chain = chainForTab(controller, tab)
        return TabView(SqlInheritance.effective(draft, chain), SqlInheritance.effective(draft.copy(sql = lh.model.SqlSpec()), chain))
    }

    /** Opens the settings tab of the collection or folder [origin] names, on its Database tab. */
    fun openSettings(controller: AppController, root: Path, origin: SqlOrigin): ScopeSettingsModel? {
        if (!origin.inherited) return null
        val m = controller.scopeTabs.open(root, if (origin.kind == SqlOrigin.Kind.FOLDER) origin.path else "")
        m.showSection("Database")
        return m
    }
}
