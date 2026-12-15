package lh.editor

enum class TokenRole { Keyword, Property, Tag, Attribute, Type, Function, Value, String, Number, Comment, Variable }

/**
 * A highlighting rule. [group]: 0 = whole match, n = capture group n, -1 = longest non-empty group
 * (falls back to the whole match). [priority] rules are applied before comment/string scanning.
 */
data class TokenRule(val regex: Regex, val role: TokenRole, val group: Int = -1, val priority: Boolean = false)

data class LanguageProfile(
    val id: String,
    val aliases: Set<String> = emptySet(),
    val rules: List<TokenRule> = emptyList(),
    val fold: FoldRules = FoldRules(),
    val lineComments: List<String> = emptyList(),
    val blockComment: Pair<String, String>? = null,
    val stringQuotes: Set<Char> = setOf('"', '\''),
    val tripleQuote: Boolean = false,
    val highlightNumbers: Boolean = true,
    /** `#` comments in YAML only start after whitespace. */
    val commentNeedsLeadingSpace: Boolean = false,
)

/** Registry of language profiles. Hosts can add their own with [register]. */
object LanguageProfiles {
    const val PLAIN = "plain"
    private val byId = linkedMapOf<String, LanguageProfile>()
    private val aliasIndex = linkedMapOf<String, String>()

    fun register(profile: LanguageProfile) {
        val key = normalizeKey(profile.id)
        byId[key] = profile
        aliasIndex[key] = key
        profile.aliases.forEach { aliasIndex[normalizeKey(it)] = key }
    }

    fun availableIds(): List<String> = byId.values.map { it.id }.sorted()

    /** Canonical id for [languageId] or [PLAIN] when unknown. */
    fun normalize(languageId: String): String = aliasIndex[normalizeKey(languageId)] ?: PLAIN

    fun get(languageId: String): LanguageProfile = byId.getValue(normalize(languageId))

    private fun normalizeKey(s: String) = s.trim().lowercase().removePrefix("language:").removePrefix("lang:")

    private fun kw(pattern: String, ignoreCase: Boolean = false) =
        TokenRule(Regex(pattern, if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()), TokenRole.Keyword)

    private val cLikeFold = FoldRules(lineComments = listOf("//"), blockComment = "/*" to "*/")

    private fun cLike(id: String, pattern: String, aliases: Set<String> = emptySet(), ignoreCase: Boolean = false, extra: List<TokenRule> = emptyList()) =
        LanguageProfile(
            id, aliases, extra + kw(pattern, ignoreCase), cLikeFold,
            lineComments = listOf("//"), blockComment = "/*" to "*/",
        )

