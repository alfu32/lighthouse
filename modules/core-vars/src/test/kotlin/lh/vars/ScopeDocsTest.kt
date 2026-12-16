package lh.vars

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Docs and code cannot drift: the precedence table of docs/variables.md is generated from [Scope] and [ScopeDocs]. */
class ScopeDocsTest {
    @Test
    fun everyScopeIsDocumentedOnceInPrecedenceOrder() {
        assertEquals(Scope.entries.toList(), ScopeDocs.all.map { it.scope }.sortedBy { it.ordinal })
        assertEquals(Scope.entries.size, ScopeDocs.all.size)
        assertEquals(
            listOf("iteration data", "runtime", "request", "folder", "environment", "collection", "global"),
            Scope.entries.asReversed().map { it.label },
        )
        assertEquals("iteration data › runtime › request › folder › environment › collection › global", ScopeDocs.legend())
    }

    @Test
    fun highestOrdinalWinsInTheContext() {
        val ctx = VariableContext()
        Scope.entries.forEach { ctx.set(it, "x", it.label) }
        assertEquals("iteration data", ctx.resolve("x")!!.value)
        assertEquals(Scope.entries.asReversed().map { it.label }, ctx.definitions("x").map { it.value })
        ctx.unset(Scope.ITERATION_DATA, "x")
        assertEquals("runtime", ctx.resolve("x")!!.value)
    }

    @Test
    fun theDocumentedTableIsTheGeneratedOne() {
        val file = generateSequence(Path.of("").toAbsolutePath()) { it.parent }.map { it.resolve("docs/variables.md") }.first { Files.isRegularFile(it) }
        val text = Files.readString(file)
        val start = "<!-- scope-table:start -->"
        val end = "<!-- scope-table:end -->"
        assertTrue(start in text && end in text, "docs/variables.md needs the $start ... $end markers")
        val actual = text.substringAfter(start).substringBefore(end).trim()
        val expected = ScopeDocs.markdownTable()
        if (actual != expected) {
            val out = Path.of("build/generated-scope-table.md"); Files.createDirectories(out.parent); Files.writeString(out, expected + "\n")
        }
        assertEquals(expected, actual, "docs/variables.md scope table is stale; the generated one is in modules/core-vars/build/generated-scope-table.md")
    }
}
