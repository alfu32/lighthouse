package lh.app.ui

import java.nio.file.Path

/** What sidebar panels and dialogs may ask the main window to do. */
interface UiActions {
    fun openCollectionDialog()
    fun newCollectionDialog()
    fun importDialog(targetRoot: Path? = null)
    fun manageEnvironments(root: Path? = null)
    /** Opens the Variables tab (all scopes, what wins), optionally on [name]. */
    fun openVariables(name: String? = null) {}
    /** Opens the Variables tab on one scope: `global`, `collection`, `environment:<name>` or `folder:<path>` of [root] (null: the current collection). */
    fun openVariablesScope(root: Path?, scopeId: String) {}
    /** Opens (or switches to) the tab of script library [file]; [root] is its collection, null for a global library. */
    fun openScriptFile(file: Path, root: Path?) {}
    /** Opens the settings tab of [root] / [folder] on its Scripts sub-tab at [phase] (`pre`, `post`, `tests`). */
    fun openScopeScripts(root: Path, folder: String, phase: String) {}
    /** Opens request [requestPath] of [root] on its Scripts sub-tab at [phase]. */
    fun openRequestScripts(root: Path, requestPath: String, phase: String) {}
    fun saveActive()
    fun status(message: String)
    fun showError(title: String, message: String)
    /** Opens "Generate code…" for a request of [root] (or the active tab when [requestPath] is null). */
    fun generateCode(root: Path? = null, requestPath: String? = null) {}
}
