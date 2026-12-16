package lh.editor

import lh.editor.LangSupport.fixture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Expected fold regions (0-based start/end lines) for the language samples and for tricky XML and YAML documents. */
class LanguageFoldsTest {
    private fun folds(lang: String, text: String) = FoldingEngine.compute(text.trimEnd('\n').split("\n"), LanguageProfiles.get(lang).fold).map { it.startLine to it.endLine }
    private fun sample(lang: String, file: String) = folds(lang, fixture(file))

    @Test fun xmlSampleFoldsRootMultiLineOpenTagCommentAndCdata() = assertEquals(
        listOf(1 to 15, 3 to 4, 5 to 14, 6 to 13, 10 to 12), sample("xml", "xml.xml"),
    )

    @Test fun htmlSampleIgnoresVoidElementsAndRawScriptText() = assertEquals(
        listOf(1 to 18, 2 to 9, 3 to 5, 6 to 8, 10 to 17, 11 to 16), sample("html", "html.html"),
    )

    @Test fun yamlSampleFoldsMappingsSequencesAtKeyIndentItemsBlockScalarsFlowAndDocuments() = assertEquals(
        listOf(
            1 to 26, // first document (the `---` at line 27 starts the next one)
            5 to 9, 6 to 7, 8 to 9, // `items:` with `- ` at the key's indentation, one fold per item
            10 to 15, 11 to 12, 13 to 15, 14 to 15, // servers, items, flow mapping over two lines
            16 to 19, 20 to 22, // block scalars `|` and `>-`
            24 to 25, 27 to 28,
        ),
        sample("yaml", "yaml.yaml"),
    )

    @Test fun jsonAndJsoncAndGraphqlAndProtobuf() {
        assertEquals(listOf(0 to 10, 6 to 9), sample("json", "json.json"))
        assertEquals(listOf(0 to 7, 4 to 5), sample("jsonc", "jsonc.jsonc"))
        assertEquals(listOf(1 to 8, 2 to 7, 4 to 5), sample("graphql", "graphql.graphql"))
        assertEquals(listOf(2 to 8, 5 to 6), sample("protobuf", "protobuf.proto"))
    }

    @Test fun markdownHeadingsAndFences() = assertEquals(
        listOf(0 to 17, 4 to 14, 9 to 11, 13 to 14, 16 to 17), sample("markdown", "markdown.md"),
    )

    @Test fun httpMessageHeadersAndBody() = assertEquals(
        listOf(0 to 2, 3 to 8, 10 to 12, 13 to 16), sample("http", "http.http"),
    )

    @Test fun iniTomlPropertiesSections() {
        assertEquals(listOf(1 to 3, 5 to 7), sample("ini", "ini.ini"))
        assertEquals(listOf(2 to 4, 5 to 13, 7 to 9, 10 to 12), sample("toml", "toml.toml"))
    }

    @Test fun diffFilesAndHunks() = assertEquals(listOf(0 to 11, 4 to 8, 9 to 11), sample("diff", "diff.diff"))
    @Test fun pemBlock() = assertEquals(listOf(0 to 3), sample("pem", "pem.pem"))

    @Test fun codeLanguagesFoldBracesBlockCommentsRegionsAndMultilineStrings() {
        assertTrue((0 to 9) in sample("javascript", "javascript.js"), "region")
        assertTrue((1 to 2) in sample("javascript", "javascript.js"), "template literal")
        assertTrue((4 to 5) in sample("javascript", "javascript.js"), "block comment")
        assertTrue((3 to 8) in sample("javascript", "javascript.js"), "function body")
        assertEquals(listOf(2 to 3, 4 to 10, 6 to 8), sample("java", "java.java"))
        assertEquals(listOf(3 to 4, 5 to 9, 7 to 8), sample("python", "python.py").filter { it.first >= 3 })
        assertTrue((1 to 6) in sample("ruby", "ruby.rb") && (8 to 10) in sample("ruby", "ruby.rb"))
        assertEquals(listOf(1 to 8, 4 to 7), sample("nginx", "nginx.conf"))
        assertEquals(listOf(1 to 7, 4 to 6), sample("hcl", "hcl.tf"))
        assertEquals(listOf(3 to 5), sample("shellscript", "shellscript.sh"))
        assertEquals(listOf(1 to 3), sample("css", "css.css"))
    }

    // ---- tricky XML ---------------------------------------------------------------------------------------

