package lh.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class VariableStatesTest {
    private fun colorAt(line: String, hook: VariableHook, palette: SyntaxColorPalette, needle: String): java.awt.Color {
        val tokens = RegexSyntaxHighlighter.highlightLine("plain", line, palette = palette, variableHook = hook)
        val i = line.indexOf(needle)
        return tokens.first { i >= it.start && i < it.endExclusive }.color
    }

    @Test fun everyStateHasItsOwnColourInBothThemes() {
        for (p in listOf(RegexSyntaxHighlighter.DarkPalette, RegexSyntaxHighlighter.LightPalette)) {
            val states = listOf(VariableState.Resolved, VariableState.Unresolved, VariableState.Secret, VariableState.Dynamic, VariableState.External)
            assertEquals(states.size, states.map { p.variableColor(it) }.toSet().size, "distinct colours")
            assertEquals(p.variableColor(VariableState.Resolved), p.variableColor(VariableState.Unknown))
        }
    }

    @Test fun dottedNamesAndSpacesInsideBracesAreHighlightedByState() {
        val seen = mutableListOf<String>()
        val hook = VariableHook(resolver = { n ->
            seen += n
            when (n) { "scope.sub.var" -> VariableState.Secret; "${'$'}guid" -> VariableState.Dynamic; "kp:A/B" -> VariableState.External; else -> VariableState.Unresolved }
        })
        val p = RegexSyntaxHighlighter.LightPalette
        val line = "{{ scope.sub.var }} {{${'$'}guid}} {{kp:A/B}} {{nope}}"
        assertEquals(p.variableSecret, colorAt(line, hook, p, "scope"))
        assertEquals(p.variableDynamic, colorAt(line, hook, p, "guid"))
        assertEquals(p.variableExternal, colorAt(line, hook, p, "kp:"))
        assertEquals(p.variableUnresolved, colorAt(line, hook, p, "nope"))
        assertNotEquals(p.variable, p.variableSecret)
        assertEquals(setOf("scope.sub.var", "${'$'}guid", "kp:A/B", "nope"), seen.toSet(), "names are passed trimmed, dotted names whole")
    }
}
