package lh.app

import lh.app.vm.KeyValueText
import lh.app.vm.KeyValueTextSession
import lh.app.vm.KvKind
import lh.app.vm.TextFormat
import lh.model.KeyValue
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Text view of the key/value editors, without any Swing: conversion both ways, problems, and echo handling. */
class KeyValueTextTest {
    private val mixed = listOf(
        KeyValue("host", "api.example.com"),
        KeyValue("legacy", "off", enabled = false),
        KeyValue("token", "abc{{suffix}}", secret = true),
        KeyValue("old", "x", enabled = false, secret = true),
        KeyValue("url", "https://{{host}}/v1"),
    )

    @Test
    fun propertiesKeepOrderDisabledAndSecretRows() {
        val s = KeyValueTextSession(KvKind.VARIABLES, mixed, TextFormat.PROPERTIES)
        assertEquals(listOf("host=api.example.com", "#! legacy=off", "@secret token=abc{{suffix}}", "#! @secret old=x", "url=https://{{host}}/v1"), s.text.lines().filter { it.isNotBlank() })
        assertEquals(mixed, KeyValueText.parse(TextFormat.PROPERTIES, s.text).value, "table -> text -> table is lossless")
        assertFalse(s.lossy)
        assertNull(s.edit(s.text), "re-reading the text we wrote changes nothing")
    }

    @Test
    fun yamlWritesNestedScopesAndReadsAbsoluteNames() {
        val rows = listOf(
            KeyValue("scope.subscope.var1", "value/{{expression}}"),
            KeyValue("scope.subscope.varn", "second"),
            KeyValue("top", "1"),
        )
        val s = KeyValueTextSession(KvKind.VARIABLES, rows, TextFormat.YAML)
        val lines = s.text.lines()
        assertContains(lines, "scope:")
        assertTrue(lines.any { it.trim() == "subscope:" }, s.text)
        assertTrue(lines.any { it.trim().startsWith("var1:") && it.contains("{{expression}}") }, s.text)
        assertEquals(rows, KeyValueText.parse(TextFormat.YAML, s.text).value)

        val typed = "scope:\n  subscope:\n    var1: changed\n    varn: second\ntop: 1\n"
        val committed = assertNotNull(s.edit(typed))
        assertEquals(listOf("scope.subscope.var1" to "changed", "scope.subscope.varn" to "second", "top" to "1"), committed.map { it.key to it.value })
    }

    @Test
    fun yamlKeepsDisabledAndSecretFlags() {
        val rows = listOf(KeyValue("a.b", "1", secret = true), KeyValue("a.c", "2", enabled = false), KeyValue("a.d", "3", enabled = false, secret = true))
        assertEquals(rows, KeyValueText.parse(TextFormat.YAML, KeyValueText.format(TextFormat.YAML, rows)).value)
    }

    @Test
    fun headersRoundTripWithDisabledRowsDuplicatesAndExpressions() {
        val rows = listOf(
            KeyValue("Content-Type", "application/json"),
            KeyValue("X-Debug", "1", enabled = false),
            KeyValue("Set-Cookie", "a=1"), KeyValue("Set-Cookie", "b=2"),
            KeyValue("Authorization", "Bearer {{token}}"),
            KeyValue("X-Url", "{{scheme:host}}/x"),
        )
        val s = KeyValueTextSession(KvKind.HEADERS, rows)
        assertEquals(TextFormat.HEADERS, s.format)
        assertContains(s.text.lines(), "Content-Type: application/json")
        assertContains(s.text.lines(), "# X-Debug: 1")
        assertEquals(rows, KeyValueText.parse(TextFormat.HEADERS, s.text).value)
    }

    @Test
    fun aHalfTypedLineNeverDropsRowsFromTheModel() {
        val s = KeyValueTextSession(KvKind.VARIABLES, listOf(KeyValue("a", "1")), TextFormat.PROPERTIES)
        assertNull(s.edit("a=1\nhalf typed"), "nothing is applied while the text has a problem")
        assertEquals(listOf(KeyValue("a", "1")), s.rows)
        assertFalse(s.canLeave)
        assertEquals(2, s.issues.single().line)
        assertTrue(s.issues.single().message.isNotBlank())

        val fixed = assertNotNull(s.edit("a=1\nb=2"))
        assertEquals(listOf(KeyValue("a", "1"), KeyValue("b", "2")), fixed)
        assertTrue(s.canLeave)
        assertTrue(s.issues.isEmpty())
    }

