package lh.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FormattersTest {
    @Test fun prettyJsonBasic() {
        val out = Formatters.prettyJson("""{"a":1,"b":[1,2,{"c":null}],"d":{},"e":[]}""")
        assertEquals(
            """
            {
              "a": 1,
              "b": [
                1,
                2,
                {
                  "c": null
                }
              ],
              "d": {},
              "e": []
            }
            """.trimIndent(),
            out,
        )
    }

    @Test fun stringsAreNeverTouched() {
        val src = """{"s":"a, b: {c} [d] \" \\ ","t":" x "}"""
        val out = Formatters.prettyJson(src)!!
        assertEquals(Formatters.minifyJson(src), Formatters.minifyJson(out))
        assertEquals(true, out.contains("\"a, b: {c} [d] \\\" \\\\ \""))
    }

    @Test fun invalidInputReturnsNull() {
        assertNull(Formatters.prettyJson("""{"a":[1,2}"""))
        assertNull(Formatters.prettyJson("""{"a":"unterminated}"""))
        assertNull(Formatters.prettyJson("}"))
        assertNull(Formatters.minifyJson("\"x"))
    }

    @Test fun minify() {
        assertEquals("""{"a":[1,2],"b":"x y"}""", Formatters.minifyJson("{ \"a\" : [ 1, 2 ],\n \"b\":\"x y\" }"))
    }

    @Test fun prettyThenMinifyRoundTrip() {
        val src = (0 until 200).joinToString(",", "[", "]") { """{"id":$it,"tags":["a","b"],"n":{"x":$it.5}}""" }
        assertEquals(src, Formatters.minifyJson(Formatters.prettyJson(src)!!))
    }

    @Test fun prettyXml() {
        val out = Formatters.prettyXml("""<?xml version="1.0"?><a x="1>2"><b>text</b><c/><d><e></e></d><!-- hi --></a>""")
        assertEquals(
            """
            <?xml version="1.0"?>
            <a x="1>2">
              <b>text</b>
              <c/>
              <d>
                <e></e>
              </d>
              <!-- hi -->
            </a>
            """.trimIndent(),
            out,
        )
    }

    @Test fun xmlMismatchReturnsNull() {
        assertNull(Formatters.prettyXml("<a><b></a></b>"))
        assertNull(Formatters.prettyXml("<a>"))
    }
}
