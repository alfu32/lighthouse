package lh.vars

import kotlin.test.*

class EnvFileTest {
    @Test fun parsesCommonForms() {
        val m = EnvFile.parse(
            """
            # comment
            A=1
            export B = two words # trailing
            C="line\nbreak \"q\""
            D='raw \n'
            E=
            bad line
            """.trimIndent(),
        )
        assertEquals("1", m["A"]); assertEquals("two words", m["B"])
        assertEquals("line\nbreak \"q\"", m["C"]); assertEquals("raw \\n", m["D"]); assertEquals("", m["E"])
        assertEquals(5, m.size)
    }

    @Test fun mapSourceFeedsInterpolation() {
        val c = VariableContext(listOf(MapSource(EnvFile.parse("TOKEN=abc"))))
        assertEquals("abc", c.interpolate("{{TOKEN}}").text)
    }
}
