package lh.graphql

internal enum class TokType { NAME, PUNCT, STRING, NUMBER }

internal data class Tok(val type: TokType, val text: String, val start: Int, val end: Int)

internal class Lexed(val tokens: List<Tok>, val comments: List<IntRange>)

/** Tolerant GraphQL lexer: never throws, keeps going on malformed input (it runs on half-typed queries). Commas are insignificant. */
internal object Lexer {
    fun lex(src: String): Lexed {
        val out = ArrayList<Tok>()
        val comments = ArrayList<IntRange>()
        var i = 0
        val n = src.length
        while (i < n) {
            val c = src[i]
            when {
                c.isWhitespace() || c == ',' || c == '﻿' -> i++
                c == '#' -> {
                    val st = i
                    while (i < n && src[i] != '\n' && src[i] != '\r') i++
                    comments += st until i
                }
                c == '"' -> {
                    val st = i
                    if (src.startsWith("\"\"\"", i)) {
                        i += 3
                        while (i < n && !src.startsWith("\"\"\"", i)) i += if (src.startsWith("\\\"\"\"", i)) 4 else 1
                        i = minOf(n, i + 3)
                    } else {
                        i++
                        while (i < n && src[i] != '"' && src[i] != '\n' && src[i] != '\r') { if (src[i] == '\\') i++; i++ }
                        if (i < n && src[i] == '"') i++
                    }
                    i = minOf(i, n)
                    out += Tok(TokType.STRING, src.substring(st, i), st, i)
                }
                c == '.' && src.startsWith("...", i) -> { out += Tok(TokType.PUNCT, "...", i, i + 3); i += 3 }
                c.isLetter() || c == '_' -> {
                    val st = i
                    while (i < n && (src[i].isLetterOrDigit() || src[i] == '_')) i++
                    out += Tok(TokType.NAME, src.substring(st, i), st, i)
                }
                c.isDigit() || c == '-' -> {
                    val st = i
                    i++
                    while (i < n && (src[i].isLetterOrDigit() || src[i] == '.' || src[i] == '+' || src[i] == '-')) i++
                    out += Tok(TokType.NUMBER, src.substring(st, i), st, i)
                }
                else -> { out += Tok(TokType.PUNCT, c.toString(), i, i + 1); i++ }
            }
        }
        return Lexed(out, comments)
    }
}
