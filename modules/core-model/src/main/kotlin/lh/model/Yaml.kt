package lh.model

import com.charleskorn.kaml.AmbiguousQuoteStyle
import com.charleskorn.kaml.MultiLineStringStyle
import com.charleskorn.kaml.PolymorphismStyle
import com.charleskorn.kaml.SingleLineStringStyle
import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlConfiguration
import kotlinx.serialization.KSerializer

/**
 * Deterministic YAML codec for all Lighthouse files (FR-WS-02, 03 §5.1).
 *
 * - Key order = declaration order of the Kotlin properties (stable, diff friendly).
 * - Defaults are not written (minimal files), except `format`, which is always the first key of a [Request].
 * - Multi-line strings (scripts, bodies) are written as literal blocks (`|`).
 * - Unknown keys are tolerated on read (forward compatibility); files are re-written by this codec only.
 * - Output always ends with exactly one `\n`.
 */
object LhYaml {
    val yaml: Yaml = Yaml(
        configuration = YamlConfiguration(
            encodeDefaults = false,
            strictMode = false,
            polymorphismStyle = PolymorphismStyle.Property,
            encodingIndentationSize = 2,
            breakScalarsAt = Int.MAX_VALUE,
            singleLineStringStyle = SingleLineStringStyle.PlainExceptAmbiguous,
            multiLineStringStyle = MultiLineStringStyle.Literal,
            ambiguousQuoteStyle = AmbiguousQuoteStyle.DoubleQuoted,
            sequenceBlockIndent = 2,
        ),
    )

    fun <T> encode(serializer: KSerializer<T>, value: T): String {
        val text = yaml.encodeToString(serializer, value).trimEnd('\n', '\r')
        return text + "\n"
    }

    fun <T> decode(serializer: KSerializer<T>, text: String): T = yaml.decodeFromString(serializer, text)

    inline fun <reified T> encode(value: T): String = encode(kotlinx.serialization.serializer<T>(), value)

    inline fun <reified T> decode(text: String): T = decode(kotlinx.serialization.serializer<T>(), text)

    /** A request file always starts with `format: N` so tools can sniff the version without parsing. */
    fun encodeRequest(request: Request): String {
        val body = encode(Request.serializer(), request)
        return if (body.startsWith("format:")) body else "format: ${request.format}\n$body"
    }

    fun decodeRequest(text: String): Request = decode(Request.serializer(), text)

    fun encodeEnvironment(environment: Environment): String = encode(Environment.serializer(), environment)

    fun decodeEnvironment(text: String): Environment = decode(Environment.serializer(), text)
}
