package lh.editor

import lh.editor.LangSupport.fixture
import java.io.File
import java.time.Duration
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively

/** Truncated, shuffled and giant inputs: never throws, never loops, folding and highlighting stay linear. */
class LanguageRobustnessTest {
    private fun samples(): List<Pair<String, String>> {
        val dir = File(System.getProperty("user.dir"), "src/test/resources/lang")
        return dir.listFiles()!!.sortedBy { it.name }.map { it.name.substringBefore('.') to it.readText() }
    }

    private fun full(lang: String, text: String) {
        var state = 0
        val lines = text.split("\n")
        for (l in lines) state = RegexSyntaxHighlighter.highlightWithState(lang, l, state, palette = LangSupport.palette).endState
        FoldingEngine.compute(lines, LanguageProfiles.get(lang).fold)
        var s2 = 0
        for (l in lines) s2 = RegexSyntaxHighlighter.endState(lang, l, s2)
        assertTrue(state == s2, "$lang: endState() must agree with highlightWithState()")
    }

    @Test fun randomTruncationsAndSplicesNeverThrowOrHang() {
        val rnd = Random(42)
        assertTimeoutPreemptively(Duration.ofSeconds(60)) {
            for ((lang, text) in samples()) {
                full(lang, text)
                repeat(60) {
                    val cut = rnd.nextInt(text.length + 1)
                    full(lang, text.substring(0, cut))
                    val a = rnd.nextInt(text.length + 1); val b = rnd.nextInt(text.length + 1)
                    full(lang, text.substring(0, minOf(a, b)) + text.substring(maxOf(a, b)))
                    val chars = "<>{}[]()\"'`/*-#:|!&\\\n \t"
                    val noisy = StringBuilder(text).also { sb -> repeat(8) { sb.insert(rnd.nextInt(sb.length + 1), chars[rnd.nextInt(chars.length)]) } }.toString()
                    full(lang, noisy)
                }
            }
        }
    }

    @Test fun veryLongLinesAndDeepNestingStayFast() {
        assertTimeoutPreemptively(Duration.ofSeconds(60)) {
            for (lang in LanguageProfiles.availableIds()) {
                full(lang, "a".repeat(100_000))
                full(lang, "<a>".repeat(20_000) + "</a>".repeat(20_000))
                full(lang, "[".repeat(30_000) + "]".repeat(30_000))
                full(lang, (0 until 600).joinToString("\n") { " ".repeat(it) + "k: v" })
            }
        }
    }

    private fun bigXml(chars: Int): List<String> {
        val out = ArrayList<String>()
        out += "<?xml version=\"1.0\"?>"; out += "<root>"
        var n = 0; var i = 0
        while (n < chars) {
            val block = listOf("  <item id=\"$i\" kind='x'>", "    <name>Name $i &amp; co</name>", "    <!-- note $i -->", "    <data><![CDATA[ <raw> $i ]]></data>", "    <empty/>", "  </item>")
            out += block; n += block.sumOf { it.length + 1 }; i++
        }
        out += "</root>"
        return out
    }

    private fun bigYaml(chars: Int): List<String> {
        val out = ArrayList<String>()
        var n = 0; var i = 0
        while (n < chars) {
            val block = listOf("service$i:", "  name: svc $i # c", "  ports:", "    - 80", "    - 443", "  env:", "    - name: A", "      value: \"x\"", "  script: |", "    echo hi: there", "    exit 0")
            out += block; n += block.sumOf { it.length + 1 }; i++
        }
        return out
    }

    @Test fun foldingAFiveMegabyteXmlAndYamlIsFast() {
        for ((lang, lines) in listOf("xml" to bigXml(5_000_000), "yaml" to bigYaml(5_000_000), "html" to bigXml(5_000_000))) {
            val t0 = System.nanoTime()
            val folds = FoldingEngine.compute(lines, LanguageProfiles.get(lang).fold)
            val ms = (System.nanoTime() - t0) / 1_000_000
            assertTrue(folds.size > 10_000, "$lang found ${folds.size} folds")
            assertTrue(ms < 8_000, "$lang folding of ${lines.size} lines took $ms ms")
        }
    }

    @Test fun stateTrackingAcrossAHugeDocumentIsLinear() {
        val lines = bigXml(5_000_000)
        val t0 = System.nanoTime()
        var s = 0
        for (l in lines) s = RegexSyntaxHighlighter.endState("xml", l, s)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < 5_000, "endState over ${lines.size} lines took $ms ms")
    }

    @Test fun editorStateCacheKeepsLastLinePaintFastOnALargeDocument() {
        val lines = bigXml(3_000_000)
        val e = CodeEditor().apply { setSize(900, 400); setLanguage("xml"); setText(lines.joinToString("\n")) }
        val t0 = System.nanoTime()
        e.lineTokens(lines.size - 2) // first jump to the end: computes the state of every line above once
        val first = (System.nanoTime() - t0) / 1_000_000
        val t1 = System.nanoTime()
        repeat(200) { e.lineTokens(lines.size - 2 - it) }
        val again = (System.nanoTime() - t1) / 1_000_000
        assertTrue(first < 5_000, "first jump took $first ms")
        assertTrue(again < 1_000, "200 cached lines took $again ms")
        fixture("xml.xml")
    }
}