    @Test
    fun theEchoOfOurOwnEditDoesNotRewriteWhatTheUserIsTyping() {
        val s = KeyValueTextSession(KvKind.VARIABLES, emptyList(), TextFormat.PROPERTIES)
        val rows = assertNotNull(s.edit("a = 1\n# my note\n"))
        assertFalse(s.external(rows), "the model echoing our rows back leaves the text (and caret) alone")
        assertEquals("a = 1\n# my note\n", s.text)

        s.edit("a = 1\nbroken")
        assertFalse(s.external(rows), "same rows while unparsable text is in progress: keep the text")
        assertEquals("a = 1\nbroken", s.text)

        assertTrue(s.external(listOf(KeyValue("z", "9"))), "a real outside change (revert, reload) rewrites the text")
        assertEquals("z=9", s.text.trim())
        assertTrue(s.issues.isEmpty())
    }

    @Test
    fun switchingSyntaxKeepsTheRowsAndIsRefusedWhileTheTextHasProblems() {
        val rows = listOf(KeyValue("db.host", "h"), KeyValue("db.port", "5432", secret = true))
        val s = KeyValueTextSession(KvKind.VARIABLES, rows, TextFormat.PROPERTIES)
        assertTrue(s.switchFormat(TextFormat.YAML))
        assertEquals(TextFormat.YAML, s.format)
        assertTrue(s.text.contains("db:"))
        assertEquals(rows, KeyValueText.parse(TextFormat.YAML, s.text).value)

        s.edit("db:\n  host: [unclosed")
        assertFalse(s.canLeave)
        assertFalse(s.switchFormat(TextFormat.PROPERTIES), "refused: the text cannot be read")
        assertEquals(TextFormat.YAML, s.format)

        s.discard()
        assertTrue(s.canLeave)
        assertTrue(s.switchFormat(TextFormat.PROPERTIES))
        assertEquals(rows, KeyValueText.parse(TextFormat.PROPERTIES, s.text).value)
    }

    @Test
    fun envFilesCanBePastedWithExport() {
        val pasted = "# from .env\nexport API_URL=https://x/v1\n  export  TOKEN=abc\nexport = literal\nPLAIN=1\n"
        val r = KeyValueText.parse(TextFormat.PROPERTIES, pasted)
        assertEquals(emptyList(), r.issues)
        assertEquals(listOf("API_URL" to "https://x/v1", "TOKEN" to "abc", "export" to "literal", "PLAIN" to "1"), r.value.map { it.key to it.value })
    }

    @Test
    fun headerAndVariableFormatsAreNotInterchangeable() {
        assertEquals(listOf(TextFormat.HEADERS), KeyValueText.formatsFor(KvKind.HEADERS))
        assertEquals(listOf(TextFormat.PROPERTIES, TextFormat.YAML), KeyValueText.formatsFor(KvKind.VARIABLES))
        val s = KeyValueTextSession(KvKind.HEADERS)
        val failure = runCatching { s.switchFormat(TextFormat.YAML) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun aNameThatIsAlsoAScopeStaysLosslessInYaml() {
        val rows = listOf(KeyValue("a", "1"), KeyValue("a.b", "2"))
        val s = KeyValueTextSession(KvKind.VARIABLES, rows, TextFormat.YAML)
        assertFalse(s.lossy, "the codec writes a flat quoted key for it")
        assertEquals(rows, KeyValueText.parse(TextFormat.YAML, s.text).value)
    }

    @Test
    fun entriesTheSyntaxCannotCarryAreFlaggedAsLossy() {
        // the header syntax has no secret flag
        val s = KeyValueTextSession(KvKind.HEADERS, listOf(KeyValue("Authorization", "Bearer x", secret = true)))
        assertTrue(s.lossy)
        assertFalse(KeyValueTextSession(KvKind.HEADERS, listOf(KeyValue("Accept", "*/*"))).lossy)
    }
}
