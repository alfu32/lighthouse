package lh.editor

enum class TokenRole { Keyword, Property, Tag, Attribute, Type, Function, Value, String, Number, Comment, Variable, Inserted, Deleted }

/**
 * A highlighting rule. [group]: 0 = whole match, n = capture group n, -1 = longest non-empty group
 * (falls back to the whole match). [priority] rules are applied before comment/string scanning.
 */
data class TokenRule(val regex: Regex, val role: TokenRole, val group: Int = -1, val priority: Boolean = false)

/** A string that can span lines (triple quotes, template literals, CDATA, here-strings). [raw]: no backslash escapes. */
data class Delimited(val open: String, val close: String, val raw: Boolean = false)

data class LanguageProfile(
    val id: String,
    val aliases: Set<String> = emptySet(),
    val rules: List<TokenRule> = emptyList(),
    val fold: FoldRules = FoldRules(),
    val lineComments: List<String> = emptyList(),
    val blockComment: Pair<String, String>? = null,
    val stringQuotes: Set<Char> = setOf('"', '\''),
    /** Strings that continue over line ends; checked before [stringQuotes]. */
    val multilineStrings: List<Delimited> = emptyList(),
    val highlightNumbers: Boolean = true,
    /** `#` comments in YAML only start after whitespace. */
    val commentNeedsLeadingSpace: Boolean = false,
    /** A quote only opens a string at the start of a token (YAML: `it's` is not a string). */
    val quotesNeedBoundary: Boolean = false,
    /** YAML `|` / `>` block scalars: following more-indented lines are one string. */
    val yamlBlockScalars: Boolean = false,
    /** Markdown fenced code blocks. */
    val fences: Boolean = false,
    /** HTTP message text: start line, headers, then a body highlighted by its Content-Type. */
    val http: Boolean = false,
) {
    val priorityRules: List<TokenRule> = rules.filter { it.priority }
    val plainRules: List<TokenRule> = rules.filterNot { it.priority }

    /** Lines of this language can start inside a construct opened on an earlier line. */
    val stateful: Boolean = blockComment != null || multilineStrings.isNotEmpty() || yamlBlockScalars || fences || http
}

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

    fun isKnown(languageId: String): Boolean = aliasIndex.containsKey(normalizeKey(languageId))

    private fun normalizeKey(s: String) = s.trim().lowercase().removePrefix("language:").removePrefix("lang:")

    // ---- building blocks -----------------------------------------------------------------------------

    private fun words(list: String, role: TokenRole = TokenRole.Keyword, ignoreCase: Boolean = false): TokenRule {
        val alts = list.trim().split(Regex("\\s+")).sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
        return TokenRule(Regex("(?<![\\w$])(?:$alts)(?![\\w$])", if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()), role, 0)
    }

    private fun kw(pattern: String, ignoreCase: Boolean = false) =
        TokenRule(Regex(pattern, if (ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()), TokenRole.Keyword)

    private fun rule(pattern: String, role: TokenRole, group: Int = 0, priority: Boolean = false, vararg opts: RegexOption) =
        TokenRule(Regex(pattern, opts.toSet()), role, group, priority)

    private val capTypes = rule("""(?<![\w$])[A-Z][A-Za-z0-9_]*(?![\w$])""", TokenRole.Type)
    private val calls = rule("""(?<![\w$.])([A-Za-z_]\w*)(?=\s*\()""", TokenRole.Function, group = 1)
    private val methodCalls = rule("""(?<=\.)([A-Za-z_]\w*)(?=\s*\()""", TokenRole.Function, group = 1)
    private val annotation = rule("""@[A-Za-z_][\w.]*""", TokenRole.Function)
    private val doubleQuoted = setOf('"')

    private fun delims(vararg d: Delimited) = d.toList()
    private val tripleDouble = Delimited("\"\"\"", "\"\"\"")
    private val tripleSingle = Delimited("'''", "'''")

    private val allBrackets = listOf('{' to '}', '[' to ']', '(' to ')')

    /** A programming language with the usual tokens; every C-family profile is built through this. */
    private fun code(
        id: String,
        aliases: Set<String> = emptySet(),
        keywords: String,
        constants: String = "",
        types: String = "",
        lineComments: List<String> = listOf("//"),
        block: Pair<String, String>? = "/*" to "*/",
        quotes: Set<Char> = setOf('"', '\''),
        multi: List<Delimited> = emptyList(),
        cap: Boolean = true,
        annotations: Boolean = true,
        extra: List<TokenRule> = emptyList(),
        indent: IndentFold? = null,
        ignoreCase: Boolean = false,
        brackets: List<Pair<Char, Char>> = allBrackets,
    ): LanguageProfile {
        val rules = ArrayList<TokenRule>(extra)
        rules += words(keywords, TokenRole.Keyword, ignoreCase)
        if (constants.isNotBlank()) rules += words(constants, TokenRole.Keyword, ignoreCase)
        if (types.isNotBlank()) rules += words(types, TokenRole.Type, ignoreCase)
        if (annotations) rules += annotation
        if (cap) rules += capTypes
        rules += calls
        rules += methodCalls
        return LanguageProfile(
            id, aliases, rules,
            fold = FoldRules(
                brackets = brackets, lineComments = lineComments, blockComment = block, quotes = quotes,
                multilines = multi.map { it.open to it.close }, indent = indent, regions = true,
            ),
            lineComments = lineComments, blockComment = block, stringQuotes = quotes, multilineStrings = multi,
        )
    }

    init {
        register(LanguageProfile(PLAIN, setOf("text", "txt", "", "log", "text/plain"), fold = FoldRules.None, stringQuotes = emptySet(), highlightNumbers = false))

        // ---- data formats ------------------------------------------------------------------------------
        val jsonRules = listOf(
            TokenRule(Regex(""""(?:[^"\\]|\\.)*"(?=\s*:)"""), TokenRole.Property, group = 0, priority = true),
            TokenRule(Regex("""\b(true|false|null)\b"""), TokenRole.Keyword, group = 1),
        )
        register(
            LanguageProfile(
                "json", setOf("jsonl", "ndjson", "application/json"),
                rules = jsonRules, fold = FoldRules(quotes = setOf('"')), stringQuotes = doubleQuoted,
            ),
        )
        register(
            LanguageProfile(
                "jsonc", setOf("json5", "jsonwithcomments"),
                rules = listOf(
                    TokenRule(Regex(""""(?:[^"\\]|\\.)*"(?=\s*:)|'(?:[^'\\]|\\.)*'(?=\s*:)|(?<![\w$"'])[A-Za-z_$][\w$]*(?=\s*:)"""), TokenRole.Property, group = 0, priority = true),
                    TokenRule(Regex("""\b(true|false|null)\b"""), TokenRole.Keyword, group = 1),
                ),
                fold = FoldRules(lineComments = listOf("//"), blockComment = "/*" to "*/", quotes = setOf('"', '\''), regions = true),
                lineComments = listOf("//"), blockComment = "/*" to "*/",
            ),
        )

        val htmlVoid = setOf("area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "param", "source", "track", "wbr")
        val markupRules = listOf(
            TokenRule(Regex("""</?([A-Za-z_][\w:.-]*)"""), TokenRole.Tag, group = 1),
            TokenRule(Regex("""\s([A-Za-z_:][\w:.-]*)(?==)"""), TokenRole.Attribute, group = 1),
            TokenRule(Regex("""=\s*("[^"]*"|'[^']*')"""), TokenRole.String, group = 1),
            TokenRule(Regex("""<\?[\w:-]*|\?>|<!(?!--)[A-Za-z]*"""), TokenRole.Keyword, group = 0),
            TokenRule(Regex("""&[A-Za-z#0-9]+;"""), TokenRole.Value, group = 0),
        )
        val markupBase = LanguageProfile(
            "xml", setOf("wsdl", "xsd", "svg", "soap", "xsl", "xslt", "rss", "atom", "plist", "application/xml", "text/xml"),
            rules = markupRules, fold = FoldRules(brackets = emptyList(), quotes = emptySet(), xml = XmlFold()),
            blockComment = "<!--" to "-->", multilineStrings = listOf(Delimited("<![CDATA[", "]]>", raw = true)),
            stringQuotes = emptySet(), highlightNumbers = false,
        )
        register(markupBase)
        register(markupBase.copy(
            id = "html", aliases = setOf("htm", "xhtml", "vue", "text/html"),
            fold = markupBase.fold.copy(xml = XmlFold(htmlVoid, rawText = setOf("script", "style"))),
        ))

        register(
            LanguageProfile(
                "yaml", setOf("yml", "application/yaml"),
                rules = listOf(
                    TokenRule(Regex("""^\s*(?:-\s+)*((?:"[^"]*"|'[^']*'|[^\s:#'"{}\[\],&*!|>%@`-][^:#]*?|-[^\s:#][^:#]*?))\s*:(?=\s|$)"""), TokenRole.Property, group = 1, priority = true),
                    TokenRule(Regex("""^---|^\.\.\.\s*$"""), TokenRole.Keyword, group = 0),
                    TokenRule(Regex("""(?<![\w.-])(true|false|null|yes|no|on|off|~)(?![\w.-])""", RegexOption.IGNORE_CASE), TokenRole.Keyword, group = 1),
                    TokenRule(Regex("""[&*][\w-]+"""), TokenRole.Type, group = 0),
                    TokenRule(Regex("""(?<![\w])!{1,2}[\w./-]*"""), TokenRole.Function, group = 0),
                ),
                fold = FoldRules(brackets = listOf('{' to '}', '[' to ']'), lineComments = listOf("#"), yaml = true, regions = true),
                lineComments = listOf("#"), commentNeedsLeadingSpace = true, quotesNeedBoundary = true, yamlBlockScalars = true,
            ),
        )

        register(
            LanguageProfile(
                "toml", setOf("tml", "cargo", "pyproject", "application/toml"),
                rules = listOf(
                    TokenRule(Regex("""^\s*(\[\[?[^\]]*\]\]?)"""), TokenRole.Tag, group = 1, priority = true),
                    TokenRule(Regex("""^\s*((?:[A-Za-z0-9_-]+|"[^"]*"|'[^']*')(?:\s*\.\s*(?:[A-Za-z0-9_-]+|"[^"]*"|'[^']*'))*)\s*="""), TokenRole.Property, group = 1, priority = true),
                    TokenRule(Regex("""\b\d{4}-\d\d-\d\d(?:[Tt ]\d\d:\d\d(?::\d\d(?:\.\d+)?)?(?:[Zz]|[+-]\d\d:\d\d)?)?\b"""), TokenRole.Number, group = 0, priority = true),
                    TokenRule(Regex("""\b(true|false|inf|nan)\b"""), TokenRole.Keyword, group = 1),
                ),
                fold = FoldRules(brackets = listOf('{' to '}', '[' to ']'), lineComments = listOf("#"), multilines = listOf("\"\"\"" to "\"\"\"", "'''" to "'''"), sections = true, regions = true),
                lineComments = listOf("#"), multilineStrings = delims(tripleDouble, Delimited("'''", "'''", raw = true)),
            ),
        )
        register(
            LanguageProfile(
                "ini", setOf("cfg", "conf.ini", "desktop", "editorconfig", "gitconfig"),
                rules = listOf(
                    TokenRule(Regex("""^\s*(\[[^\]]*\])"""), TokenRole.Tag, group = 1, priority = true),
                    TokenRule(Regex("""^\s*([^=:;#\[\s][^=:]*?)\s*[=:]"""), TokenRole.Property, group = 1, priority = true),
                    TokenRule(Regex("""\b(true|false|yes|no|on|off)\b""", RegexOption.IGNORE_CASE), TokenRole.Keyword, group = 1),
                ),
                fold = FoldRules(brackets = emptyList(), quotes = emptySet(), lineComments = listOf(";", "#"), sections = true),
                lineComments = listOf(";", "#"), stringQuotes = doubleQuoted,
            ),
        )
        // `name=value` / `name: value` lines (variables as .properties or .env text). `export X=1` is tolerated.
        register(
            LanguageProfile(
                "properties", setOf("dotenv", "env", "text/x-properties"),
                rules = listOf(
                    TokenRule(Regex("""^\s*(?:export\s+)?([^\s=:#!][^=:]*?)\s*[=:]"""), TokenRole.Property, group = 1, priority = true),
                    TokenRule(Regex("""^\s*export\b"""), TokenRole.Keyword, group = 0, priority = true),
                    TokenRule(Regex("""(?<=[=:]\s?)(true|false)\s*$""", RegexOption.IGNORE_CASE), TokenRole.Keyword, group = 1),
                ),
                fold = FoldRules.None.copy(sections = true), lineComments = listOf("#", "!"), stringQuotes = emptySet(), highlightNumbers = false,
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
                "csv", setOf("tsv", "psv", "text/csv"),
                rules = listOf(TokenRule(Regex("""[,\t;|]"""), TokenRole.Keyword, group = 0)),
                fold = FoldRules.None, stringQuotes = doubleQuoted,
            ),
        )
        register(
            LanguageProfile(
                "http", setOf("rest", "http-message", "message/http", "httpmessage"),
                fold = FoldRules.None.copy(http = true), stringQuotes = emptySet(), highlightNumbers = false, http = true,
            ),
        )
        register(
            LanguageProfile(
                "diff", setOf("patch", "udiff", "text/x-diff"),
                rules = listOf(
                    TokenRule(Regex("""^(?:\+\+\+|---)\s.*|^(?:diff|index|new file|deleted file|similarity|rename|old mode|new mode|Binary files)\b.*"""), TokenRole.Keyword, group = 0, priority = true),
                    TokenRule(Regex("""^@@[^@]*@@"""), TokenRole.Function, group = 0, priority = true),
                    TokenRule(Regex("""^\+.*"""), TokenRole.Inserted, group = 0, priority = true),
                    TokenRule(Regex("""^-.*"""), TokenRole.Deleted, group = 0, priority = true),
                ),
                fold = FoldRules.None.copy(diff = true), stringQuotes = emptySet(), highlightNumbers = false,
            ),
        )
        register(
            LanguageProfile(
                "pem", setOf("crt", "cer", "key", "csr", "certificate"),
                rules = listOf(
                    TokenRule(Regex("""^-{5}(?:BEGIN|END) [^-]+-{5}"""), TokenRole.Keyword, group = 0, priority = true),
                    TokenRule(Regex("""^([A-Za-z][A-Za-z0-9-]*):"""), TokenRole.Property, group = 1, priority = true),
                    TokenRule(Regex("""^[A-Za-z0-9+/=]+$"""), TokenRole.String, group = 0, priority = true),
                ),
                fold = FoldRules.None.copy(linePairs = listOf(Regex("""^-{5}BEGIN """) to Regex("""^-{5}END """))), stringQuotes = emptySet(), highlightNumbers = false,
            ),
        )
        register(
            LanguageProfile(
                "markdown", setOf("md", "mdx", "text/markdown"),
                rules = listOf(
                    TokenRule(Regex("""^\s{0,3}#{1,6}(?:\s.*)?$"""), TokenRole.Keyword, group = 0, priority = true),
                    TokenRule(Regex("""`[^`\n]{1,300}`"""), TokenRole.String, group = 0, priority = true),
                    TokenRule(Regex("""\*\*[^*\n]{1,300}\*\*|__[^_\n]{1,300}__"""), TokenRole.Type, group = 0),
                    TokenRule(Regex("""\[[^\]\n]{0,300}\]\([^)\n]{0,500}\)"""), TokenRole.Function, group = 0),
                    TokenRule(Regex("""^\s*(?:[-*+]|\d+[.)])\s"""), TokenRole.Keyword, group = 0),
                    TokenRule(Regex("""^\s*>+"""), TokenRole.Comment, group = 0),
                ),
                fold = FoldRules.None.copy(markdown = true), blockComment = "<!--" to "-->", stringQuotes = emptySet(), highlightNumbers = false, fences = true,
            ),
        )

        // ---- programming languages ----------------------------------------------------------------------
        val jsKeywords = "function class extends import from export default var let const if else for while do switch case break continue return try catch finally throw new this super async await yield typeof instanceof of in delete void with static get set debugger"
        val jsConst = "true false null undefined NaN Infinity"
        register(
            code("javascript", setOf("js", "node", "nodejs", "mjs", "cjs", "jsx", "01-javascript", "text/javascript"), jsKeywords, jsConst,
                multi = delims(Delimited("`", "`")), quotes = setOf('"', '\''),
                extra = listOf(rule("""\$\{[^}]*\}""", TokenRole.Variable, 0, priority = false))),
        )
        register(
            code("typescript", setOf("ts", "tsx"), "$jsKeywords interface type enum namespace module public private protected readonly abstract declare as is keyof implements infer satisfies override",
                jsConst, "string number boolean any unknown never object symbol bigint", multi = delims(Delimited("`", "`")), quotes = setOf('"', '\'')),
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
                    TokenRule(Regex("""(?<![\w$@])([A-Za-z_]\w*)(?=\s*(?:\([^)]*\))?\s*:)"""), TokenRole.Property, group = 1),
                ),
                fold = FoldRules(brackets = allBrackets, lineComments = listOf("#"), quotes = setOf('"'), multilines = listOf("\"\"\"" to "\"\"\"")),
                lineComments = listOf("#"), stringQuotes = doubleQuoted, multilineStrings = delims(tripleDouble),
            ),
        )

        register(
            code("protobuf", setOf("proto", "proto3"), "syntax package import public weak option message enum service rpc returns stream repeated optional required oneof map reserved extend extensions to max",
                "true false", "double float int32 int64 uint32 uint64 sint32 sint64 fixed32 fixed64 sfixed32 sfixed64 bool string bytes", annotations = false),
        )

        register(
            code("python", setOf("py", "python3", "pyi", "text/x-python"),
                "import from as class def async await if elif else for while try except finally with return yield lambda nonlocal global pass break continue raise del assert in is not and or match case",
                "None True False self cls", "int str float bool list dict set tuple bytes object type", lineComments = listOf("#"), block = null,
                multi = delims(tripleDouble, tripleSingle), annotations = true,
                extra = listOf(rule("""^\s*@[\w.]+""", TokenRole.Function, 0, priority = true)),
                indent = IndentFold(true, "#")),
        )

        register(code("c", setOf("h"), "auto break case const continue default do else enum extern for goto if inline register restrict return sizeof static struct switch typedef union volatile while",
            "NULL true false", "void char short int long float double signed unsigned size_t bool _Bool uint8_t uint16_t uint32_t uint64_t int8_t int16_t int32_t int64_t FILE",
            cap = false, annotations = false,
            extra = listOf(rule("""^\s*#\s*\w+""", TokenRole.Keyword, 0, priority = true), rule("""(?<=#include\s)<[^>\n]+>""", TokenRole.String, 0, priority = true))))
        register(code("cpp", setOf("c++", "cc", "cxx", "hpp", "hxx", "cplusplus"),
            "auto break case catch class const constexpr continue default delete do else enum explicit extern final for friend goto if inline namespace new noexcept operator override private protected public register return sizeof static struct switch template this throw try typedef typename union using virtual volatile while",
            "nullptr NULL true false", "void char short int long float double signed unsigned bool size_t string vector map set unique_ptr shared_ptr",
            annotations = false,
            extra = listOf(rule("""^\s*#\s*\w+""", TokenRole.Keyword, 0, priority = true), rule("""(?<=#include\s)<[^>\n]+>""", TokenRole.String, 0, priority = true))))
        register(code("objective-c", setOf("objc", "objectivec", "m", "mm", "obj-c"),
            "auto break case const continue default do else enum extern for goto if inline return sizeof static struct switch typedef union volatile while self super @interface @implementation @end @property @protocol @selector @synthesize @class @import @autoreleasepool @try @catch @finally @throw @synthesize @dynamic @optional @required nonatomic strong weak copy readonly readwrite atomic assign",
            "nil NULL YES NO true false Nil", "void char short int long float double signed unsigned BOOL id NSInteger NSUInteger CGFloat instancetype SEL Class",
            annotations = false,
            extra = listOf(rule("""^\s*#\s*\w+""", TokenRole.Keyword, 0, priority = true), rule("""(?<=#import\s)<[^>\n]+>""", TokenRole.String, 0, priority = true), rule("""@"(?:[^"\\]|\\.)*"""", TokenRole.String, 0, priority = true))))
        register(code("csharp", setOf("cs", "c#", "dotnet"),
            "using namespace class struct interface enum record public private protected internal static readonly const abstract virtual override sealed partial async await var new this base if else for foreach while do switch case default break continue return try catch finally throw in out ref params is as typeof sizeof lock get set init yield delegate event where select from unsafe checked implicit explicit operator volatile extern",
            "true false null", "int long short byte sbyte uint ulong ushort char float double decimal bool string object void dynamic", multi = delims(tripleDouble), annotations = false,
            extra = listOf(rule("""^\s*#\s*\w+""", TokenRole.Keyword, 0, priority = true))))
        register(code("go", setOf("golang"),
            "package import func type struct interface map chan const var if else for range switch case default select go defer return break continue fallthrough goto",
            "true false nil iota", "int int8 int16 int32 int64 uint uint8 uint16 uint32 uint64 uintptr float32 float64 complex64 complex128 string bool byte rune error any",
            multi = delims(Delimited("`", "`", raw = true)), cap = false, annotations = false))
        register(code("java", setOf("jsp"),
            "package import class interface enum extends implements public private protected static final abstract synchronized volatile transient native strictfp void if else for while do switch case default break continue return try catch finally throw throws new this super instanceof assert var record sealed permits yield module requires exports",
            "true false null", "int long short byte char float double boolean", multi = delims(tripleDouble)))
        register(code("kotlin", setOf("kt", "kts"),
            "package import class interface object data sealed enum annotation fun val var if else for while do when return break continue try catch finally throw this super is in as by override operator open abstract final private protected public internal companion init constructor lateinit suspend inline reified typealias where out vararg get set infix tailrec crossinline noinline const",
            "true false null", "Int Long Short Byte Char Float Double Boolean String Unit Any Nothing", multi = delims(tripleDouble)))
        register(code("rust", setOf("rs"),
            "as async await break const continue crate dyn else enum extern fn for if impl in let loop match mod move mut pub ref return self Self static struct super trait type unsafe use where while macro_rules",
            "true false", "i8 i16 i32 i64 i128 isize u8 u16 u32 u64 u128 usize f32 f64 bool char str String Vec Option Result Box", quotes = doubleQuoted, annotations = false,
            extra = listOf(
                rule("""#!?\[[^\]]*\]""", TokenRole.Function, 0, priority = true),
                rule("""'(?:\\.|[^'\\])'""", TokenRole.String, 0, priority = true),
                rule("""'[a-z_]+\b(?!')""", TokenRole.Type, 0),
                rule("""(?<![\w])([A-Za-z_]\w*)!(?=\s*[(\[{])""", TokenRole.Function, 1),
            )))
        register(code("swift", setOf(),
            "import class struct enum protocol extension func var let if else guard switch case default for while repeat in return break continue throw throws rethrows try catch defer do init deinit subscript typealias associatedtype where as is self Self super public private fileprivate internal open static final override lazy mutating nonmutating weak unowned async await actor some any inout convenience required",
            "true false nil", "Int Int8 Int16 Int32 Int64 UInt Float Double Bool String Character Void Any AnyObject Array Dictionary Set Optional", multi = delims(tripleDouble)))
        register(code("dart", setOf("flutter"),
            "abstract as assert async await break case catch class const continue covariant default deferred do dynamic else enum export extends extension external factory final finally for Function get hide if implements import in interface is late library mixin new on operator part required rethrow return set show static super switch sync this throw try typedef var void while with yield",
            "true false null", "int double num String bool List Map Set Future Stream Object", multi = delims(tripleDouble, tripleSingle)))
        register(code("scala", setOf("sbt", "sc"),
            "abstract case catch class def do else extends final finally for forSome if implicit import lazy match new object override package private protected return sealed super this throw trait try type val var while with yield given using enum export then opaque inline",
            "true false null", "Int Long Short Byte Char Float Double Boolean String Unit Any AnyRef Nothing Option List Map Seq Set", multi = delims(tripleDouble)))
        register(code("groovy", setOf("gradle", "gvy"),
            "package import class interface enum extends implements public private protected static final abstract synchronized void if else for while do switch case default break continue return try catch finally throw throws new this super instanceof assert def var in as trait",
            "true false null", "int long short byte char float double boolean String Object", multi = delims(tripleDouble, tripleSingle)))
        register(code("php", setOf("php3", "php4", "php5", "phtml"),
            "abstract and array as break callable case catch class clone const continue declare default do echo else elseif empty enddeclare endfor endforeach endif endswitch endwhile extends final finally fn for foreach function global goto if implements include include_once instanceof insteadof interface isset list match namespace new or print private protected public readonly require require_once return static switch throw trait try unset use var while xor yield",
            "true false null", "int float string bool array object iterable mixed void never self parent", lineComments = listOf("//", "#"), annotations = false, ignoreCase = true,
            extra = listOf(rule("""<\?php|<\?=|\?>""", TokenRole.Keyword, 0, priority = true), rule("""\$[A-Za-z_]\w*""", TokenRole.Variable, 0))))
        register(code("ruby", setOf("rb", "rake", "gemspec"),
            "alias and begin BEGIN break case class def defined? do else elsif end END ensure for if in module next not or redo rescue retry return self super then undef unless until when while yield require require_relative include extend attr_reader attr_writer attr_accessor puts raise lambda proc private protected public",
            "true false nil", "", lineComments = listOf("#"), block = "=begin" to "=end", annotations = false, indent = IndentFold(false, "#"),
            extra = listOf(rule("""(?<![:\w]):[A-Za-z_]\w*[?!]?""", TokenRole.Value, 0), rule("""@@?\w+""", TokenRole.Variable, 0), rule("""\$\w+""", TokenRole.Variable, 0))))
        register(code("lua", setOf(),
            "and break do else elseif end for function goto if in local not or repeat return then until while",
            "true false nil", "self", lineComments = listOf("--"), block = "--[[" to "]]", multi = delims(Delimited("[[", "]]", raw = true)), annotations = false, cap = false, indent = IndentFold(false, "--")))
        register(code("perl", setOf("pl", "pm"),
            "my our local use no package sub if elsif else unless while until for foreach do last next redo return require BEGIN END print say die eval qw qq q ne eq lt gt le ge and or not defined ref bless",
            "", "", lineComments = listOf("#"), block = null, annotations = false, cap = false,
            extra = listOf(rule("""[\$@%][A-Za-z_]\w*""", TokenRole.Variable, 0))))
        register(code("powershell", setOf("ps1", "psm1", "pwsh", "ps"),
            "begin break catch class continue data do dynamicparam else elseif end enum exit filter finally for foreach from function hidden if in param process return static switch throw trap try until using while workflow",
            "", "", lineComments = listOf("#"), block = "<#" to "#>", multi = delims(Delimited("@\"", "\"@", raw = true), Delimited("@'", "'@", raw = true)), annotations = false, cap = false, ignoreCase = true,
            extra = listOf(
                rule("""\$(?:\{[^}]*\}|[A-Za-z_][\w:]*)""", TokenRole.Variable, 0),
                rule("""\b[A-Z][a-z]+-[A-Z][A-Za-z]+\b""", TokenRole.Function, 0),
                rule("""(?<=\s)-[A-Za-z]\w*""", TokenRole.Attribute, 0),
            )))
        register(code("r", setOf("rscript"),
            "if else repeat while function for in next break return library require switch",
            "TRUE FALSE NULL NA NA_integer_ NA_real_ NA_character_ Inf NaN", "", lineComments = listOf("#"), block = null, annotations = false, cap = false,
            extra = listOf(rule("""<<?-|->>?|%[^%\s]*%|\|>""", TokenRole.Keyword, 0))))
        register(code("elixir", setOf("ex", "exs"),
            "def defp defmodule defmacro defmacrop defstruct defprotocol defimpl defdelegate defexception do end fn if else unless case cond when with for in and or not import require alias use quote unquote raise try rescue catch after receive send spawn",
            "true false nil", "", lineComments = listOf("#"), block = null, multi = delims(tripleDouble, tripleSingle), annotations = false, indent = IndentFold(false, "#"),
            extra = listOf(rule("""(?<![:\w]):[A-Za-z_]\w*[?!]?""", TokenRole.Value, 0), rule("""@[a-z_]\w*""", TokenRole.Function, 0), rule("""~[a-zA-Z]""", TokenRole.Keyword, 0))))
        register(
            LanguageProfile(
                "css", setOf("scss", "less", "text/css"),
                rules = listOf(
                    TokenRule(Regex("""#[0-9a-fA-F]{3,8}\b"""), TokenRole.Number, group = 0, priority = true),
                    TokenRule(Regex("""@[a-zA-Z-]+"""), TokenRole.Keyword, group = 0),
                    TokenRule(Regex("""!important\b"""), TokenRole.Keyword, group = 0),
                    TokenRule(Regex("""(?<![\w-])(--?[a-zA-Z][\w-]*)(?=\s*:\s*[^;{}]*(?:;|\}|$))"""), TokenRole.Property, group = 1),
                    TokenRule(Regex("""(?<![\w-])([a-zA-Z-]+)(?=\s*:\s*[^;{}]*(?:;|\}|$))"""), TokenRole.Property, group = 1),
                    TokenRule(Regex("""(?<![\w.#-])\d+(?:\.\d+)?(?:(?:px|em|rem|vh|vw|vmin|vmax|ch|pt|cm|mm|ms|s|deg|fr)\b|%)"""), TokenRole.Number, group = 0),
                    TokenRule(Regex("""[.#][A-Za-z_][\w-]*"""), TokenRole.Tag, group = 0),
                    TokenRule(Regex("""(?<![\w-])([A-Za-z][\w-]*)(?=\s*\()"""), TokenRole.Function, group = 1),
                ),
                fold = FoldRules(brackets = listOf('{' to '}', '(' to ')'), blockComment = "/*" to "*/", regions = true),
                blockComment = "/*" to "*/",
            ),
        )
        register(
            LanguageProfile(
                "sql", setOf("mysql", "postgres", "postgresql", "sqlite", "ddl", "text/x-sql"),
                rules = listOf(
                    words("SELECT INSERT INTO UPDATE DELETE FROM WHERE JOIN INNER LEFT RIGHT FULL OUTER CROSS ON GROUP BY ORDER HAVING LIMIT OFFSET CREATE ALTER DROP TABLE VIEW INDEX DATABASE SCHEMA VALUES SET AS AND OR NOT NULL IS IN LIKE ILIKE BETWEEN EXISTS DISTINCT UNION ALL CASE WHEN THEN ELSE END ASC DESC PRIMARY KEY FOREIGN REFERENCES DEFAULT CONSTRAINT UNIQUE CHECK BEGIN COMMIT ROLLBACK TRANSACTION WITH RETURNING TRUNCATE GRANT REVOKE EXPLAIN USING", TokenRole.Keyword, true),
                    words("INT INTEGER BIGINT SMALLINT TINYINT SERIAL DECIMAL NUMERIC FLOAT DOUBLE REAL BOOLEAN BOOL CHAR VARCHAR TEXT DATE TIME TIMESTAMP TIMESTAMPTZ UUID JSON JSONB BLOB BYTEA", TokenRole.Type, true),
                    words("TRUE FALSE", TokenRole.Keyword, true),
                    TokenRule(Regex("""(?<![\w$.])([A-Za-z_]\w*)(?=\s*\()"""), TokenRole.Function, group = 1),
                ),
                fold = FoldRules(brackets = listOf('(' to ')'), lineComments = listOf("--"), blockComment = "/*" to "*/", quotes = setOf('\'', '"', '`'), regions = true),
                lineComments = listOf("--"), blockComment = "/*" to "*/", stringQuotes = setOf('\'', '"', '`'),
            ),
        )
        register(
            LanguageProfile(
                "shellscript", setOf("sh", "bash", "zsh", "shell", "ksh", "curl", "console"),
                rules = listOf(
                    words("if then elif else fi for while until do done case esac in function select time return exit break continue export local readonly declare unset set source alias eval exec trap shift"),
                    rule("""^\s*(?:\$\s+)?([A-Za-z_./][\w./-]*)""", TokenRole.Function, 1),
                    rule("""(?<=\s)--?[A-Za-z][\w-]*""", TokenRole.Attribute, 0),
                    rule("""\$(?:\{[^}]*\}|\([^)]*\)|[A-Za-z_@#?*!$0-9][\w]*)""", TokenRole.Variable, 0),
                    rule("""(?<=[\s;|&(])(?:\|\||&&|;;|[|&;])""", TokenRole.Keyword, 0),
                ),
                fold = FoldRules(brackets = listOf('{' to '}', '(' to ')'), lineComments = listOf("#"), quotes = emptySet(),
                    multilines = listOf("'" to "'", "\"" to "\""), regions = true),
                lineComments = listOf("#"), stringQuotes = emptySet(),
                multilineStrings = delims(Delimited("'", "'", raw = true), Delimited("\"", "\"")),
            ),
        )
        register(
            LanguageProfile(
                "dockerfile", setOf("docker", "containerfile"),
                rules = listOf(
                    TokenRule(Regex("""^\s*(FROM|RUN|CMD|LABEL|MAINTAINER|EXPOSE|ENV|ADD|COPY|ENTRYPOINT|VOLUME|USER|WORKDIR|ARG|ONBUILD|STOPSIGNAL|HEALTHCHECK|SHELL)\b""", RegexOption.IGNORE_CASE), TokenRole.Keyword, group = 1, priority = true),
                    TokenRule(Regex("""\bAS\b"""), TokenRole.Keyword, group = 0),
                    TokenRule(Regex("""\$(?:\{[^}]*\}|[A-Za-z_]\w*)"""), TokenRole.Variable, group = 0),
                    TokenRule(Regex("""(?<=\s)--[a-z-]+"""), TokenRole.Attribute, group = 0),
                ),
                fold = FoldRules.None.copy(lineComments = listOf("#")), lineComments = listOf("#"),
            ),
        )
        register(
            LanguageProfile(
                "hcl", setOf("terraform", "tf", "tfvars", "nomad"),
                rules = listOf(
                    TokenRule(Regex("""\$\{[^}]*\}"""), TokenRole.Variable, group = 0, priority = true),
                    TokenRule(Regex("""^\s*([A-Za-z_][\w-]*)\s*(?==[^=])"""), TokenRole.Property, group = 1, priority = true),
                    words("resource data variable output locals module provider terraform for_each count dynamic lifecycle provisioner connection backend required_providers moved import check for in if else"),
                    words("true false null", TokenRole.Keyword),
                    TokenRule(Regex("""(?<![\w.])(?:var|local|module|data|each|count|path|self)\.[\w.\[\]*-]+"""), TokenRole.Value, group = 0),
                    TokenRule(Regex("""(?<![\w.])([A-Za-z_][\w-]*)(?=\s*\()"""), TokenRole.Function, group = 1),
                ),
                fold = FoldRules(brackets = allBrackets, lineComments = listOf("#", "//"), blockComment = "/*" to "*/", quotes = setOf('"'), regions = true),
                lineComments = listOf("#", "//"), blockComment = "/*" to "*/", stringQuotes = doubleQuoted,
            ),
        )
        register(
            LanguageProfile(
                "nginx", setOf("conf", "nginxconf"),
                rules = listOf(
                    TokenRule(Regex("""(?:^|[;{}])\s*([a-z_][a-z0-9_]*)(?=[\s;{])"""), TokenRole.Keyword, group = 1, priority = true),
                    TokenRule(Regex("""\$[A-Za-z_]\w*|\$\{[^}]*\}"""), TokenRole.Variable, group = 0),
                    TokenRule(Regex("""(?<![\w.:/-])\d+[kKmMgGsh]?(?![\w.:/])"""), TokenRole.Number, group = 0),
                ),
                fold = FoldRules(brackets = listOf('{' to '}'), lineComments = listOf("#"), regions = true),
                lineComments = listOf("#"), highlightNumbers = false,
            ),
        )
    }
}
