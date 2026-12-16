package lh.editor

import lh.editor.LangSupport.fixture
import lh.editor.LangSupport.roleAt
import lh.editor.TokenRole.*
import lh.editor.TokenRole.String as Str
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Token roles at chosen offsets of one realistic sample per language (src/test/resources/lang). */
class LanguageTokensTest {
    private data class C(val needle: String, val role: TokenRole?, val nth: Int = 0)

    private fun check(lang: String, file: String, vararg checks: C) {
        val text = fixture(file).trimEnd('\n')
        for (c in checks) assertEquals(c.role, roleAt(lang, text, c.needle, c.nth), "$lang: '${c.needle}' #${c.nth}")
    }

    @Test fun json() = check("json", "json.json", C("\"name\"", Property), C("\"Lighthouse\"", Str), C("3", Number), C("-1.5e3", null).let { C("1.5e3", Number) },
        C("true", Keyword), C("null", Keyword), C("\"a\"", Str), C("\"url\"", Property))

    @Test fun jsonc() = check("jsonc", "jsonc.jsonc", C("// a line", Comment), C("/* inline", Comment), C("'single'", Property), C("multi", Comment), C("line */", Comment), C("\"n\"", Property))

    @Test fun xml() = check("xml", "xml.xml",
        C("xml version", Keyword).let { C("<?xml", Keyword) }, C("version", Attribute), C("\"1.0\"", Str), C("soap:Envelope", Tag), C("xmlns:a", Attribute), C("a comment", Comment), C("over two", Comment),
        C("a:Get", Tag), C("kind", Attribute), C("&amp;", Value), C("not-a-tag", Str), C("if (a < b)", Str), C("]]></script>", Str), C("script", Tag, 1))

    @Test fun html() = check("html", "html.html", C("<!DOCTYPE", Keyword), C("html", Tag, 1), C("lang", Attribute), C("\"en\"", Str), C("meta", Tag), C("id", Attribute), C("div", Tag, 1))

    @Test fun yaml() = check("yaml", "yaml.yaml",
        C("# header", Comment), C("name", Property), C("1.2", Number), C("true", Keyword), C("it's", null), C("\"string\"", Str), C("# trailing", Comment), C("items", Property), C("id", Property), C("title", Property),
        C("host", Property, 1), C("80", Number), C("z", Property),
        C("|", Keyword), C("echo", Str), C("hello: world", Str), C("# not a comment", Str), C("exit 0", Str), C(">-", Keyword), C("some folded", Str), C("text", Str), C("after", Property),
        C("&base", Type), C("*base", Type), C("---", Keyword), C("second: doc", Property))

    @Test fun properties() = check("properties", "properties.properties", C("# comment", Comment), C("base.url", Property), C("{{host}}", null), C("timeout", Property), C("true", Keyword), C("export", Keyword), C("TOKEN", Property))

    @Test fun ini() = check("ini", "ini.ini", C("; comment", Comment), C("[server]", Tag), C("host", Property), C("8080", Number), C("retries", Property), C("yes", Keyword))

    @Test fun toml() = check("toml", "toml.toml", C("# comment", Comment), C("title", Property), C("\"TOML\"", Str), C("[owner]", Tag), C("1979-05-27T07:32:00Z", Number), C("[[products]]", Tag),
        C("multi \"line\"", Str), C("string\"\"\"", Str), C("ok", Property), C("true", Keyword))

    @Test fun headers() = check("headers", "headers.headers", C("# a comment", Comment), C("Content-Type", Property), C("Authorization", Property))

    @Test fun csv() = check("csv", "csv.csv", C(",", Keyword), C("\"Widget, large\"", Str), C("9.99", Number))

    @Test fun http() = check("http", "http.http",
        C("POST", Keyword), C("/orders?x=1", Value), C("HTTP/1.1", Type), C("Host", Property), C("Content-Type", Property),
        C("\"sku\"", Property), C("\"A-100\"", Str), C("2", Number), C("null", Keyword), // JSON body of the request
        C("HTTP/1.1", Type, 1), C("201", Number), C("Location", Property),
        C("order id", Tag), C("id=", Attribute), C("\"42\"", Str), C("status", Tag)) // XML body of the response

    @Test fun diff() = check("diff", "diff.diff", C("diff --git", Keyword), C("--- a/a.txt", Keyword), C("+++ b/a.txt", Keyword), C("@@ -1,3", Function), C("-removed", Deleted), C("+added", Inserted), C("context", null))

    @Test fun pem() = check("pem", "pem.pem", C("-----BEGIN", Keyword), C("MIIB", Str), C("-----END", Keyword))

    @Test fun markdown() = check("markdown", "markdown.md", C("# Title", Keyword), C("`code`", Str), C("**bold**", Type), C("[link]", Function), C("- item", Keyword), C("```kotlin", Keyword),
        C("val x = 1", Str), C("# not a heading", Str), C("### Sub", Keyword), C(">", Comment))

