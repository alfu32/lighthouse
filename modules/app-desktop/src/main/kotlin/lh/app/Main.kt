package lh.app

import lh.app.ui.MainFrame
import lh.app.ui.Themes
import lh.app.vm.AppController
import java.nio.file.Path
import javax.swing.SwingUtilities

/** Desktop entry point: `lh-desktop [collection-folder]`. */
fun main(args: Array<String>) {
    val controller = AppController()
    lh.app.proto.sql.DriverSettings.apply(controller)
    lh.app.ui.FileDialogs.bind(controller)
    Themes.setFontFamily(controller.settings.value.editorFontFamily)
    Themes.setFontSize(controller.settings.value.editorFontSize)
    SwingUtilities.invokeLater {
        Themes.apply(controller.theme())
        controller.restoreSession()
        args.firstOrNull()?.let { runCatching { controller.workspace.open(Path.of(it)) } }
        MainFrame(controller).isVisible = true
    }
}
