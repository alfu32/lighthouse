package lh.editor

import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test

/** Opt-in: `LH_BENCH=1 ./gradlew :lh-editor:test --tests '*Benchmark*' -i` (default size 20 MB, `LH_BENCH_MB`). */
class LargeDocumentBenchmarkTest {
    @Test fun tokenizeAndFoldLargeJson() {
        assumeTrue(System.getenv("LH_BENCH") == "1")
        val targetMb = System.getenv("LH_BENCH_MB")?.toIntOrNull() ?: 20
        val sb = StringBuilder(targetMb shl 20)
        sb.append("{\n  \"items\": [\n")
        var i = 0
        while (sb.length < (targetMb shl 20)) {
            sb.append("    { \"id\": ").append(i++).append(", \"name\": \"item-").append(i).append("\", \"tags\": [\"a\", \"b\"], \"ok\": true, \"url\": \"{{baseUrl}}/x/").append(i).append("\" },\n")
        }
        sb.append("    {}\n  ]\n}\n")
        val text = sb.toString()
        val t0 = System.nanoTime()
        val lines = text.split('\n')
        val t1 = System.nanoTime()
        val folds = FoldingEngine.compute(lines, LanguageProfiles.get("json").fold)
        val t2 = System.nanoTime()
        var tokens = 0L
        for (l in lines) tokens += RegexSyntaxHighlighter.highlightLine("json", l).size
        val t3 = System.nanoTime()
        // viewport cost: what the UI actually does per repaint (60 visible lines)
        val t4 = System.nanoTime()
        repeat(100) { r -> for (k in 0 until 60) RegexSyntaxHighlighter.highlightLine("json", lines[r * 60 + k]) }
        val t5 = System.nanoTime()
        fun ms(a: Long, b: Long) = (b - a) / 1_000_000
        println("BENCH size=${text.length / (1 shl 20)}MB lines=${lines.size} folds=${folds.size} tokens=$tokens")
        println("BENCH split=${ms(t0, t1)}ms fold=${ms(t1, t2)}ms tokenizeAll=${ms(t2, t3)}ms viewportRepaint(60 lines)=${ms(t4, t5) / 100.0}ms avg")
    }
}