    @Test fun javascript() = check("javascript", "javascript.js", C("// region", Comment), C("const", Keyword), C("`http", Str), C("second line`", Str), C("// trailing", Comment), C("function", Keyword), C("f(a", Function),
        C("2", Number), C("block", Comment), C("comment */", Comment), C("null", Keyword), C("0x1F", Number), C("1_000", Number), C("\"k\"", Str), C("'v'", Str), C("@decorator", Function))

    @Test fun typescript() = check("typescript", "typescript.ts", C("interface", Keyword), C("User", Type), C("number", Type), C("\"admin\"", Str), C("as", Keyword), C("await", Keyword))

    @Test fun graphql() = check("graphql", "graphql.graphql", C("# comment", Comment), C("query", Keyword), C("\$id", Value), C("ID", Type), C("@cached", Function), C("doc", Str), C("string \"\"\"", Str), C("first", Property))

    @Test fun protobuf() = check("protobuf", "protobuf.proto", C("syntax", Keyword), C("\"proto3\"", Str), C("// c", Comment), C("message", Keyword), C("repeated", Keyword), C("int32", Type), C("block", Comment), C("comment */", Comment), C("rpc", Keyword))

    @Test fun python() = check("python", "python.py", C("import", Keyword), C("@decorator", Function), C("class", Keyword), C("Doc string", Str), C("over lines {", Str), C("def", Keyword), C("0x10", Number),
        C("# comment", Comment), C("'''a", Str), C("b'''", Str), C("None", Keyword), C("True", Keyword))

    @Test fun shell() = check("shellscript", "shellscript.sh", C("#!/bin/sh", Comment), C("curl", Function), C("-X", Attribute), C("'https", Str), C("-H", Attribute), C("\"Content-Type", Str), C("--data-raw", Attribute),
        C("\"a\": \"it is\"", Str), C("}'", Str), C("# done", Comment), C("if", Keyword), C("\${TOKEN}", Variable), C("fi", Keyword))

    @Test fun sql() = check("sql", "sql.sql", C("-- comment", Comment), C("SELECT", Keyword), C("COUNT", Function), C("'it", Str), C("FROM", Keyword), C("block", Comment), C("comment */", Comment), C("18", Number), C("\"x%\"", Str), C("INT", Type), C("VARCHAR", Type))

    @Test fun css() = check("css", "css.css", C("/* c */", Comment), C("@media", Keyword), C("600px", Number), C(".a", Tag), C("#b", Tag), C("color", Property), C("#fff", Number), C("10px", Number), C("!important", Keyword), C("\"x.png\"", Str))

    @Test fun java() = check("java", "java.java", C("package", Keyword), C("/** doc", Comment), C("more */", Comment), C("@Override", Function), C("class", Keyword), C("0xFF", Number), C("\"\"\"", Str), C("text block {", Str), C("null", Keyword), C("throw", Keyword), C("\"x\"", Str))

    @Test fun kotlin() = check("kotlin", "kotlin.kt", C("package", Keyword), C("@Suppress", Function), C("data", Keyword), C("Int", Type), C("\"\"\"raw", Str), C("\$x\"\"\"", Str), C("// end", Comment))

    @Test fun go() = check("go", "go.go", C("package", Keyword), C("func", Keyword), C("`raw", Str), C("string {`", Str), C("\"hi\"", Str), C("'x'", Str), C("3.5", Number), C("// c", Comment))

    @Test fun rust() = check("rust", "rust.rs", C("#[derive(Debug)]", Function), C("struct", Keyword), C("'a", Type), C("'x'", Str), C("println", Function), C("\"hi {}\"", Str), C("/* b", Comment), C("c */", Comment))

    @Test fun csharp() = check("csharp", "csharp.cs", C("using", Keyword), C("namespace", Keyword), C("async", Keyword), C("string", Type), C("var", Keyword), C("return", Keyword))

    @Test fun cpp() = check("cpp", "cpp.cpp", C("#include", Keyword), C("<vector>", Str), C("// c", Comment), C("template", Keyword), C("virtual", Keyword), C("nullptr", Keyword))

    @Test fun c() = check("c", "c.c", C("#include", Keyword), C("<stdio.h>", Str), C("#define", Keyword), C("int", Type), C("\"hi\\n\"", Str), C("/* c */", Comment))

    @Test fun objectiveC() = check("objective-c", "objective-c.m", C("#import", Keyword), C("@interface", Keyword), C("@property", Keyword), C("nonatomic", Keyword), C("@end", Keyword))

    @Test fun php() = check("php", "php.php", C("<?php", Keyword), C("// c", Comment), C("namespace", Keyword), C("\$x", Variable), C("function", Keyword), C("?>", Keyword))

    @Test fun ruby() = check("ruby", "ruby.rb", C("# comment", Comment), C("class", Keyword), C(":x", Value), C("def", Keyword), C("@z", Variable), C("\"hi #{y}\"", Str), C("=begin", Comment), C("block", Comment), C("=end", Comment))

