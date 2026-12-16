package lh.app

import lh.app.ui.CodegenLanguages
import lh.app.ui.EditorSpot
import lh.app.vm.ResponseViews
import lh.app.vm.TextFormat
import lh.codegen.Generator
import lh.editor.LanguageProfiles
import lh.editor.Languages
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Every language id the app uses resolves to a registered profile, content types and sniffing pick the right one, the docs list every editor. */
class EditorLanguagesTest {
    private val root: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").exists() }

    @Test fun everyEditorSpotResolvesToARegisteredProfile() {
        for (s in EditorSpot.entries) {
            assertTrue(LanguageProfiles.isKnown(s.language), "${s.name}: '${s.language}' has no profile")
            assertEquals(s.language, LanguageProfiles.normalize(s.language), "${s.name} should use the canonical id")
        }
        for (f in TextFormat.entries) assertTrue(LanguageProfiles.isKnown(f.language), f.name)
    }

    @Test fun everyLanguageLiteralInTheAppSourcesResolves() {
        val src = File(root, "modules/app-desktop/src/main/kotlin")
        val call = Regex("""(?:newEditor|setLanguage|openReadOnly|openReadOnlyFile|editor)\((?:[^()"]|\([^()]*\))*?"([A-Za-z0-9+/_.:-]*)"""")
        val seen = sortedSetOf<String>()
        for (f in src.walkTopDown().filter { it.extension == "kt" }) {
            for (m in call.findAll(f.readText())) {
                val id = m.groupValues[1]
                // `editor("name"...` style helpers take the language first; openReadOnly(text, "lang") takes it last; plain strings that are not ids are skipped by the shape above
                if (id.contains('-') && !LanguageProfiles.isKnown(id)) continue // element names such as "proto-pre"
                seen += id
                assertTrue(LanguageProfiles.isKnown(id), "${f.name}: language literal '$id' has no profile")
            }
        }
        assertTrue(seen.isNotEmpty())
    }

    @Test fun everyCodegenTargetLanguageHasAProfile() {
        val gen = Generator()
        val targets = gen.targets()
        assertTrue(targets.size > 30, "targets: ${targets.size}")
        val missing = mutableListOf<String>()
        val languages = sortedSetOf<String>()
        for (t in targets) {
            val kind = t.substringBefore('/'); val name = t.substringAfter('/')
            val lang = gen.spec(kind, name).language
            if (lang.isBlank()) continue
            languages += lang
            val mapped = CodegenLanguages.editorLanguage(lang)
            if (mapped == Languages.PLAIN) missing += "$t ($lang)"
        }
        assertEquals(emptyList(), missing, "codegen targets without an editor language")
        assertTrue(languages.size >= 20, languages.toString())
    }

    @Test fun contentTypesPickTheLanguage() {
        val cases = listOf(
            "application/json" to "json", "application/json; charset=utf-8" to "json", "application/problem+json" to "json", "application/vnd.api+json" to "json",
            "text/xml" to "xml", "application/xml" to "xml", "application/soap+xml; charset=utf-8" to "xml", "image/svg+xml" to "xml", "application/atom+xml" to "xml",
            "text/html; charset=UTF-8" to "html", "application/xhtml+xml" to "html",
            "application/yaml" to "yaml", "application/x-yaml" to "yaml", "text/yaml" to "yaml", "text/x-yaml" to "yaml",
            "application/javascript" to "javascript", "text/javascript" to "javascript", "application/graphql" to "graphql", "text/markdown" to "markdown",
            "text/css" to "css", "text/csv" to "csv", "application/toml" to "toml", "application/sql" to "sql", "text/x-diff" to "diff",
        )
        for ((ct, lang) in cases) assertEquals(lang, Languages.forContentType(ct, ""), ct)
        assertEquals("plain", Languages.forContentType("text/plain", "just some text"))
        assertEquals("plain", Languages.forContentType(null, ""))
        assertEquals("plain", Languages.forContentType("application/octet-stream", ""))
    }

    @Test fun sniffingFallsBackOnTheContent() {
        for (ct in listOf(null, "text/plain", "application/octet-stream", "")) {
            assertEquals("json", Languages.forContentType(ct, "  {\"a\": 1}"), "$ct")
            assertEquals("json", Languages.forContentType(ct, "[1, 2]"))
            assertEquals("json", Languages.forContentType(ct, "[{\"a\":1}]"))
            assertEquals("xml", Languages.forContentType(ct, "<?xml version=\"1.0\"?><a/>"))
            assertEquals("xml", Languages.forContentType(ct, "﻿<soap:Envelope xmlns:soap=\"x\"><soap:Body/></soap:Envelope>"))
            assertEquals("html", Languages.forContentType(ct, "<!DOCTYPE html><html></html>"))
            assertEquals("html", Languages.forContentType(ct, "<html><body></body></html>"))
            assertEquals("yaml", Languages.forContentType(ct, "---\na: 1\n"))
            assertEquals("yaml", Languages.forContentType(ct, "name: x\nitems:\n  - a\n  - b\n"))
            assertEquals("yaml", Languages.forContentType(ct, "- a: 1\n- a: 2\n"))
            assertEquals("pem", Languages.forContentType(ct, "-----BEGIN CERTIFICATE-----\nAAAA"))
            assertEquals("http", Languages.forContentType(ct, "HTTP/1.1 200 OK\nA: b"))
            assertEquals("plain", Languages.forContentType(ct, "Error: not found"))
            assertEquals("plain", Languages.forContentType(ct, "[INFO] starting up"))
            assertEquals("plain", Languages.forContentType(ct, "{{baseUrl}}/users"))
            assertEquals("plain", Languages.forContentType(ct, "<3 you"))
            assertEquals("plain", Languages.forContentType(ct, ""))
        }
        // the content type wins over the content
        assertEquals("json", Languages.forContentType("application/json", "<a/>"))
        // the response view uses the same function
        assertEquals("yaml", ResponseViews.languageOf("text/plain", "a: 1\nb: 2\n".toByteArray()))
        assertEquals("json", ResponseViews.languageOf(null, "{\"a\":1}".toByteArray()))
        assertNotEquals("plain", ResponseViews.languageOf("application/x-yaml", ByteArray(0)))
    }

    @Test fun messagesAreJsonWhenTheyLookLikeJson() {
        assertEquals("json", Languages.forMessage("{\"a\": 1"))
        assertEquals("plain", Languages.forMessage("{\"a\": 1", strict = true))
        assertEquals("json", Languages.forMessage("{\"a\": 1}", strict = true))
        assertEquals("plain", Languages.forMessage("hello"))
    }

    @Test fun fileNamesPickTheLanguage() {
        assertEquals("yaml", Languages.forFileName("a/b/orders.req.yaml"))
        assertEquals("dockerfile", Languages.forFileName("Dockerfile"))
        assertEquals("properties", Languages.forFileName(".env.local"))
        assertEquals("kotlin", Languages.forFileName("A.kt"))
        assertEquals("plain", Languages.forFileName("README"))
    }

    @Test fun theDocsListEveryEditorSpotAndEveryLanguage() {
        val doc = File(root, "docs/editor-languages.md").readText()
        for (s in EditorSpot.entries) assertTrue("`${s.name}`" in doc, "docs/editor-languages.md does not list ${s.name}")
        for (id in LanguageProfiles.availableIds()) assertTrue("`$id`" in doc, "docs/editor-languages.md does not list language $id")
        assertTrue("editor-languages.md" in File(root, "README.md").readText(), "README links the doc")
    }
}
