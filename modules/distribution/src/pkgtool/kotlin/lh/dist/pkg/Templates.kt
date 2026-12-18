package lh.dist.pkg

import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset

/** `@NAME@` placeholder substitution for the checked-in templates under packaging/. Unknown placeholders are an error. */
object Templates {
    private val PLACEHOLDER = Regex("@([A-Z0-9_]+)@")

    fun render(template: String, values: Map<String, String>): String {
        val missing = PLACEHOLDER.findAll(template).map { it.groupValues[1] }.filter { it !in values }.toSortedSet()
        require(missing.isEmpty()) { "template has placeholders without a value: $missing" }
        return PLACEHOLDER.replace(template) { values.getValue(it.groupValues[1]) }
    }

    fun xmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    /** AppStream metainfo: `@VERSION@`, `@DATE@` (yyyy-MM-dd), `@RELEASE_TYPE@` (stable|development). */
    fun appStream(template: String, version: String, date: String = LocalDate.now(ZoneOffset.UTC).toString()): String {
        require(Regex("""\d{4}-\d{2}-\d{2}""").matches(date)) { "date must be yyyy-MM-dd: $date" }
        return render(template, mapOf(
            "VERSION" to xmlEscape(version), "DATE" to date,
            "RELEASE_TYPE" to if (PackageVersion.isPreRelease(version)) "development" else "stable",
        ))
    }

    fun read(path: String): String = File(path).readText()
}
