package lh.app.ui

import lh.app.vm.ClipboardPort
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection

/** The AWT system clipboard for [lh.app.vm.ClipboardGuard]. */
class AwtClipboard : ClipboardPort {
    private val cb get() = Toolkit.getDefaultToolkit().systemClipboard
    override fun get(): String? = try { cb.getData(DataFlavor.stringFlavor) as? String } catch (_: Exception) { null }
    override fun set(text: String) { cb.setContents(StringSelection(text), null) }
    override fun clear() { cb.setContents(StringSelection(""), null) }
}
