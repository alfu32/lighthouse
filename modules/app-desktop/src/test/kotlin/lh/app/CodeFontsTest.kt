package lh.app

import lh.app.ui.CodeFonts
import lh.app.ui.Themes
import lh.app.vm.AppSettings
import lh.app.vm.DEFAULT_CODE_FONT_FAMILY
import lh.app.vm.SettingsStore
import lh.editor.EditorFonts
import lh.editor.TextHints
import java.awt.Font
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CodeFontsTest {
    @AfterTest fun reset() { Themes.setFontFamily(null) }

    @Test
    fun bundledFontLoadsHeadlessAndIsMonospaced() {
        CodeFonts.install()
        assertEquals("JetBrains Mono", CodeFonts.BUNDLED)
        assertEquals("JetBrains Mono", CodeFonts.family)
        val f = CodeFonts.font(13)
        assertEquals("JetBrains Mono", f.family, "the bundled font must be registered, not substituted by Dialog")
        assertTrue(CodeFonts.isMonospaced("JetBrains Mono"))
        val frc = TextHints.measuringContext
        val w = f.getStringBounds("i", frc).width
        assertTrue(w > 4.0)
        for (s in listOf("W", "m", "l", ".", "M", "0")) assertEquals(w, f.getStringBounds(s, frc).width, 0.001, "advance of '$s'")
        for (style in listOf(Font.BOLD, Font.ITALIC, Font.BOLD or Font.ITALIC)) {
            val g = CodeFonts.font(13, style)
            assertEquals("JetBrains Mono", g.family)
            assertEquals(w, g.getStringBounds("W", frc).width, 0.001)
        }
    }

    @Test
    fun missingFamilyFallsBackToTheBundledFont() {
        assertEquals("JetBrains Mono", CodeFonts.resolve("No Such Font Family 123"))
        assertEquals("JetBrains Mono", CodeFonts.resolve(""))
        assertEquals("JetBrains Mono", CodeFonts.resolve(null))
        Themes.setFontFamily("No Such Font Family 123")
        assertEquals("JetBrains Mono", CodeFonts.family)
        assertEquals("JetBrains Mono", Themes.monospace(12).family)
        assertEquals("JetBrains Mono", EditorFonts.code(14f).family)
    }

    @Test
    fun anInstalledFamilyIsHonouredAndProportionalOnesAreNotOffered() {
        val families = CodeFonts.selectableFamilies()
        assertEquals("JetBrains Mono", families.first(), "the bundled font is listed first")
        assertFalse(families.any { !CodeFonts.isMonospaced(it) })
        val other = families.getOrNull(1) ?: return   // a machine with no other monospaced font
        Themes.setFontFamily(other)
        assertEquals(other, CodeFonts.family)
        assertEquals(other, Themes.monospace(12).family)
        assertEquals(other, EditorFonts.code(13f).family)
        assertEquals(13f, EditorFonts.code(13f).size2D)
    }

    @Test
    fun editorFontsAndThemesMonospaceComeFromTheSamePlace() {
        Themes.setFontSize(15)
        assertEquals(CodeFonts.font(15f), Themes.monospace(15))
        Themes.setFontSize(Themes.DEFAULT_FONT_SIZE)
    }

    @Test
    fun settingsRoundTrip() {
        val dir = tempDir()
        val store = SettingsStore(dir.resolve("settings.yaml"))
        assertEquals(DEFAULT_CODE_FONT_FAMILY, store.load().editorFontFamily)
        store.save(AppSettings(editorFontFamily = "DejaVu Sans Mono", editorFontSize = 17))
        val back = store.load()
        assertEquals("DejaVu Sans Mono", back.editorFontFamily)
        assertEquals(17, back.editorFontSize)
        // an older file without the field still loads with the default
        java.nio.file.Files.writeString(dir.resolve("old.yaml"), "theme: dark\neditorFontSize: 14\n")
        assertEquals(DEFAULT_CODE_FONT_FAMILY, SettingsStore(dir.resolve("old.yaml")).load().editorFontFamily)
    }
}
