package lh.storage

import lh.model.Request
import java.nio.file.Path

/** An entry of a collection tree. [path] is the POSIX path relative to the collection root. */
sealed interface Item {
    val path: String
    val name: String
    val entryName: String get() = path.substringAfterLast('/')
}

data class RequestItem(
    override val path: String,
    val request: Request,
    val examples: List<Example> = emptyList(),
) : Item {
    override val name: String get() = request.name
}

data class FolderItem(
    override val path: String,
    val meta: FolderMeta,
    val children: List<Item>,
) : Item {
    override val name: String get() = meta.name ?: path.substringAfterLast('/').ifEmpty { "(root)" }
}

data class LoadedCollection(
    val root: Path,
    val config: CollectionConfig,
    val items: List<Item>,
    val diagnostics: List<Diagnostic> = emptyList(),
) {
    fun find(path: String): Item? {
        if (path.isEmpty()) return null
        fun walk(list: List<Item>): Item? {
            for (i in list) {
                if (i.path == path) return i
                if (i is FolderItem && path.startsWith(i.path + "/")) walk(i.children)?.let { return it }
            }
            return null
        }
        return walk(items)
    }

    fun requests(): Sequence<RequestItem> = sequence {
        suspend fun SequenceScope<RequestItem>.walk(list: List<Item>) {
            for (i in list) when (i) {
                is RequestItem -> yield(i)
                is FolderItem -> walk(i.children)
            }
        }
        walk(items)
    }

    /** Folders from the outermost to the innermost that contain [requestPath]. */
    fun folderChain(requestPath: String): List<FolderItem> {
        val out = mutableListOf<FolderItem>()
        var list = items
        val parts = requestPath.split('/')
        var prefix = ""
        for (part in parts.dropLast(1)) {
            prefix = if (prefix.isEmpty()) part else "$prefix/$part"
            val folder = list.firstOrNull { it is FolderItem && it.path == prefix } as? FolderItem ?: break
            out += folder
            list = folder.children
        }
        return out
    }
}
