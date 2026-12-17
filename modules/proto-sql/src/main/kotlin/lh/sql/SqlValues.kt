package lh.sql

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Blob
import java.sql.Clob
import java.sql.ResultSet
import java.sql.Types
import java.util.Base64
import java.util.UUID

/** Mapping of JDBC values to the JSON-safe result model (docs/sql.md "Value mapping"). */
object SqlValues {
    const val CELL_CAP = 1 shl 20
    private val json = Json { ignoreUnknownKeys = true }

    fun kindOf(jdbcType: Int, typeName: String): String {
        val tn = typeName.lowercase()
        return when (jdbcType) {
            Types.BIT, Types.BOOLEAN -> "bool"
            Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT, Types.FLOAT, Types.REAL, Types.DOUBLE, Types.NUMERIC, Types.DECIMAL -> "number"
            Types.DATE -> "date"
            Types.TIME, Types.TIME_WITH_TIMEZONE -> "time"
            Types.TIMESTAMP, Types.TIMESTAMP_WITH_TIMEZONE -> "timestamp"
            Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> "binary"
            Types.ARRAY -> "array"
            Types.CHAR, Types.VARCHAR, Types.LONGVARCHAR, Types.NCHAR, Types.NVARCHAR, Types.LONGNVARCHAR, Types.CLOB, Types.NCLOB, Types.SQLXML -> if (tn.contains("json")) "json" else "text"
            else -> when {
                tn.contains("json") -> "json"
                tn == "uuid" || tn == "uniqueidentifier" -> "uuid"
                tn.contains("bool") -> "bool"
                tn.contains("bytea") || tn.contains("blob") || tn.contains("binary") -> "binary"
                tn.contains("timestamp") || tn.contains("datetime") -> "timestamp"
                tn == "date" -> "date"
                tn.startsWith("time") -> "time"
                tn.contains("int") || tn.contains("numeric") || tn.contains("decimal") || tn.contains("float") || tn.contains("double") || tn.contains("money") || tn.contains("serial") -> "number"
                tn.contains("char") || tn.contains("text") || tn.contains("string") -> "text"
                else -> "other"
            }
        }
    }

    /** Reads column [i] (1-based) of the current row. [cut] is incremented when a value was truncated at [CELL_CAP]. */
    fun read(rs: ResultSet, i: Int, col: SqlColumn, jdbcType: Int, cut: IntArray): JsonElement {
        val v: Any? = try {
            if (col.kind == "json") rs.getString(i) else when (jdbcType) {
                Types.BINARY, Types.VARBINARY, Types.LONGVARBINARY, Types.BLOB -> rs.getBytes(i)
                Types.CLOB, Types.NCLOB -> rs.getClob(i)
                Types.DATE -> rs.getDate(i)
                Types.TIME -> rs.getTime(i)
                Types.TIMESTAMP -> rs.getTimestamp(i)
                else -> rs.getObject(i)
            }
        } catch (e: java.sql.SQLException) {
            // Types some drivers cannot materialise as objects (e.g. SQLite DATE text): fall back to the text form.
            rs.getString(i)
        }
        if (rs.wasNull() || v == null) return JsonNull
        return map(v, col, cut)
    }

    fun map(v: Any?, col: SqlColumn?, cut: IntArray): JsonElement = when (v) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(v)
        is Byte, is Short, is Int -> JsonPrimitive((v as Number).toLong())
        is Long -> if (kotlin.math.abs(v) <= MAX_SAFE) JsonPrimitive(v) else JsonPrimitive(v.toString())
        is BigInteger -> if (v.bitLength() <= 53) JsonPrimitive(v.toLong()) else JsonPrimitive(v.toString())
        is BigDecimal -> decimal(v)
        is Float -> if (v.isNaN() || v.isInfinite()) JsonPrimitive(v.toString()) else decimal(BigDecimal(v.toString()))
        is Double -> if (v.isNaN() || v.isInfinite()) JsonPrimitive(v.toString()) else JsonPrimitive(v)
        is String -> text(v, col, cut)
        is Char -> JsonPrimitive(v.toString())
        is java.sql.Timestamp -> JsonPrimitive(v.toLocalDateTime().toString().let { if (it.length == 16) "$it:00" else it })
        is java.sql.Date -> JsonPrimitive(v.toLocalDate().toString())
        is java.sql.Time -> JsonPrimitive(v.toLocalTime().toString().let { if (it.length == 5) "$it:00" else it })
        is java.time.temporal.TemporalAccessor -> JsonPrimitive(v.toString())
        is java.util.Date -> JsonPrimitive(v.toInstant().toString())
        is UUID -> JsonPrimitive(v.toString())
        is ByteArray -> binary(v, cut)
        is Blob -> { val len = v.length(); val n = minOf(len, CELL_CAP.toLong()).toInt(); val b = v.getBytes(1, n); if (len > CELL_CAP) cut[0]++; JsonPrimitive(Base64.getEncoder().encodeToString(b)) }
        is Clob -> { val len = v.length(); val n = minOf(len, CELL_CAP.toLong()).toInt(); if (len > CELL_CAP) cut[0]++; text(v.getSubString(1, n), col, cut, alreadyCut = true) }
        is java.sql.Array -> { val a = v.array; JsonArray(arrayItems(a).map { map(it, null, cut) }) }
        is java.sql.SQLXML -> JsonPrimitive(v.string)
        is Array<*> -> JsonArray(v.map { map(it, null, cut) })
        is Number -> JsonPrimitive(v.toString())
        else -> {
            // Driver-specific objects (PGobject for json/jsonb/interval/..., H2 JSON types): their text form is the value.
            val s = v.toString()
            if (col?.kind == "json" || v.javaClass.simpleName.contains("PGobject") && (col?.type?.contains("json", true) == true)) parseJson(s) else JsonPrimitive(s)
        }
    }

    private const val MAX_SAFE = 9_007_199_254_740_991L

    private fun arrayItems(a: Any?): List<Any?> = when (a) {
        null -> emptyList()
        is Array<*> -> a.toList()
        else -> { val n = java.lang.reflect.Array.getLength(a); (0 until n).map { java.lang.reflect.Array.get(a, it) } }
    }

    /** Integers and decimals that a double (about 15 significant digits) represents exactly become numbers; anything else stays a string. */
    fun decimal(v: BigDecimal): JsonElement {
        val s = v.stripTrailingZeros()
        return if (s.precision() <= 15 && s.scale() <= 15 && kotlin.math.abs(s.exponent()) < 15) {
            if (s.scale() <= 0) JsonPrimitive(s.toBigInteger().toLong()) else JsonPrimitive(s.toDouble())
        } else JsonPrimitive(v.toPlainString())
    }
    private fun BigDecimal.exponent() = precision() - scale() - 1

    private fun text(s: String, col: SqlColumn?, cut: IntArray, alreadyCut: Boolean = false): JsonElement {
        val t = if (s.length > CELL_CAP) { if (!alreadyCut) cut[0]++; s.substring(0, CELL_CAP) } else s
        return if (col?.kind == "json") parseJson(t) else JsonPrimitive(t)
    }

    fun parseJson(s: String): JsonElement = try { json.parseToJsonElement(s) } catch (e: Exception) { JsonPrimitive(s) }

    private fun binary(b: ByteArray, cut: IntArray): JsonElement {
        if (b.size > CELL_CAP) { cut[0]++; return JsonPrimitive(Base64.getEncoder().encodeToString(b.copyOf(CELL_CAP))) }
        return JsonPrimitive(Base64.getEncoder().encodeToString(b))
    }
}
