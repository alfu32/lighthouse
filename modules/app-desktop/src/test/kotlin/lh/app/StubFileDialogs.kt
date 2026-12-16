package lh.app

import lh.app.ui.FileDialogBackend
import lh.app.ui.FileDialogRequest
import java.awt.Component
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** The one thing tests stub to answer file dialogs: install it as `FileDialogs.backend` (reset to null afterwards). */
class StubFileDialogs(override val confirmsOverwrite: Boolean = true, private val answer: (FileDialogRequest) -> List<Path>?) : FileDialogBackend {
    override val name = "stub"
    val requests = CopyOnWriteArrayList<FileDialogRequest>()
    override fun show(owner: Component?, request: FileDialogRequest): List<Path>? { requests += request; return answer(request) }
}
