package lh.git

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** `.gitignore` support for local-only Lighthouse files (FR-GIT-05). */
object GitIgnore {
    /** Entries that must never be committed: encrypted secrets, the history DB, token caches and master keys. */
    val ENTRIES: List<String> = listOf(
        "*.secrets",
        ".lighthouse/",
        "state.db",
        "state.db-*",
        "history.json",
        "tokens.enc",
        "master.key",
    )

    const val HEADER = "# Lighthouse: local-only files (secrets, history, token cache). Do not commit."

    val TEMPLATE: String = (listOf(HEADER) + ENTRIES).joinToString("\n", postfix = "\n")

    /** Names (without comments) of the entries already present in [content]. */
    fun present(content: String): Set<String> = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.toSet()

    /** The entries missing from the `.gitignore` at [file] (all of them when it does not exist). */
    fun missing(file: Path): List<String> {
        val have = if (Files.isRegularFile(file)) present(Files.readString(file)) else emptySet()
        return ENTRIES.filter { it !in have }
    }

    /**
     * Makes sure [dir]/.gitignore contains every entry of [ENTRIES]; creates the file or appends only what is missing, never rewrites
     * existing lines. Returns the entries that were added.
     */
    fun ensure(dir: Path): List<String> {
        val file = dir.resolve(".gitignore")
        val missing = missing(file)
        if (missing.isEmpty()) return emptyList()
        val existing = if (Files.isRegularFile(file)) Files.readString(file) else ""
        val sb = StringBuilder()
        if (existing.isNotEmpty() && !existing.endsWith("\n")) sb.append('\n')
        if (existing.isNotEmpty()) sb.append('\n')
        sb.append(HEADER).append('\n')
        missing.forEach { sb.append(it).append('\n') }
        Files.writeString(file, sb.toString(), StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        return missing
    }
}
