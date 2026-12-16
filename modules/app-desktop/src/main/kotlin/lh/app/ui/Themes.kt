package lh.app.ui

import com.formdev.flatlaf.FlatDarkLaf
import com.formdev.flatlaf.FlatLaf
import com.formdev.flatlaf.FlatLightLaf
import lh.app.vm.ThemeMode
import lh.editor.CodeEditor
import lh.editor.EditorFonts
import lh.editor.EditorPalette
import java.awt.Color
import java.awt.Font
import java.util.Collections
import java.util.WeakHashMap
import javax.swing.UIManager

/** Look and feel plus the code editors' palette (FR-UI-03). */
object Themes {
    init { CodeFonts.install() }

    @Volatile var dark = false
        private set
    const val DEFAULT_FONT_SIZE = 13
    @Volatile var fontSize = DEFAULT_FONT_SIZE
        private set

    private val editors: MutableSet<CodeEditor> = Collections.newSetFromMap(WeakHashMap())

    fun apply(mode: ThemeMode, systemDark: Boolean = ThemeMode.detectSystemDark()) {
        dark = mode.isDark(systemDark)
        UIManager.put("defaultFont", null)
        if (dark) FlatDarkLaf.setup() else FlatLightLaf.setup()
        FlatLaf.updateUI()
        editors.toList().forEach { it.setEditorPalette(palette()) }
    }

    fun palette(): EditorPalette = if (dark) EditorPalette.dark() else EditorPalette.light()

    /** Wired by the main window: Ctrl+= / Ctrl+- / Ctrl+0 and Ctrl+wheel in any code editor change the same app-wide editor text size as the View menu. */
    @Volatile var zoomHandler: ((Int) -> Unit)? = null

    /** Switches the code font family everywhere (open editors and every text area/pane that uses it); no restart needed. */
    fun setFontFamily(family: String?) {
        val before = CodeFonts.family
        CodeFonts.setRequested(family)
        val f = EditorFonts.code(fontSize.toFloat())
        editors.toList().forEach { it.setEditorFont(f) }
        CodeFonts.refreshOpenWindows(before)
    }

    fun setFontSize(size: Int) {
        fontSize = size.coerceIn(9, 28)
        val f = EditorFonts.code(fontSize.toFloat())
        editors.toList().forEach { it.setEditorFont(f) }
    }

    /** Creates the editor for [spot] (language per [EditorSpot]), wired to the current theme and font. */
    fun newEditor(spot: EditorSpot, readOnly: Boolean = false): CodeEditor = newEditor(spot.language, readOnly)

    /** Creates an editor wired to the current theme and font. */
    fun newEditor(language: String = "plain", readOnly: Boolean = false): CodeEditor {
        val e = CodeEditor()
        e.setLanguage(language)
        e.setReadOnly(readOnly)
        e.setEditorPalette(palette())
        e.setEditorFont(EditorFonts.code(fontSize.toFloat()))
        e.onZoomRequested = { d -> val delta = if (d == 0) DEFAULT_FONT_SIZE - fontSize else d; zoomHandler?.invoke(delta) ?: setFontSize(fontSize + delta) }
        e.preferredSize = java.awt.Dimension(200, 120)
        editors += e
        return e
    }

    fun monospace(size: Int = 12): Font = CodeFonts.font(size)

    /** Colour of the status badge for an HTTP status [code] (colour-blind friendly: also shown as text). */
    fun statusColor(code: Int): Color = when (code) {
        in 200..299 -> if (dark) Color(0x4ec27a) else Color(0x1a7f37)
        in 300..399 -> if (dark) Color(0x6cb6ff) else Color(0x0969da)
        in 400..499 -> if (dark) Color(0xe3b341) else Color(0x9a6700)
        else -> if (dark) Color(0xff7b72) else Color(0xcf222e)
    }

    fun methodColor(method: String): Color = when (method.uppercase()) {
        "GET" -> if (dark) Color(0x4ec27a) else Color(0x1a7f37)
        "POST" -> if (dark) Color(0xe3b341) else Color(0x9a6700)
        "PUT" -> if (dark) Color(0x6cb6ff) else Color(0x0969da)
        "PATCH" -> if (dark) Color(0xbc8cff) else Color(0x8250df)
        "DELETE" -> if (dark) Color(0xff7b72) else Color(0xcf222e)
        else -> if (dark) Color(0x9da7b3) else Color(0x57606a)
    }

    fun muted(): Color = UIManager.getColor("Label.disabledForeground") ?: Color.GRAY
}
