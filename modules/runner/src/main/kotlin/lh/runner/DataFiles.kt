package lh.runner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path

class DataFileException(message: String) : Exception(message)

/** Iteration data files (FR-RUN-03): CSV/TSV (RFC 4180 quoting) and JSON arrays of objects. */
object DataFiles {
    fun load(path: Path): List<Map<String, String>> {
        if (!Files.isRegularFile(path)) throw DataFileException("data file not found: $path")
        val text = Files.readString(path).removePrefix("﻿")
        return when (path.fileName.toString().substringAfterLast('.').lowercase()) {
            "json" -> parseJson(text)
            "csv" -> parseCsv(text, ',')
            "tsv" -> parseCsv(text, '\t')
            else -> throw DataFileException("unsupported data file type (use .csv, .tsv or .json): $path")
        }
    }

    fun parseJson(text: String): List<Map<String, String>> {
        val root = try { Json.parseToJsonElement(text) } catch (e: Exception) { throw DataFileException("invalid JSON data file: ${e.message}") }
        val rows = (root as? JsonArray) ?: throw DataFileException("JSON data file must be an array of objects")
        return rows.mapIndexed { i, row ->
            val o = row as? JsonObject ?: throw DataFileException("JSON data row ${i + 1} is not an object")
            o.mapValues { (_, v) -> if (v is JsonPrimitive && v !is JsonNull) v.content else if (v is JsonNull) "" else v.toString() }
        }
    }

    fun parseCsv(text: String, sep: Char): List<Map<String, String>> {
        val records = mutableListOf<List<String>>()
        var field = StringBuilder(); var row = mutableListOf<String>(); var inQuotes = false; var i = 0
        fun endField() { row.add(field.toString()); field = StringBuilder() }
        fun endRow() { endField(); if (!(row.size == 1 && row[0].isEmpty())) records.add(row); row = mutableListOf() }
        while (i < text.length) {
            val c = text[i]
            when {
                inQuotes -> if (c == '"') { if (i + 1 < text.length && text[i + 1] == '"') { field.append('"'); i++ } else inQuotes = false } else field.append(c)
                c == '"' && field.isEmpty() -> inQuotes = true
                c == sep -> endField()
                c == '\n' -> endRow()
                c == '\r' -> {}
                else -> field.append(c)
            }
            i++
        }
        if (inQuotes) throw DataFileException("unterminated quote in CSV data file")
        if (field.isNotEmpty() || row.isNotEmpty()) endRow()
        if (records.isEmpty()) return emptyList()
        val header = records.first().map { it.trim() }
        return records.drop(1).map { r -> header.indices.associate { idx -> header[idx] to r.getOrElse(idx) { "" } } }
    }
}
