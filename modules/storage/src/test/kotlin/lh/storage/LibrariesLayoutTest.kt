package lh.storage

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LibrariesLayoutTest {
    @TempDir lateinit var tmp: Path

    @Test fun libraryFoldersAreNotRequestFoldersButAFolderNamedScriptsIs() {
        val repo = CollectionRepository(); val root = tmp.resolve("c"); repo.create(root, "c")
        Files.createDirectories(root.resolve("_scripts/lib")); Files.writeString(root.resolve("_scripts/lib/a.js"), "")
        repo.createFolder(root, "scripts"); repo.createRequest(root, "scripts", lh.model.Request(name = "R", http = lh.model.HttpSpec("GET", "http://127.0.0.1/")))
        repo.createFolder(root, "api"); Files.createDirectories(root.resolve("api/_scripts")); Files.writeString(root.resolve("api/_scripts/b.js"), "")
        val loaded = repo.load(root)
        val folders = loaded.items.filterIsInstance<FolderItem>()
        assertEquals(setOf("scripts", "api"), folders.map { it.path }.toSet())
        assertTrue(folders.first { it.path == "api" }.children.isEmpty(), "api/_scripts is not a child folder")
        assertEquals(listOf("scripts/r.req.yaml"), loaded.requests().map { it.path }.toList())
        assertTrue(Layout.isIgnoredDir(Layout.LIBRARIES_DIR, atRoot = false))
        assertFalse(Layout.isIgnoredDir("scripts", atRoot = true))
    }

    @Test fun ensureLocalDirAppendsOnlyWhenMissingAndKeepsUserContent() {
        val root = Files.createDirectories(tmp.resolve("g"))
        assertTrue(GitIgnore.ensureLocalDir(root)); assertEquals(".lighthouse/\n", Files.readString(root.resolve(".gitignore")))
        assertTrue(GitIgnore.ensureLocalDir(root)); assertEquals(".lighthouse/\n", Files.readString(root.resolve(".gitignore")))
        Files.writeString(root.resolve(".gitignore"), "*.log\r\n# keep me")
        GitIgnore.ensureLocalDir(root)
        assertEquals("*.log\r\n# keep me\n.lighthouse/\n", Files.readString(root.resolve(".gitignore")))
        val other = Files.createDirectories(tmp.resolve("h")); Files.writeString(other.resolve(".gitignore"), "/.lighthouse/*\n")
        GitIgnore.ensureLocalDir(other); assertEquals("/.lighthouse/*\n", Files.readString(other.resolve(".gitignore")))
    }
}
