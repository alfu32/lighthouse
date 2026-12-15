package lh.app.ui

import java.nio.file.Path

/** What sidebar panels and dialogs may ask the main window to do. */
interface UiActions {
    fun openCollectionDialog()
    fun newCollectionDialog()
    fun importDialog(targetRoot: Path? = null)
    fun manageEnvironments(root: Path? = null)
    fun saveActive()
    fun status(message: String)
    fun showError(title: String, message: String)
    /** Opens "Generate code…" for a request of [root] (or the active tab when [requestPath] is null). */
    fun generateCode(root: Path? = null, requestPath: String? = null) {}
}