    @Test fun swift() = check("swift", "swift.swift", C("import", Keyword), C("// c", Comment), C("struct", Keyword), C("\"\"\"", Str), C("multi", Str))

    @Test fun dart() = check("dart", "dart.dart", C("import", Keyword), C("'dart:io'", Str), C("class", Keyword), C("async", Keyword), C("'hi \$x'", Str))

    @Test fun powershell() = check("powershell", "powershell.ps1", C("# comment", Comment), C("\$x", Variable), C("\"hi\"", Str), C("Invoke-RestMethod", Function), C("-Uri", Attribute), C("block", Comment, 0), C("comment #>", Comment), C("@\"", Str), C("here", Str), C("\"@", Str))

    @Test fun r() = check("r", "r.r", C("# comment", Comment), C("<-", Keyword), C("function", Keyword), C("TRUE", Keyword), C("NULL", Keyword))

    @Test fun scala() = check("scala", "scala.scala", C("object", Keyword), C("val", Keyword), C("Int", Type), C("def", Keyword), C("\"\"\"raw", Str), C("text\"\"\"", Str))

    @Test fun elixir() = check("elixir", "elixir.ex", C("defmodule", Keyword), C("# comment", Comment), C(":ok", Value), C("@doc", Function), C("\"\"\"", Str), C("doc", Str, 1))

    @Test fun lua() = check("lua", "lua.lua", C("-- comment", Comment), C("local", Keyword), C("--[[ block", Comment), C("comment ]]", Comment), C("[[long", Str), C("string]]", Str), C("function", Keyword))

    @Test fun perl() = check("perl", "perl.pl", C("# comment", Comment), C("my", Keyword), C("\$x", Variable), C("\"hi\"", Str), C("sub", Keyword))

    @Test fun groovy() = check("groovy", "groovy.groovy", C("def", Keyword), C("// c", Comment), C("'''multi", Str), C("line'''", Str))

    @Test fun dockerfile() = check("dockerfile", "dockerfile.dockerfile", C("# comment", Comment), C("FROM", Keyword), C("AS", Keyword), C("ENV", Keyword), C("\"two\"", Str), C("RUN", Keyword), C("--no-cache", Attribute), C("\${A}", Variable))

    @Test fun hcl() = check("hcl", "hcl.tf", C("# comment", Comment), C("resource", Keyword), C("\"aws_s3_bucket\"", Str), C("bucket =", Property), C("\${var.env}", Variable), C("count", Property), C("Name", Property), C("\"x\"", Str))

    @Test fun nginx() = check("nginx", "nginx.conf", C("# comment", Comment), C("server", Keyword), C("listen", Keyword), C("80", Number), C("server_name", Keyword), C("location", Keyword), C("proxy_pass", Keyword), C("10m", Number), C("127.0", null))

    // ---- cross-cutting ----------------------------------------------------------------------------------

    @Test fun everyFixtureHasATestAndEveryProfileHasAFixture() {
        val tested = setOf("json", "jsonc", "xml", "html", "yaml", "properties", "ini", "toml", "headers", "csv", "http", "diff", "pem", "markdown", "javascript", "typescript", "graphql", "protobuf", "python",
            "shellscript", "sql", "css", "java", "kotlin", "go", "rust", "csharp", "cpp", "c", "objective-c", "php", "ruby", "swift", "dart", "powershell", "r", "scala", "elixir", "lua", "perl", "groovy", "dockerfile", "hcl", "nginx")
        val ids = LanguageProfiles.availableIds().toSet() - "plain"
        assertEquals(emptySet(), ids - tested, "profiles without a fixture test")
        assertEquals(emptySet(), tested - ids, "tests for unknown profiles")
    }

    @Test fun variablesStayHighlightedOnTopOfEveryLanguageIncludingContinuationLines() {
        val hook = VariableHook.Default
        for (lang in LanguageProfiles.availableIds()) {
            for (state in listOf(0, 1, 2, 40, 100, 1000, 2000, 3000)) {
                val line = "x {{var}} y"
                val r = RegexSyntaxHighlighter.highlightWithState(lang, line, state, palette = LangSupport.palette, variableHook = hook)
                val at = line.indexOf("var")
                val t = r.tokens.firstOrNull { at >= it.start && at < it.endExclusive }
                assertEquals(LangSupport.palette.variable, t?.color, "$lang state $state")
            }
        }
    }

    @Test fun propertyNamesAreNotKeywordsAndUnknownIdsAreAliasedOrPlain() {
        assertEquals("shellscript", LanguageProfiles.normalize("shell"))
        assertEquals("hcl", LanguageProfiles.normalize("terraform"))
        assertEquals("objective-c", LanguageProfiles.normalize("objc"))
        assertEquals("jsonc", LanguageProfiles.normalize("json5"))
        assertNull(roleAt("plain", "SELECT 1", "SELECT"))
        assertTrue(LanguageProfiles.isKnown("nginx"))
    }
}
