package lh.runner

import lh.storage.FolderItem
import lh.storage.Item
import lh.storage.LoadedCollection
import lh.storage.RequestItem

class PlanException(message: String) : Exception(message)

/** Ordered requests to run (storage ordering: folders and requests as arranged in the collection). */
data class Plan(val collection: LoadedCollection, val items: List<RequestItem>) {
    fun indexOf(ref: String): Int {
        val key = ref.removeSuffix(".req.yaml")
        items.indexOfFirst { it.path.removeSuffix(".req.yaml") == key }.takeIf { it >= 0 }?.let { return it }
        return items.indexOfFirst { it.name.equals(ref, ignoreCase = true) }
    }
}

object Planner {
    /** [folder] matches a folder path or name; [request] a request path (with/without suffix) or name. Both optional. */
    fun plan(collection: LoadedCollection, folder: String? = null, request: String? = null): Plan {
        var scope: List<Item> = collection.items
        if (folder != null) {
            val f = findFolder(collection.items, folder) ?: throw PlanException("no such folder: $folder")
            scope = f.children
        }
        val all = flatten(scope)
        val selected = if (request == null) all else {
            val key = request.removeSuffix(".req.yaml")
            all.filter { it.path.removeSuffix(".req.yaml") == key || it.name.equals(request, ignoreCase = true) }
        }
        if (selected.isEmpty()) throw PlanException(if (request != null) "no request matches: $request" else "nothing to run: no requests found")
        return Plan(collection, selected)
    }

    private fun flatten(items: List<Item>): List<RequestItem> = items.flatMap { if (it is RequestItem) listOf(it) else flatten((it as FolderItem).children) }

    private fun findFolder(items: List<Item>, ref: String): FolderItem? {
        for (i in items) if (i is FolderItem) {
            if (i.path == ref.trim('/') || i.name.equals(ref, ignoreCase = true)) return i
            findFolder(i.children, ref)?.let { return it }
        }
        return null
    }
}
