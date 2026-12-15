package lh.editor

import java.awt.Font

/** Font provider; hosts replace [provider] to supply a bundled or user-chosen code font. */
object EditorFonts {
    @Volatile var provider: (Float) -> Font = { size -> Font(Font.MONOSPACED, Font.PLAIN, 14).deriveFont(size) }
    fun code(size: Float): Font = provider(size)
}
