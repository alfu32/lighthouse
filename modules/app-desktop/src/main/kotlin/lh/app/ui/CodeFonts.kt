package lh.app.ui

import com.formdev.flatlaf.fonts.jetbrains_mono.FlatJetBrainsMonoFont
import lh.app.vm.DEFAULT_CODE_FONT_FAMILY
import lh.editor.EditorFonts
import lh.editor.TextHints
import java.awt.Component
import java.awt.Container
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.Window
import java.util.Locale
import javax.swing.JComponent
import javax.swing.text.JTextComponent

/**
 * The one place that decides which monospace font the application draws code with.
 *
 * The default is the bundled JetBrains Mono (SIL OFL 1.1). The user may pick any installed monospaced family; a family that is not
 * installed (setting copied from another machine, font removed) silently falls back to the bundled one. The editor's font provider and
 * [Themes.monospace] both come from here.
 */
object CodeFonts {
    const val BUNDLED = DEFAULT_CODE_FONT_FAMILY

    @Volatile private var installed = false

    /** Registers the bundled faces with AWT (idempotent, works headless). */
    @Synchronized fun install() {
        if (installed) return
        FlatJetBrainsMonoFont.install()
        installed = true
        EditorFonts.provider = { size -> font(size) }
    }

    /** The family requested by the user's settings (may be uninstalled). */
    @Volatile var requested: String = BUNDLED
        private set

    /** The family actually used: [requested] when installed, else [BUNDLED]. */
    val family: String get() = resolve(requested)

    /** Maps [name] to a family that exists on this machine, falling back to the bundled one. */
    fun resolve(name: String?): String {
        install()
        val n = name?.trim().orEmpty()
        if (n.isEmpty() || n.equals(BUNDLED, ignoreCase = true)) return BUNDLED
        return allFamilies().firstOrNull { it.equals(n, ignoreCase = true) } ?: BUNDLED
    }

    fun font(size: Float, style: Int = Font.PLAIN): Font = Font(family, style, 1).deriveFont(style, size)

    fun font(size: Int, style: Int = Font.PLAIN): Font = font(size.toFloat(), style)

    /** Changes the family; returns true when the effective family changed. */
    fun setRequested(name: String?): Boolean {
        val before = family
        requested = name?.takeIf { it.isNotBlank() } ?: BUNDLED
        return family != before
    }

    private fun allFamilies(): Array<String> = GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames

    /** True when 'i' and 'W' (and a few more) have the same advance in [family]. */
    fun isMonospaced(family: String): Boolean {
        val f = Font(family, Font.PLAIN, 16)
        if (!f.family.equals(family, ignoreCase = true)) return false
        val frc = TextHints.measuringContext
        val w = f.getStringBounds("i", frc).width
        return w > 0 && listOf("W", "m", "l", ".", "M").all { Math.abs(f.getStringBounds(it, frc).width - w) < 0.01 } &&
            f.canDisplay('i') && f.canDisplay('W')
    }

    /** The bundled family first, then every installed family that is monospaced (slow: call off the EDT). */
    fun selectableFamilies(): List<String> {
        install()
        val others = allFamilies().asSequence()
            .filter { !it.equals(BUNDLED, ignoreCase = true) && !it.startsWith(".") }
            .filter { isMonospaced(it) }
            .sortedBy { it.lowercase(Locale.ROOT) }
            .toList()
        return listOf(BUNDLED) + others
    }

    /** Re-fonts every live component that used the code font [from] (text areas, panes, labels, tables, ...) with the current family. */
    fun refreshOpenWindows(from: String) {
        val to = family
        if (from.equals(to, ignoreCase = true)) return
        fun walk(c: Component) {
            if (c.font?.family.equals(from, ignoreCase = true) && (c is JComponent || c is JTextComponent)) {
                val old = c.font
                c.font = Font(to, old.style, old.size)
            }
            if (c is Container) c.components.forEach(::walk)
        }
        Window.getWindows().forEach { walk(it) }
    }
}
