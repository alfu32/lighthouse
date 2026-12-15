package lh.app.vm

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.nio.file.Path

/**
 * The collection/folder settings that are open as editor tabs, one per scope. They live in the same tab strip as request
 * tabs; the strip is built by the main window from [AppController.tabs] and from [tabs]. Plain Kotlin, no Swing.
 */
class ScopeTabs(private val workspace: WorkspaceModel) {
    private val _tabs = MutableStateFlow<List<ScopeSettingsModel>>(emptyList())
    val tabs: StateFlow<List<ScopeSettingsModel>> = _tabs

    /** Asks the window to select a tab (a new one, or one that was already open). */
    private val _reveal = MutableSharedFlow<ScopeSettingsModel>(extraBufferCapacity = 8)
    val reveal: SharedFlow<ScopeSettingsModel> = _reveal

    /** Opens the settings of a collection root ([folderPath] empty) or a folder; an open one is just revealed. */
    fun open(root: Path, folderPath: String = "", reveal: Boolean = true): ScopeSettingsModel {
        val r = root.toAbsolutePath().normalize()
        find(r, folderPath)?.let { if (reveal) _reveal.tryEmit(it); return it }
        val model = ScopeSettingsModel(workspace, r, folderPath)
        _tabs.update { it + model }
        if (reveal) _reveal.tryEmit(model)
        return model
    }

    fun find(root: Path, folderPath: String = ""): ScopeSettingsModel? {
        val r = root.toAbsolutePath().normalize()
        return _tabs.value.firstOrNull { it.root == r && it.folderPath == folderPath }
    }

    fun close(model: ScopeSettingsModel) { _tabs.update { it - model } }

    /** The collection was closed, or a folder (and everything below it) was deleted. */
    fun closeFor(root: Path, folderPrefix: String? = null) {
        val r = root.toAbsolutePath().normalize()
        _tabs.update { list ->
            list.filterNot { it.root == r && (folderPrefix == null || it.folderPath == folderPrefix || it.folderPath.startsWith("$folderPrefix/")) }
        }
    }

    /** A folder was renamed or moved from [old] to [new]: open settings tabs below it follow. */
    fun onMoved(root: Path, old: String, new: String) {
        val r = root.toAbsolutePath().normalize()
        _tabs.value.filter { it.root == r }.forEach { m ->
            val p = m.folderPath
            when {
                p == old -> m.relocate(new)
                p.startsWith("$old/") -> m.relocate(new + p.removePrefix(old))
            }
        }
    }

    fun dirtyTabs(): List<ScopeSettingsModel> = _tabs.value.filter { it.dirty }

    fun toSession(): List<SessionScopeTab> = _tabs.value.map { SessionScopeTab(it.root.toString(), it.folderPath) }
}
