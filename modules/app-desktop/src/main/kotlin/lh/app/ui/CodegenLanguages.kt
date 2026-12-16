package lh.app.ui

import lh.editor.LanguageProfiles
import lh.editor.Languages

/** Maps the `language:` of a code generator target to the editor language of the preview. */
object CodegenLanguages {
    fun editorLanguage(targetLanguage: String): String {
        val l = targetLanguage.trim()
        return if (l.isEmpty()) Languages.PLAIN else LanguageProfiles.normalize(l)
    }
}