    init {
        register(LanguageProfile(PLAIN, setOf("text", "txt", ""), fold = FoldRules.None, stringQuotes = emptySet(), highlightNumbers = false))

        register(
            LanguageProfile(
                "json", setOf("json5", "jsonc", "jsonl", "application/json"),
                rules = listOf(
                    TokenRule(Regex(""""(?:[^"\\]|\\.)*"(?=\s*:)"""), TokenRole.Property, group = 0, priority = true),
                    TokenRule(Regex("""\b(true|false|null)\b"""), TokenRole.Keyword, group = 1),
                ),
                fold = FoldRules(quotes = setOf('"')),
                stringQuotes = setOf('"'),
            ),
        )

        val htmlVoid = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")
        val markupRules = listOf(
            TokenRule(Regex("""</?\s*([A-Za-z][\w:.-]*)"""), TokenRole.Tag, group = 1),
            TokenRule(Regex("""\s([A-Za-z_:][\w:.-]*)(?==)"""), TokenRole.Attribute, group = 1),
            TokenRule(Regex("""=\s*("[^"]*"|'[^']*')"""), TokenRole.String, group = 1),
            TokenRule(Regex("""<[?!][^>]*>?"""), TokenRole.Keyword, group = 0),
            TokenRule(Regex("""&[A-Za-z#0-9]+;"""), TokenRole.Value, group = 0),
        )
        val markupBase = LanguageProfile(
            "xml", setOf("wsdl", "xsd", "svg", "soap", "application/xml", "text/xml"),
            rules = markupRules, fold = FoldRules(brackets = emptyList(), quotes = emptySet(), xml = XmlFold()),
            blockComment = "<!--" to "-->", stringQuotes = emptySet(), highlightNumbers = false,
        )
        register(markupBase)
        register(markupBase.copy(id = "html", aliases = setOf("htm", "xhtml", "text/html"), fold = markupBase.fold.copy(xml = XmlFold(htmlVoid))))

        register(
            LanguageProfile(
                "yaml", setOf("yml"),
                rules = listOf(
                    TokenRule(Regex("""^\s*(?:-\s+)?((?:"[^"]*"|'[^']*'|[^\s:#'"{}\[\],&*!|>%@`][^:#]*?))\s*:(?=\s|$)"""), TokenRole.Property, group = 1, priority = true),
                    TokenRule(Regex("""^---|^\.\.\.$"""), TokenRole.Keyword, group = 0),
                    TokenRule(Regex("""(?<![\w])(true|false|null|yes|no|~)(?![\w])""", RegexOption.IGNORE_CASE), TokenRole.Keyword, group = 1),
                    TokenRule(Regex("""[&*][\w-]+"""), TokenRole.Type, group = 0),
                ),
                fold = FoldRules(brackets = listOf('{' to '}', '[' to ']'), lineComments = listOf("#"), indent = IndentFold(false, "#")),
                lineComments = listOf("#"), commentNeedsLeadingSpace = true,
            ),
        )

        register(
            cLike(
                "javascript",
                """(@[a-zA-Z0-9_]+)|(^|\b)(function|class|extends|import|from|export|default|var|let|const|if|else|for|while|do|switch|case|break|continue|return|try|catch|finally|throw|new|this|super|async|await|yield|typeof|instanceof|of|in|true|false|null|undefined)($|\b)""",
                setOf("js", "node", "nodejs", "mjs", "cjs", "01-javascript", "text/javascript"),
            ).let { it.copy(stringQuotes = setOf('"', '\'', '`'), fold = it.fold.copy(quotes = setOf('"', '\'', '`'))) },
        )
        register(
            cLike(
                "typescript",
                """(@[a-zA-Z0-9_]+)|(^|\b)(import|from|export|default|class|extends|implements|interface|type|enum|namespace|module|public|private|protected|readonly|abstract|declare|const|let|var|if|else|for|while|do|switch|case|break|continue|return|try|catch|finally|throw|new|this|super|async|await|yield|as|is|keyof|typeof|true|false|null|undefined)($|\b)""",
                setOf("ts", "tsx"),
            ).let { it.copy(stringQuotes = setOf('"', '\'', '`'), fold = it.fold.copy(quotes = setOf('"', '\'', '`'))) },
        )

        val gqlWords = """(^|\b)(query|mutation|subscription|fragment|on|type|input|enum|interface|union|scalar|schema|extend|directive|implements|repeatable|true|false|null)($|\b)"""
        register(
            LanguageProfile(
                "graphql", setOf("gql", "graphqls"),
                rules = listOf(
                    kw(gqlWords),
                    TokenRule(Regex("""@[A-Za-z_]\w*"""), TokenRole.Function, group = 0),
                    TokenRule(Regex("""\$[A-Za-z_]\w*"""), TokenRole.Value, group = 0),
                    TokenRule(Regex("""\b(Int|Float|String|Boolean|ID)\b"""), TokenRole.Type, group = 1),
                ),
                fold = FoldRules(brackets = listOf('{' to '}', '(' to ')'), lineComments = listOf("#"), quotes = setOf('"')),
                lineComments = listOf("#"), stringQuotes = setOf('"'), tripleQuote = true,
            ),
        )

        register(
            cLike(
                "protobuf",
                """(^|\b)(syntax|package|import|public|weak|option|message|enum|service|rpc|returns|stream|repeated|optional|required|oneof|map|reserved|extend|extensions|to|max|true|false)($|\b)""",
                setOf("proto", "proto3"),
                extra = listOf(TokenRule(Regex("""\b(double|float|int32|int64|uint32|uint64|sint32|sint64|fixed32|fixed64|sfixed32|sfixed64|bool|string|bytes)\b"""), TokenRole.Type, group = 1)),
            ),
        )

        register(
            LanguageProfile(
                "python", setOf("py"),
                rules = listOf(kw("""(@[a-zA-Z0-9_.]+)|(^|\b)(import|from|as|class|def|async|await|if|elif|else|for|while|try|except|finally|with|return|yield|lambda|nonlocal|global|pass|break|continue|raise|None|True|False)($|\b)""")),
                fold = FoldRules(brackets = listOf('{' to '}', '[' to ']', '(' to ')'), lineComments = listOf("#"), indent = IndentFold(true, "#")),
                lineComments = listOf("#"),
            ),
        )

        // Ported from the original Threadwork built-ins (keyword highlighting + brace folding).
        register(cLike("c", """(^|\b)(#[a-z]+|auto|break|case|char|const|continue|default|do|double|else|enum|extern|float|for|goto|if|int|long|register|return|short|signed|sizeof|static|struct|switch|typedef|union|unsigned|void|volatile|while)($|\b)"""))
        register(cLike("cpp", """(^|\b)(class|namespace|template|typename|using|auto|constexpr|virtual|override|public|private|protected|if|else|for|while|return)($|\b)""", setOf("c++", "cc", "cxx", "hpp", "hxx")))
        register(cLike("csharp", """(^|\b)(namespace|using|class|struct|interface|enum|public|private|protected|internal|async|await|var|if|else|for|foreach|while|return)($|\b)""", setOf("cs", "c#")))
        register(cLike("go", """(^|\b)(package|import|func|type|struct|interface|const|var|if|else|for|range|go|defer|return)($|\b)"""))
        register(cLike("java", """(@[a-zA-Z0-9_]+)|(^|\b)(package|import|class|interface|enum|extends|implements|public|private|protected|static|final|void|int|if|else|for|while|return|try|catch|finally|new|this|super|break|continue)($|\b)"""))
        register(cLike("kotlin", """(@[a-zA-Z0-9_]+)|(^|\b)(override|operator|public|private|protected|companion|package|import|class|interface|object|data|sealed|enum|fun|val|var|if|else|for|while|when|return|this|super|is|in|as|break|continue|null)($|\b)""", setOf("kt", "kts")))
        register(cLike("rust", """(^|\b)(crate|mod|use|pub|fn|struct|enum|trait|impl|type|const|static|let|mut|if|else|match|loop|while|for|in|move|async|await|unsafe|return)($|\b)""", setOf("rs")))
        register(cLike("css", """(^|\b)(color|background|margin|padding|border|display|position|flex|grid|font|width|height)\s*:"""))
        register(
            LanguageProfile(
                "sql", rules = listOf(kw("""(^|\b)(SELECT|INSERT|UPDATE|DELETE|FROM|WHERE|JOIN|INNER|LEFT|RIGHT|FULL|ON|GROUP BY|ORDER BY|HAVING|LIMIT|OFFSET|CREATE|ALTER|DROP|TABLE|VIEW|INDEX)($|\b)""", true)),
                fold = FoldRules(brackets = listOf('(' to ')'), lineComments = listOf("--")), lineComments = listOf("--"),
            ),
        )
        register(
            LanguageProfile(
                "shellscript", setOf("sh", "bash", "zsh"),
                rules = listOf(kw("""(^|\b)(if|then|elif|else|fi|for|while|until|case|esac|function|select|in|do|done)\b""")),
                fold = FoldRules(lineComments = listOf("#")), lineComments = listOf("#"),
            ),
        )
        // `name=value` / `name: value` lines (variables as .properties or .env text). `export X=1` is tolerated.
        register(
            LanguageProfile(
                "properties", setOf("dotenv", "env", "ini"),
                rules = listOf(
                    TokenRule(Regex("""^\s*(?:export\s+)?([^\s=:#!][^=:]*?)\s*[=:]"""), TokenRole.Property, group = 1, priority = true),
                    TokenRule(Regex("""^\s*export\b"""), TokenRole.Keyword, group = 0, priority = true),
                ),
                fold = FoldRules.None, lineComments = listOf("#", "!"), stringQuotes = emptySet(), highlightNumbers = false,
            ),
        )
        // HTTP header lines: `Header-Name: value (may contain {{expressions}})`.
        register(
            LanguageProfile(
                "headers", setOf("http-headers", "httpheaders"),
                rules = listOf(TokenRule(Regex("""^\s*([^\s:#][^:]*?)\s*:"""), TokenRole.Property, group = 1, priority = true)),
                fold = FoldRules.None, lineComments = listOf("#"), stringQuotes = emptySet(), highlightNumbers = false,
            ),
        )
        register(
            LanguageProfile(
                "markdown", setOf("md", "mdx"),
                rules = listOf(TokenRule(Regex("""^#{1,6}\s+.+$"""), TokenRole.Keyword, group = 0, priority = true)),
                fold = FoldRules.None, stringQuotes = emptySet(), highlightNumbers = false,
            ),
        )
    }
}
