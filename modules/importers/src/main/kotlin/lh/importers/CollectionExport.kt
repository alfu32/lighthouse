package lh.importers

import lh.model.KeyValue
import lh.storage.FolderItem
import lh.storage.LoadedCollection
import lh.storage.RequestItem

/** A loaded collection as the neutral import/export model (shared by `lh export` and the desktop Export dialog). */
object Exports {
    fun toImported(c: LoadedCollection): ImportedCollection {
        val cfg = c.config
        val vars = cfg.vars + (cfg.baseUrl?.takeIf { b -> cfg.vars.none { it.key == "baseUrl" } }?.let { listOf(KeyValue("baseUrl", it)) } ?: emptyList())
        fun items(list: List<lh.storage.Item>): List<ImportedItem> = list.map { i ->
            when (i) {
                is RequestItem -> ImportedRequest(withEffectiveUrl(c, i), i.examples.map { e ->
                    ImportedExample(e.name, e.status, e.description.orEmpty(), e.headers + listOfNotNull(e.contentType?.let { KeyValue("Content-Type", it) }.takeIf { e.headers.none { h -> h.key.equals("Content-Type", true) } }), e.body.ifEmpty { null })
                })
                is FolderItem -> ImportedFolder(i.name, i.meta.docs, items = items(i.children), headers = i.meta.headers, auth = i.meta.auth, scripts = i.meta.scripts, vars = i.meta.vars, body = i.meta.body, query = i.meta.query)
            }
        }
        return ImportedCollection(cfg.name, ImportedFolder(cfg.name, cfg.description, items = items(c.items), headers = cfg.headers, auth = cfg.auth, scripts = cfg.scripts, vars = vars, body = cfg.body, query = cfg.query))
    }

    /** The request with its URL completed by the collection base and the folder fragments above it, so a request under a folder with a fragment is exported with the URL it is called with. */
    private fun withEffectiveUrl(c: LoadedCollection, i: RequestItem): lh.model.Request {
        if (c.folderChain(i.path).none { !it.meta.baseUrl.isNullOrBlank() }) return i.request   // only folder fragments change what a request calls; the collection base still travels as the baseUrl variable
        val eff = lh.storage.Inheritance.resolve(c, i.path)
        val own = lh.storage.ProtocolInheritance.url(i.request)
        return if (own != null && eff.url != own) lh.storage.ProtocolInheritance.withWire(i.request, eff.url, lh.storage.ProtocolInheritance.ownHeaders(i.request)) else i.request
    }

    fun count(f: ImportedFolder): Int = f.items.sumOf { if (it is ImportedFolder) count(it) else 1 }
}
