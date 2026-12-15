package lh.app.vm

import lh.auth.BrowserLauncher
import lh.auth.SystemBrowserLauncher
import java.net.URI

/** Desktop-only launcher: `java.awt.Desktop` first (no helper process), the AWT-free OS URL handler when AWT cannot browse. */
object AwtBrowserLauncher : BrowserLauncher {
    override fun open(url: String): Boolean {
        val viaAwt = runCatching {
            !java.awt.GraphicsEnvironment.isHeadless() && java.awt.Desktop.isDesktopSupported() &&
                java.awt.Desktop.getDesktop().isSupported(java.awt.Desktop.Action.BROWSE) &&
                run { java.awt.Desktop.getDesktop().browse(URI(url)); true }
        }.getOrDefault(false)
        return viaAwt || SystemBrowserLauncher.open(url)
    }
}