    @Test fun xmlMismatchedAndUnclosedTagsDoNotBreakTheRest() {
        val text = "<a>\n<b>\n<c>\n</b>\n<d>\n</d>\n</a>"
        // </b> closes b (discarding the unclosed c); </a> closes a
        assertEquals(listOf(0 to 6, 1 to 3, 4 to 5), folds("xml", text))
        assertEquals(listOf(1 to 2), folds("xml", "</x>\n<a>\n</a>\n</y>\n<b>\n<c>\n"))
    }

    @Test fun xmlAttributeValuesMayContainAngleBracketsAndSpanLines() {
        val text = "<a title=\"x > y\n  and <z>\"\n   other='1'>\n  <b/>\n</a>"
        assertEquals(listOf(0 to 4), folds("xml", text))
    }

    @Test fun xmlSelfClosingMultiLineTagFoldsAndProcessingInstructionsAndDoctype() {
        val text = "<?xml version=\"1.0\"\n   encoding=\"UTF-8\"?>\n<!DOCTYPE a [\n <!ENTITY e \"x\">\n]>\n<a\n  b=\"1\"\n  />"
        assertEquals(listOf(0 to 1, 2 to 4, 5 to 7), folds("xml", text))
    }

    @Test fun xmlCdataHidesTags() {
        val text = "<a>\n<![CDATA[\n</a>\n<b>\n]]>\n</a>"
        assertEquals(listOf(0 to 5, 1 to 4), folds("xml", text))
    }

    @Test fun xmlNamespacesCaseSensitiveHtmlCaseInsensitive() {
        assertEquals(listOf(0 to 2), folds("xml", "<ns:A>\n<ns:a>\n</ns:A>\n</ns:a>").filter { it.second == 2 })
        assertEquals(listOf(0 to 3), folds("html", "<DIV>\n<p>\n</p>\n</div>").filter { it.first == 0 })
    }

    // ---- tricky YAML --------------------------------------------------------------------------------------

    @Test fun yamlListOfMapsAndCommentsAndBlankLinesInsideBlocks() {
        val text = "root:\n  # comment\n  a: 1\n\n  # another\n  b:\n    - x: 1\n      y: 2\n\n    - x: 3\n# end\nnext: 1"
        assertEquals(listOf(0 to 9, 5 to 9, 6 to 7), folds("yaml", text))
    }

    @Test fun yamlBlockScalarsHideBracketsAndKeepTheirTrailingBlankLinesOut() {
        val text = "a: |\n  { [ ( \n  text: {\n\nb: [\n  1,\n  2\n]\nc: >\n  x"
        assertEquals(listOf(0 to 2, 4 to 7, 8 to 9), folds("yaml", text))
    }

    @Test fun yamlSequenceOfScalarsAtTheKeysIndentation() {
        assertEquals(listOf(0 to 3), folds("yaml", "k:\n- a\n- b\n- c\nz: 1"))
    }

    @Test fun yamlMultiDocumentFoldsEachDocument() {
        val text = "---\na: 1\nb:\n  c: 2\n---\nx: 1\ny: 2\n...\n---\nz: 3\nw: 4"
        assertEquals(listOf(0 to 3, 2 to 3, 4 to 6, 8 to 10), folds("yaml", text))
    }

    @Test fun yamlTheAppsOwnRequestFileShape() {
        val text = "name: Get user\nhttp:\n  method: GET\n  url: \"{{baseUrl}}/users/{{id}}\"\n  headers:\n    - name: Accept\n      value: application/json\n    - name: X\n      value: y\n  body:\n    type: text\n    content: |\n      {\n        \"a\": 1\n      }\nscripts:\n  post: |\n    pm.test()\n"
        val f = folds("yaml", text)
        assertTrue((1 to 14) in f && (4 to 8) in f && (5 to 6) in f && (7 to 8) in f && (9 to 14) in f && (11 to 14) in f && (15 to 17) in f && (16 to 17) in f, f.toString())
    }

    @Test fun windowsLineEndsAndTabsAndGarbageNeverThrow() {
        val junk = "\t\ta: \r\n:::\r\n- - - -\r\n\t- x\r\n<<<>>>\r\n{{{[[[((("
        for (lang in LanguageProfiles.availableIds()) FoldingEngine.compute(junk.split("\n"), LanguageProfiles.get(lang).fold)
    }
}
