package lh.vars

/**
 * What each [Scope] means to a person: where it is stored, who can change it, how long it lives. The single source of the
 * "Scopes, lifetime and precedence" table in docs/variables.md (a test compares them) and of the texts the desktop app shows.
 */
data class ScopeDoc(val scope: Scope, val storedIn: String, val changedBy: String, val lifetime: String, val summary: String)

object ScopeDocs {
    val all: List<ScopeDoc> = listOf(
        ScopeDoc(Scope.GLOBAL, "the globals file in the application configuration folder", "you (Variables tab), the variable popover, scripts (`lh.globals.set`, `pm.globals.set`, `bru.setGlobalEnvVar`) unless switched off in Preferences", "saved; every collection, every start", "Your own variables, the same in every collection. Lowest precedence."),
        ScopeDoc(Scope.COLLECTION, "`lighthouse.yaml` of the collection", "you (collection settings), the variable popover, scripts for the running session only", "saved with the collection", "Defaults for every request in the collection."),
        ScopeDoc(Scope.ENVIRONMENT, "`environments/<name>.env.yaml` (secrets encrypted next to it)", "you (environment editor), the variable popover, scripts for the running session only", "saved with the collection; the active one applies", "Values that differ per target (dev, staging, prod)."),
        ScopeDoc(Scope.FOLDER, "`_folder.yaml` of each folder", "you (folder settings), the variable popover", "saved with the collection; the innermost folder wins", "Values for the requests below one folder."),
        ScopeDoc(Scope.REQUEST, "the request file", "you (request Variables tab), the variable popover", "saved with the request", "Values for one request only."),
        ScopeDoc(Scope.RUNTIME, "memory only", "scripts (`variables.set`, `pm.variables.set`, `bru.setVar`), negotiation session exports, the popover", "until the app closes (a CLI run: until it ends)", "Temporary values produced while working, such as tokens read from a response."),
        ScopeDoc(Scope.ITERATION_DATA, "the data file of a runner or `lh run --data` run", "the data file", "one iteration of a run (collection runner and `lh run` only)", "The current row of the iteration data. Highest precedence."),
    )

    fun of(scope: Scope): ScopeDoc = all.first { it.scope == scope }

    /** Scopes from highest to lowest precedence, e.g. `iteration data › runtime › request › ...` */
    fun legend(): String = Scope.entries.asReversed().joinToString(" › ") { it.label }

    /** The table of docs/variables.md, highest precedence first. */
    fun markdownTable(): String = buildString {
        appendLine("| Precedence | Scope | Stored in | Changed by | Lifetime |")
        appendLine("|---|---|---|---|---|")
        Scope.entries.asReversed().forEachIndexed { i, s ->
            val d = of(s)
            appendLine("| ${i + 1}${if (i == 0) " (wins)" else if (i == Scope.entries.lastIndex) " (loses)" else ""} | **${s.label}** | ${d.storedIn} | ${d.changedBy} | ${d.lifetime} |")
        }
    }.trimEnd()
}
