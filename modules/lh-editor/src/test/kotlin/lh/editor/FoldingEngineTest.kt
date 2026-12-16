package lh.editor

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FoldingEngineTest {
    private fun folds(lang: String, text: String) =
        FoldingEngine.compute(text.lines(), LanguageProfiles.get(lang).fold)

    @Test fun jsonBracesAndArrays() {
        val text = """
            {
              "a": [
                1,
                2
              ],
              "b": { "x": 1 },
              "s": "}{"
            }
        """.trimIndent()
        assertEquals(listOf(FoldRange(0, 7), FoldRange(1, 4)), folds("json", text))
    }

    @Test fun bracesInStringsAndCommentsIgnored() {
        val text = "function f() {\n  // }\n  var s = '}';\n  /* {\n } */\n}"
        assertEquals(listOf(FoldRange(0, 5), FoldRange(3, 4)), folds("javascript", text)) // the block comment folds too
    }

    @Test fun yamlIndentation() {
        val text = "root:\n  a: 1\n  b:\n    c: 2\n\n    d: 3\nother: 4"
        assertEquals(listOf(FoldRange(0, 5), FoldRange(2, 5)), folds("yaml", text))
    }

    @Test fun pythonOnlyFoldsColonOpeners() {
        val text = "def f(x):\n    if x:\n        return 1\n    return 2\ny = 3"
        assertEquals(listOf(FoldRange(0, 3), FoldRange(1, 2)), folds("python", text))
    }

    @Test fun xmlTagsAndMultilineComments() {
        val text = "<root>\n  <a>\n    <b/>\n  </a>\n  <!--\n  note\n  -->\n</root>"
        assertEquals(listOf(FoldRange(0, 7), FoldRange(1, 3), FoldRange(4, 6)), folds("xml", text))
    }

    @Test fun htmlVoidElementsDoNotNest() {
        val text = "<div>\n<br>\n<img src=x>\n</div>"
        assertEquals(listOf(FoldRange(0, 3)), folds("html", text))
    }

    @Test fun graphqlBraces() {
        assertEquals(listOf(FoldRange(0, 3)), folds("graphql", "query {\n  user {\n  id }\n}").filter { it.startLine == 0 })
    }

    @Test fun plainHasNoFolds() {
        assertTrue(folds("plain", "{\n}\n  a:\n   b").isEmpty())
    }

    @Test fun unbalancedInputDoesNotThrow() {
        assertTrue(folds("json", "}}}{{{ [ ] ]").size >= 0)
    }
}
