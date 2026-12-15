package lh.app.ui

import lh.app.vm.AppController
import lh.app.vm.KeePassSession
import lh.app.vm.RefState
import lh.app.vm.VarSite
import lh.app.vm.VariableInspector
import lh.app.vm.VariableStates
import lh.editor.Completion
import lh.editor.HoverInfo
import lh.editor.HoverRequest
import lh.editor.VariableHook
import lh.editor.VariableState
import lh.vars.ResolvedVariables
import java.nio.file.Path

/**
 * `{{variable}}` highlighting and hover for ANY editor (request tabs, collection/folder settings), driven by one frozen
 * [ResolvedVariables] so every place agrees on what is defined. `{{kp:...}}` shows resolved / locked / missing and never the
 * value. Create one per editor group and call [apply] again whenever the variables or the KeePass session changed.
 */
class VariableSupport(
    private val variables: () -> ResolvedVariables,
    private val session: () -> KeePassSession? = { null },
) {
    private var invalidator: () -> Unit = {}

    /** Drops any cached evaluation (call after saving settings or switching the environment). */
    fun invalidate() = invalidator()

    /**
     * Where the value popover reads and writes (set by the owner of the editors); null = the hover shows a read-only, painted
     * summary. Create with [VariableInspector] for the tab or scope the editors belong to.
     */
    var inspector: VariableInspector? = null

    /** Colour state of `{{name}}` (resolved, unresolved, secret, dynamic, external): the one rule for every editor. */
    fun stateOf(name: String): VariableState = VariableStates.of(name, variables(), session())

    /** Variables in scope for the `{{` completion (needs [inspector]). */
    fun completions(prefix: String): List<Completion> = inspector?.completions(prefix).orEmpty()

    val hook: VariableHook = VariableHook(resolver = { name -> stateOf(name) })

    val hover: (HoverRequest) -> HoverInfo? = { r ->
        val vars = variables()
        val s = session()
        if (!r.isVariable) null
        else if (r.symbol.startsWith("kp:", ignoreCase = true)) {
            val ref = r.symbol.substringAfter(':')
            when (s?.refState(r.symbol)) {
                null -> HoverInfo(r.symbol, "No KeePass database is bound to this workspace.\nOpen the KeePass view to choose one.")
                RefState.RESOLVED -> HoverInfo(r.symbol, "••••••••  (value hidden)\nKeePass: $ref")
                RefState.LOCKED -> HoverInfo(r.symbol, "KeePass database is locked.\nIt asks for the password when the request is sent.")
                RefState.MISSING -> HoverInfo(r.symbol, "Not found in ${s.database.fileName}\n(missing entry or field, or ambiguous: use uuid:<uuid>)")
            }
        } else vars.lookup(r.symbol)?.let { v ->
            val broken = vars[r.symbol]?.takeIf { !it.ok }?.let { b ->
                "\n⚠ its definition refers to " + (b.unresolved.map { "$it (not defined)" } + b.cyclic.map { "$it (cycle)" }).joinToString(", ")
            }.orEmpty()
            HoverInfo(r.symbol, (if (v.secret) "••••••••" else v.value) + "\nscope: ${v.scope.label}" + broken)
        } ?: HoverInfo(r.symbol, "Unresolved variable")
    }

    companion object {
        /**
         * Support for the collection ([folderPath] null) or a folder of [root]: sees globals, the collection, the ACTIVE
         * ENVIRONMENT and the folder chain, so `{{x}}` defined in the selected environment is resolved there too.
         * Re-evaluated on every query, so it follows environment switches and edits without re-installing.
         */
        fun forScope(controller: AppController, root: Path, folderPath: String?): VariableSupport {
            // Highlighting asks once per `{{x}}` in view, so evaluate once per short window; invalidate() forces a refresh
            // (a save, an environment switch).
            var cached: ResolvedVariables? = null
            var at = 0L
            val support = VariableSupport({
                val now = System.nanoTime()
                cached?.takeIf { now - at < 300_000_000L } ?: controller.frozenScopeVariables(root, folderPath).also { cached = it; at = now }
            }, { controller.secrets.session(root) })
            support.invalidator = { cached = null }
            support.inspector = VariableInspector(controller, VarSite.OfScope(root, folderPath))
            return support
        }
    }
}
